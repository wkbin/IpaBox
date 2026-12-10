// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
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
        return sendCommand(c, "launch " + bundleId + "\n");
    }

    static boolean requestUninstall(Context c, String bundleId) {
        return sendCommand(c, "uninstall " + bundleId + "\n");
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
