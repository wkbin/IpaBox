// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Bundles container, GPU host, setup, and logcat diagnostics into a ZIP file.
 */
final class LogShare {
    private static final long LOG_TAIL = 16L << 20, LOGCAT_TAIL = 4L << 20, CRASH_TAIL = 1L << 20;
    private static final int CRASH_REPORTS = 30;
    private static final String[] LOGS = {
        "ikernel.log", "gpu-host.log", "gpu-probe.log", "fwprep.log", "fwprep-job.log",
        "fwprep-registry.log", "fwprep-camera.log",
    };
    private static final String[] SETTINGS = {"ikernel.args", "ikernel.run", "gpu-host.args", "gpu-driver"};
    private static final String[] CRASH_DIRS = {
        "root/private/var/mobile/Library/Logs/CrashReporter", "root/private/var/root/Library/Logs/CrashReporter",
    };

    private LogShare() { }

    static File collect(Context c) throws IOException {
        File dir = LogProvider.dir(c);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File zip = new File(dir, "ipabox-logs-" + stamp + ".zip");
        File home = Kernel.home(c);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            text(out, "device.txt", "Collected " + new Date() + "\n\n" + SettingsActivity.device(c) + "\n" + listing(home));
            for (String name : LOGS) tail(out, name, new File(home, name), LOG_TAIL);
            for (String name : SETTINGS) tail(out, name, new File(home, name), LOG_TAIL);
            tail(out, "ipabox-daemon.log", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.daemon.log"), CRASH_TAIL);
            tail(out, "last-launch.txt", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.last-launch"), 4096);
            tail(out, "foreground.txt", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.foreground"), 4096);
            logcat(out);
            for (String d : CRASH_DIRS) crashReports(out, new File(home, d));
        }
        return zip;
    }

    static void share(Activity a, File zip) {
        Uri uri = LogProvider.uri(zip);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, zip.getName())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(zip.getName(), uri));
        Intent chooser = Intent.createChooser(send, a.getString(R.string.settings_logs));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[] {new ComponentName(a, InstallActivity.class)});
        a.startActivity(chooser);
    }

    private static String listing(File home) {
        StringBuilder s = new StringBuilder("files/:\n");
        File[] files = home.listFiles();
        if (files == null) return s.append("  (cannot list)\n").toString();
        Arrays.sort(files);
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        for (File f : files)
            s.append("  ").append(f.getName()).append(f.isDirectory() ? "/"
                    : "  " + f.length() + " bytes  " + time.format(new Date(f.lastModified()))).append('\n');
        return s.toString();
    }

    private static void text(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes("UTF-8"));
        out.closeEntry();
    }

    private static void tail(ZipOutputStream out, String name, File f, long max) throws IOException {
        if (!f.isFile()) return;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - max);
            out.putNextEntry(new ZipEntry(name));
            if (from > 0) out.write(("[the first " + from + " of " + len + " bytes are left out]\n").getBytes("UTF-8"));
            r.seek(from);
            if (from > 0) while (r.getFilePointer() < len && r.read() != '\n') { }
            byte[] buf = new byte[64 << 10];
            for (int n; (n = r.read(buf)) > 0; ) out.write(buf, 0, n);
            out.closeEntry();
        } catch (IOException e) {
            out.closeEntry();
        }
    }

    private static void logcat(ZipOutputStream out) throws IOException {
        Process p;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start();
        } catch (IOException e) {
            text(out, "logcat.txt", "logcat did not start: " + e + "\n");
            return;
        }
        byte[] ring = new byte[(int) LOGCAT_TAIL];
        long total = 0;
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; total += n)
                for (int i = 0; i < n; ) {
                    int at = (int) ((total + i) % ring.length), k = Math.min(n - i, ring.length - at);
                    System.arraycopy(buf, i, ring, at, k);
                    i += k;
                }
        } finally {
            p.destroy();
        }
        out.putNextEntry(new ZipEntry("logcat.txt"));
        if (total <= ring.length) out.write(ring, 0, (int) total);
        else {
            int at = (int) (total % ring.length);
            out.write(ring, at, ring.length - at);
            out.write(ring, 0, at);
        }
        out.closeEntry();
    }

    private static void crashReports(ZipOutputStream out, File dir) throws IOException {
        File[] files = dir.listFiles(File::isFile);
        if (files == null || files.length == 0) return;
        Arrays.sort(files, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        String prefix = "crash/" + dir.getParentFile().getParentFile().getParentFile().getName() + "/";
        for (int i = 0; i < Math.min(files.length, CRASH_REPORTS); i++)
            tail(out, prefix + files[i].getName(), files[i], CRASH_TAIL);
    }
}
