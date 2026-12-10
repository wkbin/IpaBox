// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Scans installed user IPA apps (MCM bundle containers) and core system apps from the container root.
 */
final class AppRegistry {
    static final class AppInfo {
        final String bundleId;
        final String displayName;
        final String version;
        final File bundleDir;
        final Bitmap icon;
        final boolean system;

        AppInfo(String bundleId, String displayName, String version, File bundleDir, Bitmap icon, boolean system) {
            this.bundleId = bundleId;
            this.displayName = displayName;
            this.version = version;
            this.bundleDir = bundleDir;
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
                AppInfo info = readApp(item, false);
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
        List<String> preferred = Arrays.asList(
                "com.apple.Preferences",
                "com.apple.mobilesafari",
                "com.apple.DocumentsApp",
                "com.apple.mobileslideshow",
                "com.apple.mobilecal",
                "com.apple.mobilenotes"
        );
        for (File item : items) {
            if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
            AppInfo info = readApp(item, true);
            if (info != null && preferred.contains(info.bundleId)) apps.add(info);
        }
        Collections.sort(apps, (a, b) -> a.displayName.compareToIgnoreCase(b.displayName));
        return apps;
    }

    private static AppInfo readApp(File appDir, boolean system) {
        File plist = new File(appDir, "Info.plist");
        if (!plist.isFile()) return null;
        try {
            Map<String, Object> map = BinaryPlist.parse(plist);
            String bundleId = BinaryPlist.getString(map, "CFBundleIdentifier");
            if (bundleId == null || bundleId.isEmpty()) return null;
            String displayName = BinaryPlist.getString(map, "CFBundleDisplayName");
            if (displayName == null || displayName.isEmpty()) displayName = BinaryPlist.getString(map, "CFBundleName");
            if (displayName == null || displayName.isEmpty()) displayName = stripSuffix(appDir.getName());
            String version = BinaryPlist.getString(map, "CFBundleShortVersionString");
            if (version == null || version.isEmpty()) version = BinaryPlist.getString(map, "CFBundleVersion");
            if (version == null) version = "";
            Bitmap icon = loadIcon(appDir, BinaryPlist.getFirstIconName(map));
            return new AppInfo(bundleId, displayName, version, appDir, icon, system);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String stripSuffix(String name) {
        return name.endsWith(".app") ? name.substring(0, name.length() - 4) : name;
    }

    private static Bitmap loadIcon(File appDir, String prefix) {
        String[] candidates = prefix == null
                ? new String[] {"AppIcon60x60@3x.png", "AppIcon60x60@2x.png", "Icon.png"}
                : new String[] {prefix + "@3x.png", prefix + "@2x.png", prefix + ".png", prefix};
        for (String name : candidates) {
            Bitmap b = decodeIconFile(new File(appDir, name));
            if (b != null) return b;
        }
        File[] files = appDir.listFiles();
        if (files == null) return null;
        String lowerPrefix = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<File> matches = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!n.endsWith(".png")) continue;
            if (n.contains("launch") || n.contains("default")) continue;
            if ((!lowerPrefix.isEmpty() && n.startsWith(lowerPrefix))
                    || n.startsWith("appicon") || n.startsWith("icon")) {
                matches.add(f);
            }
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
            byte[] png = ApplePng.normalize(f);
            return BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
