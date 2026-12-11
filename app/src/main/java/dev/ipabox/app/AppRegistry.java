// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Scans installed user IPA apps (MCM bundle containers) and core system apps from the container root.
 */
final class AppRegistry {
    private static final String MCM_META = ".com.apple.mobile_container_manager.metadata.plist";
    private static final List<String> PREFERRED_SYSTEM_APPS = Arrays.asList(
            "com.apple.Preferences",
            "com.apple.mobilesafari",
            "com.apple.DocumentsApp",
            "com.apple.mobileslideshow",
            "com.apple.camera",
            "com.apple.mobilenotes",
            "com.apple.mobiletimer",
            "com.apple.calculator",
            "com.apple.mobilecal"
    );
    private static final Set<String> PREFERRED_SYSTEM_SET = new HashSet<>(PREFERRED_SYSTEM_APPS);
    private static final LruCache<String, AppInfo> APP_CACHE = new LruCache<String, AppInfo>(8 << 20) {
        @Override protected int sizeOf(String key, AppInfo info) {
            return 512 + (info.icon == null ? 0 : info.icon.getAllocationByteCount());
        }
    };

    static final class AppInfo {
        final String bundleId;
        final String displayName;
        final String version;
        final File bundleDir;
        final File containerDir;
        final Bitmap icon;
        final boolean system;

        AppInfo(String bundleId, String displayName, String version, File bundleDir, File containerDir,
                Bitmap icon, boolean system) {
            this.bundleId = bundleId;
            this.displayName = displayName;
            this.version = version;
            this.bundleDir = bundleDir;
            this.containerDir = containerDir;
            this.icon = icon;
            this.system = system;
        }
    }

    private AppRegistry() { }

    static List<AppInfo> scanUserApps(Context c) {
        File containers = new File(Kernel.home(c), "root/private/var/containers/Bundle/Application");
        List<AppInfo> apps = new ArrayList<>();
        File[] dirs = containers.listFiles();
        if (dirs == null) return apps;
        for (File containerDir : dirs) {
            if (!containerDir.isDirectory()) continue;
            File[] items = containerDir.listFiles();
            if (items == null) continue;
            for (File item : items) {
                if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
                AppInfo info = readApp(item, containerDir, false, null);
                if (info != null) apps.add(info);
            }
        }
        Collections.sort(apps, (a, b) -> a.displayName.compareToIgnoreCase(b.displayName));
        return apps;
    }

    static List<AppInfo> scanSystemApps(Context c) {
        File sysDir = new File(Kernel.home(c), "root/Applications");
        List<AppInfo> apps = new ArrayList<>();
        File[] items = sysDir.listFiles();
        if (items == null) return apps;
        for (File item : items) {
            if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
            AppInfo info = readApp(item, item, true, PREFERRED_SYSTEM_SET);
            if (info == null) continue;
            String friendly = systemToolLabel(c, info.bundleId, info.displayName);
            apps.add(new AppInfo(info.bundleId, friendly, info.version, info.bundleDir,
                    info.containerDir, info.icon, true));
        }
        Collections.sort(apps, (a, b) -> Integer.compare(
                PREFERRED_SYSTEM_APPS.indexOf(a.bundleId),
                PREFERRED_SYSTEM_APPS.indexOf(b.bundleId)));
        return apps;
    }

    /**
     * Checks if a bundleId is installed by reading only CFBundleIdentifier from Info.plist (no icon decoding).
     */
    static boolean isInstalled(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        File containers = new File(Kernel.home(c), "root/private/var/containers/Bundle/Application");
        File[] dirs = containers.listFiles();
        if (dirs != null) {
            for (File containerDir : dirs) {
                if (!containerDir.isDirectory()) continue;
                File[] items = containerDir.listFiles();
                if (items == null) continue;
                for (File item : items) {
                    if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
                    if (bundleId.equals(readBundleId(item))) return true;
                }
            }
        }
        if (!PREFERRED_SYSTEM_SET.contains(bundleId)) return false;
        File sysDir = new File(Kernel.home(c), "root/Applications");
        File[] sysItems = sysDir.listFiles();
        if (sysItems != null) {
            for (File item : sysItems) {
                if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
                if (bundleId.equals(readBundleId(item))) return true;
            }
        }
        return false;
    }

    /**
     * Finds a single installed user or curated system app, decoding at most that one app's icon.
     */
    static AppInfo findApp(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return null;
        Set<String> target = Collections.singleton(bundleId);
        File containers = new File(Kernel.home(c), "root/private/var/containers/Bundle/Application");
        File[] dirs = containers.listFiles();
        if (dirs != null) {
            for (File containerDir : dirs) {
                if (!containerDir.isDirectory()) continue;
                File[] items = containerDir.listFiles();
                if (items == null) continue;
                for (File item : items) {
                    if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
                    AppInfo info = readApp(item, containerDir, false, target);
                    if (info != null) return info;
                }
            }
        }
        if (!PREFERRED_SYSTEM_SET.contains(bundleId)) return null;
        File sysDir = new File(Kernel.home(c), "root/Applications");
        File[] sysItems = sysDir.listFiles();
        if (sysItems != null) {
            for (File item : sysItems) {
                if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
                AppInfo info = readApp(item, item, true, target);
                if (info != null) {
                    String friendly = systemToolLabel(c, info.bundleId, info.displayName);
                    return new AppInfo(info.bundleId, friendly, info.version, info.bundleDir,
                            info.containerDir, info.icon, true);
                }
            }
        }
        return null;
    }

    private static String systemToolLabel(Context c, String bundleId, String fallback) {
        int resId = 0;
        switch (bundleId) {
            case "com.apple.Preferences": resId = R.string.sys_app_settings; break;
            case "com.apple.mobilesafari": resId = R.string.sys_app_safari; break;
            case "com.apple.DocumentsApp": resId = R.string.sys_app_files; break;
            case "com.apple.mobileslideshow": resId = R.string.sys_app_photos; break;
            case "com.apple.camera": resId = R.string.sys_app_camera; break;
            case "com.apple.mobilenotes": resId = R.string.sys_app_notes; break;
            case "com.apple.mobiletimer": resId = R.string.sys_app_clock; break;
            case "com.apple.calculator": resId = R.string.sys_app_calculator; break;
            case "com.apple.mobilecal": resId = R.string.sys_app_calendar; break;
            default: break;
        }
        return resId != 0 ? c.getString(resId) : fallback;
    }

    static File findDataContainer(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return null;
        File dataRoot = new File(Kernel.home(c), "root/private/var/mobile/Containers/Data/Application");
        File[] dirs = dataRoot.listFiles();
        if (dirs == null) return null;
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            File meta = new File(dir, MCM_META);
            if (!meta.isFile()) continue;
            try {
                Map<String, Object> map = BinaryPlist.parse(meta);
                if (bundleId.equals(BinaryPlist.getString(map, "MCMMetadataIdentifier"))) {
                    return dir;
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        return null;
    }

    static long dataSize(Context c, String bundleId) {
        File dataDir = findDataContainer(c, bundleId);
        if (dataDir == null || !dataDir.isDirectory()) return 0L;
        File[] children = dataDir.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) {
            if (MCM_META.equals(child.getName())) continue;
            total += dirSize(child);
        }
        return total;
    }

    static boolean clearAppData(Context c, String bundleId) {
        File dataDir = findDataContainer(c, bundleId);
        if (dataDir == null) return true;
        File expectedRoot = new File(Kernel.home(c), "root/private/var/mobile/Containers/Data/Application");
        if (!hasCanonicalParent(dataDir, expectedRoot)) return false;
        File[] children = dataDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (MCM_META.equals(child.getName())) continue;
                deleteRecursively(child);
            }
        }
        for (String sub : new String[] {"Documents", "Library/Caches", "Library/Preferences", "tmp"}) {
            new File(dataDir, sub).mkdirs();
        }
        return true;
    }

    static boolean uninstallApp(Context c, AppInfo app) {
        if (app == null || app.system) return false;
        boolean hasDaemon = ContainerBridge.hasDirectLaunchDaemon(c);
        if (hasDaemon && Kernel.isRunning()) {
            ContainerBridge.requestUninstall(c, app.bundleId);
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        File bundleRoot = new File(Kernel.home(c), "root/private/var/containers/Bundle/Application");
        if (app.containerDir != null && app.containerDir.exists() && hasCanonicalParent(app.containerDir, bundleRoot)) {
            if (Kernel.isRunning() && !hasDaemon) {
                Kernel.shutdown();
            }
            deleteRecursively(app.containerDir);
        }
        File dataRoot = new File(Kernel.home(c), "root/private/var/mobile/Containers/Data/Application");
        File dataDir = findDataContainer(c, app.bundleId);
        if (dataDir != null && dataDir.exists() && hasCanonicalParent(dataDir, dataRoot)) {
            deleteRecursively(dataDir);
        }
        HomeShortcuts.removeForApp(c, app.bundleId);
        return true;
    }

    static long clearContainerCache(Context c) {
        long freed = 0L;
        File inbox = new File(Kernel.home(c), "root/private/var/mobile/Media/iDroidInbox");
        File[] inboxFiles = inbox.listFiles();
        if (inboxFiles != null) {
            for (File f : inboxFiles) {
                if (f.getName().endsWith(".part")) {
                    freed += dirSize(f);
                    deleteRecursively(f);
                }
            }
        }
        File home = Kernel.home(c);
        for (String name : new String[] {"gpu-cache", "reims-cache", "shader-cache", "vk-pipeline-cache"}) {
            File cache = new File(home, name);
            if (cache.exists()) {
                freed += dirSize(cache);
                deleteRecursively(cache);
            }
        }
        return freed;
    }

    static final class StorageStats {
        final long runtimeBytes;
        final long appsBytes;
        final long dataBytes;
        final long cacheBytes;

        StorageStats(long runtimeBytes, long appsBytes, long dataBytes, long cacheBytes) {
            this.runtimeBytes = runtimeBytes;
            this.appsBytes = appsBytes;
            this.dataBytes = dataBytes;
            this.cacheBytes = cacheBytes;
        }
    }

    static StorageStats computeStorageStats(Context c) {
        File home = Kernel.home(c);
        File root = new File(home, "root");
        File appsDir = new File(root, "private/var/containers/Bundle/Application");
        File dataDir = new File(root, "private/var/mobile/Containers/Data/Application");
        Set<File> counted = new HashSet<>(Arrays.asList(appsDir, dataDir));
        long apps = dirSize(appsDir);
        long data = dirSize(dataDir);

        long cache = 0L;
        File inbox = new File(root, "private/var/mobile/Media/iDroidInbox");
        File[] inboxFiles = inbox.listFiles();
        if (inboxFiles != null) {
            for (File f : inboxFiles) {
                if (f.getName().endsWith(".part")) {
                    counted.add(f);
                    cache += dirSize(f);
                }
            }
        }
        for (String name : new String[] {"gpu-cache", "reims-cache", "shader-cache", "vk-pipeline-cache", "ikernel.log", "gpu-host.log"}) {
            File f = new File(home, name);
            if (f.exists()) cache += dirSize(f);
        }
        return new StorageStats(dirSize(root, counted), apps, data, cache);
    }

    private static boolean hasCanonicalParent(File child, File expectedParent) {
        try {
            File parent = child.getCanonicalFile().getParentFile();
            return parent != null && parent.equals(expectedParent.getCanonicalFile());
        } catch (IOException e) {
            return false;
        }
    }

    private static long dirSize(File f) {
        return dirSize(f, Collections.emptySet());
    }

    private static long dirSize(File f, Set<File> excluded) {
        if (excluded.contains(f)) return 0L;
        if (f == null || !f.exists() || Files.isSymbolicLink(f.toPath())) return 0L;
        if (f.isFile()) return f.length();
        File[] children = f.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) total += dirSize(child, excluded);
        return total;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        f.delete();
    }

    private static String readBundleId(File appDir) {
        File plist = new File(appDir, "Info.plist");
        if (!plist.isFile()) return null;
        try {
            Map<String, Object> map = BinaryPlist.parse(plist);
            return BinaryPlist.getString(map, "CFBundleIdentifier");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static AppInfo readApp(File appDir, File containerDir, boolean system, Set<String> allowedBundleIds) {
        File plist = new File(appDir, "Info.plist");
        if (!plist.isFile()) return null;
        String cacheKey = appDir.getPath() + ":" + plist.lastModified() + ":" + plist.length();
        AppInfo cached = APP_CACHE.get(cacheKey);
        if (cached != null) {
            return allowedBundleIds == null || allowedBundleIds.contains(cached.bundleId) ? cached : null;
        }
        try {
            Map<String, Object> map = BinaryPlist.parse(plist);
            String bundleId = BinaryPlist.getString(map, "CFBundleIdentifier");
            if (bundleId == null || bundleId.isEmpty()) return null;
            if (allowedBundleIds != null && !allowedBundleIds.contains(bundleId)) return null;
            String displayName = BinaryPlist.getString(map, "CFBundleDisplayName");
            if (displayName == null || displayName.isEmpty()) displayName = BinaryPlist.getString(map, "CFBundleName");
            if (displayName == null || displayName.isEmpty()) displayName = stripSuffix(appDir.getName());
            String version = BinaryPlist.getString(map, "CFBundleShortVersionString");
            if (version == null || version.isEmpty()) version = BinaryPlist.getString(map, "CFBundleVersion");
            if (version == null) version = "";
            Bitmap icon = loadIcon(appDir, BinaryPlist.getIconNames(map));
            AppInfo info = new AppInfo(bundleId, displayName, version, appDir, containerDir, icon, system);
            APP_CACHE.put(cacheKey, info);
            return info;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String stripSuffix(String name) {
        return name.endsWith(".app") ? name.substring(0, name.length() - 4) : name;
    }

    private static Bitmap loadIcon(File appDir, List<String> prefixes) {
        List<String> lowerPrefixes = new ArrayList<>();
        if (prefixes != null) {
            for (String prefix : prefixes) {
                if (prefix == null || prefix.isEmpty()) continue;
                lowerPrefixes.add(prefix.toLowerCase(Locale.ROOT));
                for (String cand : new String[] {prefix + "@3x.png", prefix + "@2x.png", prefix + ".png", prefix}) {
                    Bitmap b = decodeIconFile(new File(appDir, cand));
                    if (b != null) return b;
                }
            }
        }
        for (String fallback : new String[] {"AppIcon60x60@3x.png", "AppIcon60x60@2x.png", "Icon.png"}) {
            Bitmap b = decodeIconFile(new File(appDir, fallback));
            if (b != null) return b;
        }
        File[] files = appDir.listFiles();
        if (files == null) return null;
        List<File> matches = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!n.endsWith(".png")) continue;
            if (n.contains("launch") || n.contains("default")) continue;
            boolean matched = n.startsWith("appicon") || n.startsWith("icon");
            if (!matched) {
                for (String lp : lowerPrefixes) {
                    if (n.startsWith(lp)) {
                        matched = true;
                        break;
                    }
                }
            }
            if (matched) matches.add(f);
        }
        Collections.sort(matches, (a, b) -> {
            int r = Integer.compare(iconRank(b.getName()), iconRank(a.getName()));
            return r != 0 ? r : Long.compare(b.length(), a.length());
        });
        for (File f : matches) {
            Bitmap b = decodeIconFile(f);
            if (b != null) return b;
        }
        return null;
    }

    private static int iconRank(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("@3x")) return 3;
        if (n.contains("@2x")) return 2;
        return 1;
    }

    private static Bitmap decodeIconFile(File f) {
        if (!f.isFile()) return null;
        try {
            byte[] raw = ApplePng.readBytes(f);
            ApplePng.DecodedPixels decoded = ApplePng.decodeCgbi(raw);
            if (decoded != null) {
                return Bitmap.createBitmap(decoded.argb, decoded.width, decoded.height, Bitmap.Config.ARGB_8888);
            }
            return BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
