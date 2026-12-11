// SPDX-License-Identifier: GPL-3.0-or-later

// IpaBox guest daemon: replaces idroid-installd with single-shot direct app launch,
// foreground exit/crash monitoring, and uninstall control over
// /private/var/mobile/Media/IpaBoxControl while preserving IPA inbox installation.
//
// Written in pure C99 + global blocks against Objective-C / C runtime symbols so it
// cross-compiles cleanly from Linux/WSL using Clang + ld64.lld as well as macOS Xcode.

#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// Darwin arm64 ABI constants (verified against iDroid kernel/darwin.h).
#define DARWIN_O_RDONLY 0
#define DARWIN_O_WRONLY 1
#define DARWIN_O_RDWR 2
#define DARWIN_O_APPEND 0x8
#define DARWIN_O_CREAT 0x200
#define DARWIN_O_TRUNC 0x400
#define DARWIN_O_CLOEXEC 0x1000000
#define DARWIN_F_OK 0
#define DARWIN_EINTR 4
#define DARWIN_RTLD_NOW 2
#define DARWIN_QOS_CLASS_USER_INITIATED 0x19
#define NS_DATA_READING_MAPPED_IF_SAFE 1u
#define CF_STRING_ENCODING_UTF8 0x08000100u

// Mach-O definitions.
#define MH_MAGIC_64_VAL 0xfeedfacfu
#define FAT_CIGAM_VAL 0xbebafecau
#define CPU_TYPE_ARM64_VAL 0x0100000c
#define LC_ENCRYPTION_INFO_64_VAL 0x2cu

struct macho_header_64 {
  uint32_t magic;
  int32_t cputype;
  int32_t cpusubtype;
  uint32_t filetype;
  uint32_t ncmds;
  uint32_t sizeofcmds;
  uint32_t flags;
  uint32_t reserved;
};

struct fat_hdr {
  uint32_t magic;
  uint32_t nfat_arch;
};

struct fat_arch_entry {
  int32_t cputype;
  int32_t cpusubtype;
  uint32_t offset;
  uint32_t size;
  uint32_t align;
};

struct load_cmd {
  uint32_t cmd;
  uint32_t cmdsize;
};

struct enc_info_cmd_64 {
  uint32_t cmd;
  uint32_t cmdsize;
  uint32_t cryptoff;
  uint32_t cryptsize;
  uint32_t cryptid;
  uint32_t pad;
};

// libSystem C / POSIX / dispatch / notify / dyld declarations.
extern int access(const char* path, int amode);
extern int chmod(const char* path, uint16_t mode);
extern int close(int fd);
extern void* dlopen(const char* path, int mode);
extern void* dlsym(void* handle, const char* symbol);
extern int* __error(void);
extern void free(void* ptr);
extern void* malloc(size_t size);
extern int memcmp(const void* s1, const void* s2, size_t n);
extern void* memcpy(void* dst, const void* src, size_t n);
extern void* memset(void* b, int c, size_t len);
extern int mkdir(const char* path, uint16_t mode);
extern int mkfifo(const char* path, uint16_t mode);
extern int open(const char* path, int oflag, ...);
extern long read(int fd, void* buf, size_t nbyte);
extern int rename(const char* oldpath, const char* newpath);
extern unsigned int sleep(unsigned int seconds);
extern int snprintf(char* str, size_t size, const char* format, ...);
extern int strcmp(const char* s1, const char* s2);
extern char* strerror(int errnum);
extern size_t strlen(const char* s);
extern int strncmp(const char* s1, const char* s2, size_t n);
extern int unlink(const char* path);
extern int usleep(unsigned int useconds);
extern int vsnprintf(char* str, size_t size, const char* format, va_list ap);
extern long write(int fd, const void* buf, size_t nbyte);

extern void* dispatch_get_global_queue(long identifier, unsigned long flags);
extern void dispatch_async_f(void* queue, void* context, void (*work)(void*));
extern uint32_t notify_register_dispatch(const char* name, int* out_token, void* queue,
                                         void (^handler)(int token));

// libobjc declarations.
extern void* objc_getClass(const char* name);
extern void* sel_registerName(const char* name);
extern void objc_msgSend(void);  // Always cast to exact function pointer before calling!
extern void* objc_autoreleasePoolPush(void);
extern void objc_autoreleasePoolPop(void* pool);
extern unsigned char objc_opt_isKindOfClass(void* obj, void* cls);

// CoreFoundation / Foundation declarations.
extern void* CFStringCreateWithCString(const void* alloc, const char* cStr, uint32_t encoding);
extern unsigned char CFStringGetCString(const void* theString, char* buffer, long bufferSize,
                                        uint32_t encoding);
extern void CFRelease(const void* cf);
extern int32_t CFUserNotificationDisplayNotice(double timeout, unsigned long flags,
                                             const void* iconURL, const void* soundURL,
                                             const void* localizationURL, const void* alertHeader,
                                             const void* alertMessage, const void* defaultButtonTitle);
extern void* NSClassFromString(void* aClassName);

static const char kInboxPath[] = "/private/var/mobile/Media/iDroidInbox";
static const char kInboxWake[] = "/private/var/mobile/Media/iDroidInbox/.wake";
static const char kControlDir[] = "/private/var/mobile/Media/IpaBoxControl";
static const char kControlWake[] = "/private/var/mobile/Media/IpaBoxControl/.wake";
static const char kLastLaunchPath[] = "/private/var/mobile/Media/IpaBoxControl/.last-launch";
static const char kLastLaunchPart[] = "/private/var/mobile/Media/IpaBoxControl/.last-launch.part";
static const char kForegroundPath[] = "/private/var/mobile/Media/IpaBoxControl/.foreground";
static const char kForegroundPart[] = "/private/var/mobile/Media/IpaBoxControl/.foreground.part";
static const char kHomeDir[] = "/private/var/idroid";
static const char kHomeReady[] = "/private/var/idroid/home-ready";
static const char kHomeReadyPart[] = "/private/var/idroid/home-ready.part";
static const char kDaemonLogPath[] = "/private/var/mobile/Media/IpaBoxControl/.daemon.log";

static volatile int g_home_ready = 0;
static volatile int g_fbs_done = 0;
static volatile int g_fbs_ok = 0;
static char g_fbs_err[160];

static volatile uint32_t g_watch_gen = 0;
static volatile int g_fbs_init_lock = 0;
static volatile int g_inbox_lock = 0;
static void* g_fbs_monitor = NULL;

struct watch_ctx {
  uint32_t gen;
  char bundle[256];
};

static void log_msg(const char* fmt, ...) {
  char buf[1024];
  int off = snprintf(buf, sizeof buf, "[ipabox-daemon] ");
  if (off < 0) off = 0;
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(buf + off, sizeof buf - (size_t)off - 2, fmt, ap);
  va_end(ap);
  int total = off + (n > 0 ? n : 0);
  if (total > (int)(sizeof buf - 2)) total = (int)(sizeof buf - 2);
  buf[total++] = '\n';
  (void)write(2, buf, (size_t)total);
  int lfd = open(kDaemonLogPath, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_APPEND | DARWIN_O_CLOEXEC,
                 0644);
  if (lfd >= 0) {
    (void)write(lfd, buf, (size_t)total);
    close(lfd);
  }
}

static inline void* sel(const char* name) { return sel_registerName(name); }

static inline void* msg0(void* obj, const char* s) {
  return obj ? ((void* (*)(void*, void*))objc_msgSend)(obj, sel(s)) : NULL;
}

static inline void* msg1(void* obj, const char* s, void* a) {
  return obj ? ((void* (*)(void*, void*, void*))objc_msgSend)(obj, sel(s), a) : NULL;
}

static inline void* msg2(void* obj, const char* s, void* a, void* b) {
  return obj ? ((void* (*)(void*, void*, void*, void*))objc_msgSend)(obj, sel(s), a, b) : NULL;
}

static inline bool msg_bool0(void* obj, const char* s) {
  return obj && (((unsigned char (*)(void*, void*))objc_msgSend)(obj, sel(s)) != 0);
}

static inline bool msg_bool1(void* obj, const char* s, void* a) {
  return obj && (((unsigned char (*)(void*, void*, void*))objc_msgSend)(obj, sel(s), a) != 0);
}

static inline uintptr_t msg_uint0(void* obj, const char* s) {
  return obj ? ((uintptr_t (*)(void*, void*))objc_msgSend)(obj, sel(s)) : 0;
}

static inline void* msg_at(void* obj, uintptr_t idx) {
  return obj ? ((void* (*)(void*, void*, uintptr_t))objc_msgSend)(obj, sel("objectAtIndex:"), idx)
             : NULL;
}

static void* ns_str(const char* cstr) {
  if (!cstr) return NULL;
  void* cls = objc_getClass("NSString");
  return ((void* (*)(void*, void*, const char*))objc_msgSend)(cls, sel("stringWithUTF8String:"),
                                                               cstr);
}

static const char* ns_utf8(void* ns) {
  if (!ns) return NULL;
  return ((const char* (*)(void*, void*))objc_msgSend)(ns, sel("UTF8String"));
}

static const char* ns_fs_path(void* ns) {
  if (!ns) return NULL;
  return ((const char* (*)(void*, void*))objc_msgSend)(ns, sel("fileSystemRepresentation"));
}

static void* cls_named(const char* name) {
  void* c = NSClassFromString(ns_str(name));
  return c ? c : objc_getClass(name);
}

static void* load_fbs_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen("/System/Library/PrivateFrameworks/FrontBoardServices.framework/FrontBoardServices",
                    DARWIN_RTLD_NOW);
    tried = 1;
  }
  return handle;
}

static int open_wake_fifo(const char* wake_path) {
  unlink(wake_path);
  if (mkfifo(wake_path, 0666) != 0) {
    log_msg("mkfifo %s failed: %s", wake_path, strerror(*__error()));
  }
  chmod(wake_path, 0666);
  int fd = open(wake_path, DARWIN_O_RDWR | DARWIN_O_CLOEXEC);
  if (fd < 0) {
    log_msg("open wake fifo %s failed: %s", wake_path, strerror(*__error()));
  }
  return fd;
}

static void alert_notice(const char* title, const char* message) {
  log_msg("%s: %s", title ? title : "", message ? message : "");
  const void* cf_title = CFStringCreateWithCString(NULL, title ? title : "IpaBox", CF_STRING_ENCODING_UTF8);
  const void* cf_msg = CFStringCreateWithCString(NULL, message ? message : "", CF_STRING_ENCODING_UTF8);
  const void* cf_ok = CFStringCreateWithCString(NULL, "OK", CF_STRING_ENCODING_UTF8);
  CFUserNotificationDisplayNotice(0.0, 0, NULL, NULL, NULL, cf_title, cf_msg, cf_ok);
  if (cf_title) CFRelease(cf_title);
  if (cf_msg) CFRelease(cf_msg);
  if (cf_ok) CFRelease(cf_ok);
}

static void write_home_ready(int token) {
  (void)token;
  mkdir(kHomeDir, 0755);
  int fd = open(kHomeReadyPart, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                0644);
  bool written = fd >= 0 && write(fd, "1\n", 2) == 2;
  if (fd >= 0 && close(fd) != 0) written = false;
  if (!written || rename(kHomeReadyPart, kHomeReady) != 0) {
    log_msg("%s failed: %s", kHomeReady, strerror(*__error()));
  } else {
    g_home_ready = 1;
    log_msg("Home Screen is ready");
  }
}

static void (^const kHomeReadyBlock)(int) = ^(int token) { write_home_ready(token); };

static void watch_home(void) {
  static int token;
  void* q = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  notify_register_dispatch("com.apple.springboard.finishedstartup", &token, q, kHomeReadyBlock);
}

static const char* executable_problem(void* exe_ns_path) {
  void* nsdata_cls = cls_named("NSData");
  void* d = ((void* (*)(void*, void*, void*, uintptr_t, void**))objc_msgSend)(
      nsdata_cls, sel("dataWithContentsOfFile:options:error:"), exe_ns_path,
      NS_DATA_READING_MAPPED_IF_SAFE, NULL);
  if (!d) return "Its executable is missing.";
  uintptr_t len = msg_uint0(d, "length");
  if (len < sizeof(struct macho_header_64)) return "Its executable is missing.";
  const uint8_t* base = (const uint8_t*)msg0(d, "bytes");
  if (!base) return "Its executable is missing.";

  uint64_t slice_offsets[8];
  int slice_count = 0;
  uint32_t magic = 0;
  memcpy(&magic, base, 4);

  if (magic == FAT_CIGAM_VAL) {
    struct fat_hdr fh;
    memcpy(&fh, base, sizeof fh);
    uint32_t n = __builtin_bswap32(fh.nfat_arch);
    for (uint32_t i = 0; i < n && slice_count < 8; ++i) {
      size_t off = sizeof(struct fat_hdr) + (size_t)i * sizeof(struct fat_arch_entry);
      if (off + sizeof(struct fat_arch_entry) > len) break;
      struct fat_arch_entry fa;
      memcpy(&fa, base + off, sizeof fa);
      if ((int32_t)__builtin_bswap32((uint32_t)fa.cputype) == CPU_TYPE_ARM64_VAL) {
        slice_offsets[slice_count++] = (uint64_t)__builtin_bswap32(fa.offset);
      }
    }
  } else if (magic == MH_MAGIC_64_VAL) {
    struct macho_header_64 mh;
    memcpy(&mh, base, sizeof mh);
    if (mh.cputype == CPU_TYPE_ARM64_VAL) slice_offsets[slice_count++] = 0;
  }

  if (slice_count == 0) return "It has no 64-bit ARM code.";

  for (int s = 0; s < slice_count; ++s) {
    uint64_t at = slice_offsets[s];
    if (at + sizeof(struct macho_header_64) > len) return "Its executable is cut short.";
    struct macho_header_64 mh;
    memcpy(&mh, base + at, sizeof mh);
    uint64_t end = at + sizeof mh + mh.sizeofcmds;
    if (end > len) return "Its executable is cut short.";
    at += sizeof mh;
    for (uint32_t i = 0; i < mh.ncmds && at + sizeof(struct load_cmd) <= end; ++i) {
      struct load_cmd lc;
      memcpy(&lc, base + at, sizeof lc);
      if (lc.cmdsize < sizeof lc) break;
      if (lc.cmd == LC_ENCRYPTION_INFO_64_VAL &&
          at + sizeof(struct enc_info_cmd_64) <= end) {
        struct enc_info_cmd_64 ec;
        memcpy(&ec, base + at, sizeof ec);
        if (ec.cryptid != 0) {
          return "It is encrypted by the App Store. Only decrypted IPA files can be installed.";
        }
      }
      at += lc.cmdsize;
    }
  }
  return NULL;
}

static void* container_url(const char* cls_name, void* bundle_id_ns, void** err) {
  void* cls = cls_named(cls_name);
  if (!cls) return NULL;
  unsigned char existed = 0;
  void* c = ((void* (*)(void*, void*, void*, unsigned char, unsigned char*, void**))objc_msgSend)(
      cls, sel("containerWithIdentifier:createIfNecessary:existed:error:"), bundle_id_ns, 1,
      &existed, err);
  return msg0(c, "url");
}

static const char* ns_err_desc(void* err) {
  if (!err) return "unknown error";
  const char* s = ns_utf8(msg0(err, "localizedDescription"));
  return s ? s : "unknown error";
}

static bool install_entry(const char* entry_name, char* display_buf, size_t display_cap,
                          char* err_buf, size_t err_cap) {
  snprintf(display_buf, display_cap, "%s", entry_name);
  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  void* entry_ns = msg1(ns_str(kInboxPath), "stringByAppendingPathComponent:", ns_str(entry_name));
  void* payload_ns = msg1(entry_ns, "stringByAppendingPathComponent:", ns_str("Payload"));
  void* contents = msg2(fm, "contentsOfDirectoryAtPath:error:", payload_ns, NULL);
  uintptr_t count = msg_uint0(contents, "count");

  void* app_name_ns = NULL;
  int app_count = 0;
  for (uintptr_t i = 0; i < count; ++i) {
    void* item = msg_at(contents, i);
    if (msg_bool1(item, "hasSuffix:", ns_str(".app"))) {
      app_name_ns = item;
      app_count++;
    }
  }
  if (app_count != 1 || !app_name_ns) {
    snprintf(err_buf, err_cap, "The IPA file does not have one app in it.");
    return false;
  }

  void* app_ns = msg1(payload_ns, "stringByAppendingPathComponent:", app_name_ns);
  const char* stem = ns_utf8(msg0(app_name_ns, "stringByDeletingPathExtension"));
  if (stem && stem[0]) snprintf(display_buf, display_cap, "%s", stem);

  void* plist_ns = msg1(app_ns, "stringByAppendingPathComponent:", ns_str("Info.plist"));
  void* plist_err = NULL;
  void* plist_data = ((void* (*)(void*, void*, void*, uintptr_t, void**))objc_msgSend)(
      cls_named("NSData"), sel("dataWithContentsOfFile:options:error:"), plist_ns, 0, &plist_err);
  void* info = plist_data
      ? ((void* (*)(void*, void*, void*, uintptr_t, uintptr_t*, void**))objc_msgSend)(
            cls_named("NSPropertyListSerialization"),
            sel("propertyListWithData:options:format:error:"), plist_data, 0, NULL, &plist_err)
      : NULL;
  if (!objc_opt_isKindOfClass(info, cls_named("NSDictionary"))) {
    snprintf(err_buf, err_cap, "Its Info.plist cannot be read (%s).",
             plist_err ? ns_err_desc(plist_err) : "it is not a dictionary");
    return false;
  }
  void* nsstr_cls = cls_named("NSString");
  void* bundle_id_ns = msg1(info, "objectForKey:", ns_str("CFBundleIdentifier"));
  void* exe_ns = msg1(info, "objectForKey:", ns_str("CFBundleExecutable"));
  if (!objc_opt_isKindOfClass(bundle_id_ns, nsstr_cls) ||
      !objc_opt_isKindOfClass(exe_ns, nsstr_cls)) {
    snprintf(err_buf, err_cap, "Its Info.plist has no bundle identifier or executable.");
    return false;
  }

  void* shown = msg1(info, "objectForKey:", ns_str("CFBundleDisplayName"));
  if (!objc_opt_isKindOfClass(shown, nsstr_cls)) {
    shown = msg1(info, "objectForKey:", ns_str("CFBundleName"));
  }
  if (objc_opt_isKindOfClass(shown, nsstr_cls)) {
    const char* s = ns_utf8(shown);
    if (s && s[0]) snprintf(display_buf, display_cap, "%s", s);
  }

  void* exe_path_ns = msg1(app_ns, "stringByAppendingPathComponent:", exe_ns);
  const char* problem = executable_problem(exe_path_ns);
  if (problem) {
    snprintf(err_buf, err_cap, "%s", problem);
    return false;
  }

  const char* app_cpath = ns_fs_path(app_ns);
  if (app_cpath) chmod(app_cpath, 0755);
  void* enumerator = msg1(fm, "enumeratorAtPath:", app_ns);
  for (;;) {
    void* rel = msg0(enumerator, "nextObject");
    if (!rel) break;
    void* full = msg1(app_ns, "stringByAppendingPathComponent:", rel);
    const char* p = ns_fs_path(full);
    if (p) chmod(p, 0755);
  }

  void* err = NULL;
  void* bundle_url = container_url("MCMAppContainer", bundle_id_ns, &err);
  void* data_url = bundle_url ? container_url("MCMAppDataContainer", bundle_id_ns, &err) : NULL;
  if (!bundle_url || !data_url) {
    snprintf(err_buf, err_cap, "No container for it: %s", ns_err_desc(err));
    return false;
  }

  void* bundle_path = msg0(bundle_url, "path");
  void* old_items = msg2(fm, "contentsOfDirectoryAtPath:error:", bundle_path, NULL);
  uintptr_t old_count = msg_uint0(old_items, "count");
  for (uintptr_t i = 0; i < old_count; ++i) {
    void* old = msg_at(old_items, i);
    if (msg_bool1(old, "hasSuffix:", ns_str(".app"))) {
      msg2(fm, "removeItemAtPath:error:",
           msg1(bundle_path, "stringByAppendingPathComponent:", old), NULL);
    }
  }

  void* dst_path = msg1(bundle_path, "stringByAppendingPathComponent:", app_name_ns);
  bool moved = ((unsigned char (*)(void*, void*, void*, void*, void**))objc_msgSend)(
                   fm, sel("moveItemAtPath:toPath:error:"), app_ns, dst_path, &err) != 0;
  if (!moved) {
    snprintf(err_buf, err_cap, "%s", ns_err_desc(err));
    return false;
  }

  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  ((unsigned char (*)(void*, void*, unsigned char, unsigned char, unsigned char))objc_msgSend)(
      ws, sel("_LSPrivateRebuildApplicationDatabasesForSystemApps:internal:user:"), 1, 0, 0);
  const char* bid = ns_utf8(bundle_id_ns);
  bool registered = msg_bool1(ws, "applicationIsInstalled:", bundle_id_ns);
  log_msg("installed %s, LaunchServices registered=%d", bid ? bid : "?", registered ? 1 : 0);
  if (!registered) {
    snprintf(err_buf, err_cap, "LaunchServices did not register it.");
    return false;
  }
  return true;
}

static void scan_inbox(void) {
  while (__sync_lock_test_and_set(&g_inbox_lock, 1) != 0) {
    usleep(20000);
  }
  void* pool = objc_autoreleasePoolPush();
  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  void* names = msg2(fm, "contentsOfDirectoryAtPath:error:", ns_str(kInboxPath), NULL);
  void* sorted = msg1(names, "sortedArrayUsingSelector:", sel("compare:"));
  uintptr_t count = msg_uint0(sorted, "count");
  for (uintptr_t i = 0; i < count; ++i) {
    void* entry_pool = objc_autoreleasePoolPush();
    void* name_ns = msg_at(sorted, i);
    const char* name = ns_utf8(name_ns);
    if (name && name[0] != '.' && !msg_bool1(name_ns, "hasSuffix:", ns_str(".part"))) {
      char disp[256];
      char err_msg[512];
      err_msg[0] = '\0';
      bool ok = install_entry(name, disp, sizeof disp, err_msg, sizeof err_msg);
      msg2(fm, "removeItemAtPath:error:",
           msg1(ns_str(kInboxPath), "stringByAppendingPathComponent:", name_ns), NULL);
      if (!ok) {
        char title[320];
        snprintf(title, sizeof title, "Cannot install \"%s\"", disp);
        alert_notice(title, err_msg);
      }
    }
    objc_autoreleasePoolPop(entry_pool);
  }
  objc_autoreleasePoolPop(pool);
  __sync_lock_release(&g_inbox_lock);
}

static void write_status_file(const char* part_path, const char* final_path, const char* status,
                              const char* bundle_id, const char* detail) {
  char line[512];
  int n = snprintf(line, sizeof line, "%s %s %s\n", status, bundle_id, detail ? detail : "");
  if (n <= 0) return;
  if (n > (int)(sizeof line - 1)) n = (int)(sizeof line - 1);
  int fd = open(part_path, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                0644);
  if (fd >= 0) {
    (void)write(fd, line, (size_t)n);
    close(fd);
    rename(part_path, final_path);
  }
}

static void write_last_launch(const char* status, const char* bundle_id, const char* detail) {
  write_status_file(kLastLaunchPart, kLastLaunchPath, status, bundle_id, detail);
}

static void write_foreground(const char* status, const char* bundle_id, const char* detail) {
  write_status_file(kForegroundPart, kForegroundPath, status, bundle_id, detail);
}

// Queries frontmost iOS UI application bundle ID.
// Returns:
//   1: a non-SpringBoard app is frontmost (`out` holds its bundle ID)
//   0: SpringBoard / Home Screen is frontmost
//  -1: monitor APIs unavailable
static bool try_open_with_ls(const char* bundle_id);
static bool try_open_with_fbs(const char* bundle_id, int* fbs_avail);

static bool is_springboard_bundle(const char* bid) {
  static const char kSb[] = "com.apple.springboard";
  if (!bid || !bid[0]) return true;
  for (size_t i = 0; kSb[i] != '\0'; ++i) {
    char c = bid[i];
    if (c >= 'A' && c <= 'Z') c = (char)(c + ('a' - 'A'));
    if (c != kSb[i]) return false;
  }
  char next = bid[sizeof(kSb) - 1];
  return next == '\0' || next == '.';
}

static int query_frontmost_bundle(char* out, size_t cap) {
  if (cap > 0) out[0] = '\0';
  load_fbs_framework();
  if (!g_fbs_monitor) {
    while (__sync_lock_test_and_set(&g_fbs_init_lock, 1) != 0) {
      usleep(1000);
    }
    if (!g_fbs_monitor) {
      void* mon_cls = cls_named("FBSDisplayLayoutMonitor");
      void* cfg_cls = cls_named("FBSDisplayLayoutMonitorConfiguration");
      if (mon_cls && cfg_cls) {
        void* cfg = msg0(cfg_cls, "configurationForDefaultMainDisplayMonitor");
        if (cfg) {
          void* mon = msg1(mon_cls, "monitorWithConfiguration:", cfg);
          if (mon) {
            msg0(mon, "retain");
            g_fbs_monitor = mon;
          }
        }
      }
    }
    __sync_lock_release(&g_fbs_init_lock);
  }
  if (g_fbs_monitor) {
    void* layout = msg0(g_fbs_monitor, "currentLayout");
    if (layout) {
      void* elements = msg0(layout, "elements");
      uintptr_t count = msg_uint0(elements, "count");
      void* sel_is_app = sel("isUIApplicationElement");
      void* sel_bid = sel("bundleIdentifier");
      for (uintptr_t i = 0; i < count; ++i) {
        void* el = msg_at(elements, i);
        if (!el) continue;
        if (!msg_bool1(el, "respondsToSelector:", sel_is_app) ||
            !msg_bool1(el, "respondsToSelector:", sel_bid)) {
          continue;
        }
        if (!msg_bool0(el, "isUIApplicationElement")) continue;
        const char* bid = ns_utf8(msg0(el, "bundleIdentifier"));
        if (bid && bid[0] && !is_springboard_bundle(bid)) {
          snprintf(out, cap, "%s", bid);
          return 1;
        }
      }
      return 0;
    }
  }

  typedef const void* (*sbs_frontmost_fn)(void);
  static sbs_frontmost_fn sbs_frontmost = NULL;
  static int sbs_tried = 0;
  if (!sbs_tried) {
    void* h = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices",
                     DARWIN_RTLD_NOW);
    if (h) sbs_frontmost = (sbs_frontmost_fn)dlsym(h, "SBSCopyFrontmostApplicationDisplayIdentifier");
    sbs_tried = 1;
  }
  if (sbs_frontmost) {
    const void* cf_bid = sbs_frontmost();
    if (!cf_bid) return 0;
    bool got = CFStringGetCString(cf_bid, out, (long)cap, CF_STRING_ENCODING_UTF8) != 0;
    CFRelease(cf_bid);
    if (!got || !out[0] || is_springboard_bundle(out)) return 0;
    return 1;
  }
  return -1;
}

static void foreground_watch_work(void* ctx) {
  struct watch_ctx* w = (struct watch_ctx*)ctx;
  uint32_t my_gen = w ? w->gen : 0;
  char target[256];
  if (w) {
    snprintf(target, sizeof target, "%s", w->bundle);
    free(w);
  } else {
    target[0] = '\0';
  }
  if (!target[0]) return;

  long elapsed_ms = 0;
  int seen_fg = 0;
  int sb_streak = 0;
  int unknown_streak = 0;
  int retried_open = 0;

  for (;;) {
    long step_ms = seen_fg ? 350 : 150;
    usleep((unsigned int)(step_ms * 1000));
    elapsed_ms += step_ms;
    if (g_watch_gen != my_gen) return;

    void* pool = objc_autoreleasePoolPush();
    char front[256];
    int rc = query_frontmost_bundle(front, sizeof front);
    objc_autoreleasePoolPop(pool);

    if (g_watch_gen != my_gen) return;

    if (rc == 1 && strcmp(front, target) == 0) {
      if (!seen_fg) {
        seen_fg = 1;
        write_foreground("ACTIVE", target, "fg");
        log_msg("app foreground: %s", target);
      }
      sb_streak = 0;
      unknown_streak = 0;
    } else if (rc == 0) {
      sb_streak++;
      unknown_streak = 0;
      if (seen_fg && sb_streak >= 2) {
        char ms_buf[32];
        snprintf(ms_buf, sizeof ms_buf, "%ld", elapsed_ms);
        log_msg("app exited to SpringBoard: %s (%ld ms)", target, elapsed_ms);
        write_foreground("EXITED", target, ms_buf);
        return;
      }
      if (!seen_fg && !retried_open && elapsed_ms >= 1800 && sb_streak >= 3) {
        retried_open = 1;
        log_msg("retrying launch while still on SpringBoard: %s (%ld ms)", target, elapsed_ms);
        if (g_watch_gen != my_gen) return;
        int fbs_avail = 0;
        if (!try_open_with_fbs(target, &fbs_avail) && !fbs_avail) {
          try_open_with_ls(target);
        }
        if (g_watch_gen != my_gen) return;
        sb_streak = 0;
      } else if (!seen_fg && elapsed_ms >= 9000 && sb_streak >= 3) {
        char ms_buf[32];
        snprintf(ms_buf, sizeof ms_buf, "%ld", elapsed_ms);
        log_msg("app failed to enter foreground: %s (%ld ms)", target, elapsed_ms);
        write_foreground("CRASHED", target, ms_buf);
        return;
      }
    } else if (rc == -1) {
      unknown_streak++;
      if (unknown_streak >= 15) {
        log_msg("foreground monitor unavailable for %s", target);
        return;
      }
    }
  }
}

static void start_foreground_watch(const char* bundle_id) {
  uint32_t gen = ++g_watch_gen;
  struct watch_ctx* w = (struct watch_ctx*)malloc(sizeof *w);
  if (!w) return;
  w->gen = gen;
  snprintf(w->bundle, sizeof w->bundle, "%s", bundle_id);
  write_foreground("LAUNCHING", bundle_id, "0");
  void* q = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  dispatch_async_f(q, w, foreground_watch_work);
}

static void (^const kFbsCompletion)(void*, void*) = ^(void* process, void* error) {
  void* pool = objc_autoreleasePoolPush();
  (void)process;
  g_fbs_ok = (error == NULL) ? 1 : 0;
  if (error) {
    const char* desc = ns_err_desc(error);
    snprintf(g_fbs_err, sizeof g_fbs_err, "%s", desc ? desc : "fbs_error");
    log_msg("FBSOpenApplicationService error: %s", g_fbs_err);
  } else {
    g_fbs_err[0] = '\0';
  }
  objc_autoreleasePoolPop(pool);
  g_fbs_done = 1;
};

static bool try_open_with_ls(const char* bundle_id) {
  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  if (!ws) return false;
  bool ok = msg_bool1(ws, "openApplicationWithBundleID:", ns_str(bundle_id));
  log_msg("LSApplicationWorkspace openApplicationWithBundleID(%s) -> %d", bundle_id, ok ? 1 : 0);
  return ok;
}

static bool try_open_with_fbs(const char* bundle_id, int* fbs_avail) {
  *fbs_avail = 0;
  load_fbs_framework();
  void* cls = cls_named("FBSOpenApplicationService");
  if (!cls) return false;
  void* svc = msg0(cls, "serviceWithDefaultShellEndpoint");
  if (!svc) return false;
  *fbs_avail = 1;
  g_fbs_done = 0;
  g_fbs_ok = 0;
  snprintf(g_fbs_err, sizeof g_fbs_err, "fbs_timeout");
  void* bid_ns = ns_str(bundle_id);
  ((void (*)(void*, void*, void*, void*, void (^)(void*, void*)))objc_msgSend)(
      svc, sel("openApplication:withOptions:completion:"), bid_ns, NULL, kFbsCompletion);
  for (int i = 0; i < 60 && !g_fbs_done; ++i) usleep(50000);
  log_msg("FBSOpenApplicationService(%s) -> done=%d ok=%d", bundle_id, g_fbs_done, g_fbs_ok);
  return g_fbs_done && g_fbs_ok;
}

static bool try_open_with_sbs(const char* bundle_id) {
  typedef int (*sbs_launch_fn)(const void* bundle_id_cf, unsigned char suspended);
  static sbs_launch_fn fn = NULL;
  static int tried = 0;
  if (!tried) {
    void* h = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices",
                     DARWIN_RTLD_NOW);
    if (h) fn = (sbs_launch_fn)dlsym(h, "SBSLaunchApplicationWithIdentifier");
    tried = 1;
  }
  if (!fn) return false;
  const void* cf_bid = CFStringCreateWithCString(NULL, bundle_id, CF_STRING_ENCODING_UTF8);
  if (!cf_bid) return false;
  int rc = fn(cf_bid, 0);
  CFRelease(cf_bid);
  log_msg("SBSLaunchApplicationWithIdentifier(%s) -> %d", bundle_id, rc);
  return rc == 0;
}

static void launch_bundle_id(const char* bundle_id) {
  for (int i = 0; i < 600 && !g_home_ready && access(kHomeReady, DARWIN_F_OK) != 0; ++i) {
    usleep(100000);
  }
  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  if (ws && !msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id))) {
    log_msg("%s not registered yet; waiting for inbox install", bundle_id);
    scan_inbox();
    for (int wait = 0; wait < 10 && !msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id)); ++wait) {
      usleep(250000);
    }
  }

  for (int attempt = 0; attempt < 2; ++attempt) {
    if (attempt > 0) usleep(1000000);
    if (try_open_with_ls(bundle_id)) {
      write_last_launch("OK", bundle_id, "ls");
      start_foreground_watch(bundle_id);
      return;
    }

    int fbs_avail = 0;
    if (try_open_with_fbs(bundle_id, &fbs_avail)) {
      write_last_launch("OK", bundle_id, "fbs");
      start_foreground_watch(bundle_id);
      return;
    }
    if (fbs_avail && attempt == 1) {
      write_last_launch("FAIL", bundle_id, g_fbs_err[0] ? g_fbs_err : "fbs_failed");
      return;
    }
  }

  if (try_open_with_sbs(bundle_id)) {
    write_last_launch("OK", bundle_id, "sbs");
    start_foreground_watch(bundle_id);
    return;
  }
  write_last_launch("FAIL", bundle_id, "open_failed");
}

static void uninstall_bundle_id(const char* bundle_id) {
  void* cls = cls_named("MCMAppContainer");
  if (!cls) return;
  void* err = NULL;
  unsigned char existed = 0;
  void* c = ((void* (*)(void*, void*, void*, unsigned char, unsigned char*, void**))objc_msgSend)(
      cls, sel("containerWithIdentifier:createIfNecessary:existed:error:"), ns_str(bundle_id), 0,
      &existed, &err);
  void* url = msg0(c, "url");
  if (url) {
    void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
    msg2(fm, "removeItemAtURL:error:", url, &err);
    void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
    ((unsigned char (*)(void*, void*, unsigned char, unsigned char, unsigned char))objc_msgSend)(
        ws, sel("_LSPrivateRebuildApplicationDatabasesForSystemApps:internal:user:"), 1, 0, 0);
    log_msg("uninstalled %s", bundle_id);
  }
}

static bool parse_control_text(const char* raw, char* verb_out, size_t verb_cap,
                               char* bid_out, size_t bid_cap) {
  verb_out[0] = '\0';
  bid_out[0] = '\0';
  if (!raw) return false;
  const char* p = raw;
  while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
  if (!*p) return false;

  size_t vi = 0;
  while (*p && *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') {
    if (vi + 1 < verb_cap) verb_out[vi++] = *p;
    ++p;
  }
  verb_out[vi] = '\0';

  while (*p == ' ' || *p == '\t') ++p;
  size_t bi = 0;
  while (*p && *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') {
    if (bi + 1 < bid_cap) bid_out[bi++] = *p;
    ++p;
  }
  bid_out[bi] = '\0';
  return verb_out[0] != '\0' && bid_out[0] != '\0';
}

static void scan_control(void) {
  void* pool = objc_autoreleasePoolPush();
  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  void* names = msg2(fm, "contentsOfDirectoryAtPath:error:", ns_str(kControlDir), NULL);
  void* sorted = msg1(names, "sortedArrayUsingSelector:", sel("compare:"));
  uintptr_t count = msg_uint0(sorted, "count");

  char pending_launch[256];
  pending_launch[0] = '\0';
  int skipped_launches = 0;

  for (uintptr_t i = 0; i < count; ++i) {
    void* item_pool = objc_autoreleasePoolPush();
    void* name_ns = msg_at(sorted, i);
    const char* name = ns_utf8(name_ns);
    if (name && name[0] != '.' && !msg_bool1(name_ns, "hasSuffix:", ns_str(".part"))) {
      void* path_ns = msg1(ns_str(kControlDir), "stringByAppendingPathComponent:", name_ns);
      const char* cpath = ns_utf8(path_ns);
      char text[512];
      text[0] = '\0';
      if (cpath) {
        int fd = open(cpath, DARWIN_O_RDONLY | DARWIN_O_CLOEXEC);
        if (fd >= 0) {
          long nr = read(fd, text, sizeof text - 1);
          if (nr > 0) text[nr] = '\0';
          close(fd);
        }
        if (unlink(cpath) != 0) {
          log_msg("unlink %s failed: %s", cpath, strerror(*__error()));
        }
      }
      char verb[32];
      char bid[256];
      if (parse_control_text(text, verb, sizeof verb, bid, sizeof bid)) {
        if (strcmp(verb, "uninstall") == 0) {
          uninstall_bundle_id(bid);
        } else if (strcmp(verb, "launch") == 0) {
          if (pending_launch[0] != '\0') skipped_launches++;
          snprintf(pending_launch, sizeof pending_launch, "%s", bid);
        }
      }
    }
    objc_autoreleasePoolPop(item_pool);
  }

  if (skipped_launches > 0) {
    log_msg("coalesced %d duplicate/stale launch commands -> %s", skipped_launches, pending_launch);
  }
  if (pending_launch[0] != '\0') {
    launch_bundle_id(pending_launch);
  }
  objc_autoreleasePoolPop(pool);
}

static void control_watcher_work(void* ctx) {
  (void)ctx;
  int cfd = open_wake_fifo(kControlWake);
  for (;;) {
    scan_control();
    char buf[64];
    if (cfd < 0) {
      sleep(2);
      cfd = open_wake_fifo(kControlWake);
    } else {
      long nr = read(cfd, buf, sizeof buf);
      if (nr <= 0 && (nr == 0 || *__error() != DARWIN_EINTR)) {
        close(cfd);
        sleep(1);
        cfd = open_wake_fifo(kControlWake);
      }
    }
  }
}

static void start_control_watcher(void) {
  mkdir("/private/var/mobile", 0755);
  mkdir("/private/var/mobile/Media", 0755);
  mkdir(kControlDir, 0777);
  chmod(kControlDir, 0777);
  void* q = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  dispatch_async_f(q, NULL, control_watcher_work);
}

int main(void) {
  void* pool = objc_autoreleasePoolPush();
  watch_home();
  dlopen("/System/Library/PrivateFrameworks/MobileContainerManager.framework/MobileContainerManager",
         DARWIN_RTLD_NOW);
  dlopen("/System/Library/Frameworks/MobileCoreServices.framework/MobileCoreServices",
         DARWIN_RTLD_NOW);

  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  ((unsigned char (*)(void*, void*, void*, unsigned char, void*, void**))objc_msgSend)(
      fm, sel("createDirectoryAtPath:withIntermediateDirectories:attributes:error:"),
      ns_str(kInboxPath), 1, NULL, NULL);
  ((unsigned char (*)(void*, void*, void*, unsigned char, void*, void**))objc_msgSend)(
      fm, sel("createDirectoryAtPath:withIntermediateDirectories:attributes:error:"),
      ns_str(kControlDir), 1, NULL, NULL);
  int lfd = open(kDaemonLogPath, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                 0644);
  if (lfd >= 0) close(lfd);
  log_msg("starting guest daemon");

  start_control_watcher();

  int fd = open_wake_fifo(kInboxWake);
  for (;;) {
    scan_inbox();
    char buf[64];
    if (fd < 0) {
      sleep(10);
    } else if (read(fd, buf, sizeof buf) < 0 && *__error() != DARWIN_EINTR) {
      objc_autoreleasePoolPop(pool);
      return 1;
    }
  }
}
