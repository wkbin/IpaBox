// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Host-to-guest command channel over /private/var/mobile/Media/IpaBoxControl.
 */
final class ContainerBridge {
    private static final String TAG = "IpaBox";
    private static Boolean cachedHasDaemon;

    private ContainerBridge() { }

    static synchronized boolean hasDirectLaunchDaemon(Context c) {
        if (cachedHasDaemon != null) return cachedHasDaemon;
        boolean found = false;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if ("assets/daemon/ipabox-daemon".equals(e.getName())) {
                    found = true;
                    break;
                }
            }
        } catch (IOException ignored) { }
        cachedHasDaemon = found;
        return found;
    }

    static boolean requestLaunch(Context c, String bundleId) {
        clearPendingLaunchCommands(c);
        boolean queued = sendCommand(c, "launch " + bundleId + "\n");
        if (queued) Log.i(TAG, "queued launch " + bundleId);
        return queued;
    }

    static boolean requestUninstall(Context c, String bundleId) {
        return sendCommand(c, "uninstall " + bundleId + "\n");
    }

    static void clearPendingLaunchCommands(Context c) {
        File dir = new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name.endsWith(".cmd") || name.endsWith(".part")) {
                f.delete();
            }
        }
    }

    static void clearLastLaunchResult(Context c) {
        File f = new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl/.last-launch");
        if (f.exists()) f.delete();
    }

    static String readLastLaunchResult(Context c) {
        return readSmallFile(new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl/.last-launch"));
    }

    static void clearForegroundState(Context c) {
        File f = new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl/.foreground");
        if (f.exists()) f.delete();
    }

    static String readForegroundState(Context c) {
        return readSmallFile(new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl/.foreground"));
    }

    private static String readSmallFile(File f) {
        if (!f.isFile() || f.length() == 0 || f.length() > 4096) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8").trim();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean sendCommand(Context c, String cmd) {
        File dir = new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl");
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        File part = new File(dir, stamp + ".part");
        File ready = new File(dir, stamp + ".cmd");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(cmd.getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(ready)) {
                part.delete();
                return false;
            }
            wake(new File(dir, ".wake"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot queue control command", e);
            part.delete();
            return false;
        }
    }

    private static void wake(File fifo) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {'\n'}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException e) {
            Log.i(TAG, "control daemon not reading yet (" + e.getMessage() + ")");
        }
    }
}
