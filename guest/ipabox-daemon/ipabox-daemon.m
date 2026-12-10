// SPDX-License-Identifier: GPL-3.0-or-later

// IpaBox guest daemon: extends idroid-installd with Route-3 direct app launch and uninstall
// control over /private/var/mobile/Media/IpaBoxControl.
#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <mach-o/fat.h>
#include <mach-o/loader.h>
#include <notify.h>
#include <sys/stat.h>
#include <unistd.h>

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)_LSPrivateRebuildApplicationDatabasesForSystemApps:(BOOL)system internal:(BOOL)internal user:(BOOL)user;
- (BOOL)applicationIsInstalled:(NSString*)bundleID;
- (BOOL)openApplicationWithBundleID:(NSString*)bundleID;
@end

@interface MCMContainer : NSObject
+ (instancetype)containerWithIdentifier:(NSString*)ident createIfNecessary:(BOOL)create existed:(BOOL*)existed error:(NSError**)error;
@property(readonly) NSURL* url;
@end

extern SInt32 displayNotice(CFTimeInterval timeout, CFOptionFlags flags, CFURLRef iconURL,
                            CFURLRef soundURL, CFURLRef localizationURL, CFStringRef alertHeader,
                            CFStringRef alertMessage, CFStringRef defaultButtonTitle)
    __asm__("_CFUserNotificationDisplayNotice");

static NSString* const kInbox = @"/private/var/mobile/Media/iDroidInbox";
static NSString* const kControlDir = @"/private/var/mobile/Media/IpaBoxControl";
static const char kHomeReady[] = "/private/var/idroid/home-ready";
static volatile bool g_home_ready = false;

static int openWakeFifo(NSString* dir) {
  NSString* wake = [dir stringByAppendingPathComponent:@".wake"];
  struct stat st;
  if (lstat(wake.fileSystemRepresentation, &st) != 0 || !S_ISFIFO(st.st_mode)) {
    unlink(wake.fileSystemRepresentation);
    mkfifo(wake.fileSystemRepresentation, 0666);
  }
  chmod(wake.fileSystemRepresentation, 0666);
  return open(wake.fileSystemRepresentation, O_RDWR | O_CLOEXEC);
}

static void watchHome(void) {
  static int token;
  notify_register_dispatch("com.apple.springboard.finishedstartup", &token,
                           dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(int t) {
    (void)t;
    mkdir("/private/var/idroid", 0755);
    char part[sizeof kHomeReady + 5];
    snprintf(part, sizeof part, "%s.part", kHomeReady);
    int fd = open(part, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    bool written = fd >= 0 && write(fd, "1\n", 2) == 2;
    if (fd >= 0 && close(fd) != 0) written = false;
    if (!written || rename(part, kHomeReady) != 0) {
      NSLog(@"%s: %s", kHomeReady, strerror(errno));
    } else {
      g_home_ready = true;
      NSLog(@"IpaBox: Home Screen is ready");
    }
  });
}

static void alert(NSString* title, NSString* message) {
  NSLog(@"%@: %@", title, message);
  displayNotice(0, 0, NULL, NULL, NULL, (__bridge CFStringRef)title,
                (__bridge CFStringRef)message, CFSTR("OK"));
}

static NSString* executableProblem(NSString* path) {
  NSData* d = [NSData dataWithContentsOfFile:path options:NSDataReadingMappedIfSafe error:nil];
  if (d.length < sizeof(struct mach_header_64)) return @"Its executable is missing.";
  const uint8_t* base = (const uint8_t*)d.bytes;
  NSMutableArray<NSNumber*>* slices = [NSMutableArray array];
  uint32_t magic = *(const uint32_t*)base;
  if (magic == FAT_CIGAM) {
    uint32_t n = OSSwapBigToHostInt32(((const struct fat_header*)base)->nfat_arch);
    const struct fat_arch* a = (const struct fat_arch*)(base + sizeof(struct fat_header));
    for (uint32_t i = 0; i < n && (const uint8_t*)(a + i + 1) <= base + d.length; ++i)
      if ((cpu_type_t)OSSwapBigToHostInt32(a[i].cputype) == CPU_TYPE_ARM64)
        [slices addObject:@(OSSwapBigToHostInt32(a[i].offset))];
  } else if (magic == MH_MAGIC_64 && ((const struct mach_header_64*)base)->cputype == CPU_TYPE_ARM64) {
    [slices addObject:@0];
  }
  if (!slices.count) return @"It has no 64-bit ARM code.";
  for (NSNumber* o in slices) {
    uint64_t at = o.unsignedLongLongValue;
    if (at + sizeof(struct mach_header_64) > d.length) return @"Its executable is cut short.";
    const struct mach_header_64* mh = (const struct mach_header_64*)(base + at);
    uint64_t end = at + sizeof *mh + mh->sizeofcmds;
    if (end > d.length) return @"Its executable is cut short.";
    at += sizeof *mh;
    for (uint32_t i = 0; i < mh->ncmds && at + sizeof(struct encryption_info_command_64) <= end; ++i) {
      const struct load_command* lc = (const struct load_command*)(base + at);
      if (lc->cmdsize < sizeof *lc) break;
      if (lc->cmd == LC_ENCRYPTION_INFO_64 && ((const struct encryption_info_command_64*)lc)->cryptid)
        return @"It is encrypted by the App Store. Only decrypted IPA files can be installed.";
      at += lc->cmdsize;
    }
  }
  return nil;
}

static NSURL* container(NSString* cls, NSString* bundleID, NSError** err) {
  BOOL existed = NO;
  return [[NSClassFromString(cls) containerWithIdentifier:bundleID createIfNecessary:YES existed:&existed error:err] url];
}

static NSString* installEntry(NSString* entry, NSString** name) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSString* payload = [entry stringByAppendingPathComponent:@"Payload"];
  NSArray* apps = [[fm contentsOfDirectoryAtPath:payload error:nil]
      filteredArrayUsingPredicate:[NSPredicate predicateWithFormat:@"pathExtension == 'app'"]];
  if (apps.count != 1) return @"The IPA file does not have one app in it.";
  NSString* app = [payload stringByAppendingPathComponent:apps[0]];
  *name = [apps[0] stringByDeletingPathExtension];
  NSDictionary* info = [NSDictionary dictionaryWithContentsOfFile:[app stringByAppendingPathComponent:@"Info.plist"]];
  NSString* bundleID = info[@"CFBundleIdentifier"], *exe = info[@"CFBundleExecutable"];
  if (![bundleID isKindOfClass:NSString.class] || ![exe isKindOfClass:NSString.class])
    return @"Its Info.plist has no bundle identifier or executable.";
  id shown = info[@"CFBundleDisplayName"] ?: info[@"CFBundleName"];
  if ([shown isKindOfClass:NSString.class]) *name = shown;
  NSString* problem = executableProblem([app stringByAppendingPathComponent:exe]);
  if (problem) return problem;

  chmod(app.fileSystemRepresentation, 0755);
  for (NSString* rel in [fm enumeratorAtPath:app])
    chmod([app stringByAppendingPathComponent:rel].fileSystemRepresentation, 0755);

  NSError* err = nil;
  NSURL* bundle = container(@"MCMAppContainer", bundleID, &err);
  if (!bundle || !container(@"MCMAppDataContainer", bundleID, &err))
    return [NSString stringWithFormat:@"No container for it: %@", err.localizedDescription];
  for (NSString* old in [fm contentsOfDirectoryAtPath:bundle.path error:nil])
    if ([old.pathExtension isEqualToString:@"app"])
      [fm removeItemAtPath:[bundle.path stringByAppendingPathComponent:old] error:nil];
  if (![fm moveItemAtPath:app toPath:[bundle.path stringByAppendingPathComponent:apps[0]] error:&err])
    return err.localizedDescription;

  LSApplicationWorkspace* ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  NSDate* t0 = [NSDate date];
  [ws _LSPrivateRebuildApplicationDatabasesForSystemApps:YES internal:NO user:NO];
  NSLog(@"IpaBox: %@ installed, LaunchServices rebuilt in %.1f s", bundleID, -t0.timeIntervalSinceNow);
  return [ws applicationIsInstalled:bundleID] ? nil : @"LaunchServices did not register it.";
}

static void scanInbox(void) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSArray* names = [[fm contentsOfDirectoryAtPath:kInbox error:nil] sortedArrayUsingSelector:@selector(compare:)];
  for (NSString* n in names) {
    if ([n hasPrefix:@"."] || [n hasSuffix:@".part"]) continue;
    @autoreleasepool {
      NSString* entry = [kInbox stringByAppendingPathComponent:n], *name = n;
      NSString* why = installEntry(entry, &name);
      [fm removeItemAtPath:entry error:nil];
      if (why) alert([NSString stringWithFormat:@"Cannot install \"%@\"", name], why);
    }
  }
}

static void handleControlCommand(NSString* raw) {
  NSString* trimmed = [raw stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
  if (!trimmed.length) return;
  NSArray<NSString*>* parts = [trimmed componentsSeparatedByCharactersInSet:[NSCharacterSet whitespaceCharacterSet]];
  if (parts.count < 2) return;
  NSString* verb = parts[0];
  NSString* bundleID = parts[1];
  if (!bundleID.length) return;

  LSApplicationWorkspace* ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  if ([verb isEqualToString:@"launch"]) {
    for (int i = 0; i < 300 && !g_home_ready && access(kHomeReady, F_OK) != 0; ++i) {
      usleep(100000);
    }
    BOOL ok = [ws openApplicationWithBundleID:bundleID];
    NSLog(@"IpaBox: launch %@ -> %d", bundleID, ok);
  } else if ([verb isEqualToString:@"uninstall"]) {
    NSError* err = nil;
    BOOL existed = NO;
    id c = [NSClassFromString(@"MCMAppContainer") containerWithIdentifier:bundleID
                                                     createIfNecessary:NO
                                                               existed:&existed
                                                                 error:&err];
    if (c && [c url]) {
      [NSFileManager.defaultManager removeItemAtURL:[c url] error:&err];
      [ws _LSPrivateRebuildApplicationDatabasesForSystemApps:YES internal:NO user:NO];
      NSLog(@"IpaBox: uninstalled %@", bundleID);
    }
  }
}

static void scanControl(void) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSArray* names = [[fm contentsOfDirectoryAtPath:kControlDir error:nil] sortedArrayUsingSelector:@selector(compare:)];
  for (NSString* n in names) {
    if ([n hasPrefix:@"."] || [n hasSuffix:@".part"]) continue;
    @autoreleasepool {
      NSString* path = [kControlDir stringByAppendingPathComponent:n];
      NSString* text = [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:nil];
      [fm removeItemAtPath:path error:nil];
      if (text) handleControlCommand(text);
    }
  }
}

static void startControlWatcher(void) {
  [NSFileManager.defaultManager createDirectoryAtPath:kControlDir
                        withIntermediateDirectories:YES
                                         attributes:nil
                                              error:nil];
  chmod(kControlDir.fileSystemRepresentation, 0777);
  int cfd = openWakeFifo(kControlDir);
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    while (true) {
      @autoreleasepool {
        scanControl();
      }
      char buf[64];
      if (cfd < 0) sleep(2);
      else if (read(cfd, buf, sizeof buf) < 0 && errno != EINTR) break;
    }
  });
}

int main(void) {
  @autoreleasepool {
    watchHome();
    dlopen("/System/Library/PrivateFrameworks/MobileContainerManager.framework/MobileContainerManager", RTLD_NOW);
    dlopen("/System/Library/Frameworks/MobileCoreServices.framework/MobileCoreServices", RTLD_NOW);
    [NSFileManager.defaultManager createDirectoryAtPath:kInbox
                          withIntermediateDirectories:YES
                                           attributes:nil
                                                error:nil];
    startControlWatcher();
    int fd = openWakeFifo(kInbox);
    if (fd < 0) NSLog(@"IpaBox inbox wake failed: %s", strerror(errno));
    while (true) {
      @autoreleasepool {
        scanInbox();
      }
      char buf[64];
      if (fd < 0) sleep(10);
      else if (read(fd, buf, sizeof buf) < 0 && errno != EINTR) return 1;
    }
  }
}
