// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs guest audio HAL, daemon/installer binary, launchd job entry, and shallow 8-bit
 * framebuffer preference into the container root at boot.
 */
final class GuestFiles {
    private static final String TAG = "IpaBox";
    private static final String STAMP_FILE = "guest-files.stamp";

    private GuestFiles() { }

    @SuppressWarnings("deprecation")
    static String installStamp(Context c) {
        try {
            android.content.pm.PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            long ver = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.lastUpdateTime + " " + ver + " " + android.os.Build.FINGERPRINT;
        } catch (Exception e) {
            return android.os.Build.FINGERPRINT;
        }
    }

    private static boolean isUpToDate(Context c, File root) {
        File stamp = new File(Kernel.home(c), STAMP_FILE);
        if (!stamp.isFile()) return false;
        try {
            String saved = new String(readAll(stamp), StandardCharsets.UTF_8).trim();
            if (!installStamp(c).equals(saved)) return false;
        } catch (IOException e) {
            return false;
        }
        return new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver/iDroidAudio").isFile()
                && new File(root, "usr/libexec/idroid-installd").isFile()
                && new File(root, "usr/libexec/idroid-dns").isFile()
                && new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist").isFile();
    }

    private static void writeStamp(File stampFile, String value) {
        try {
            File fresh = new File(stampFile.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write((value + "\n").getBytes(StandardCharsets.UTF_8));
            }
            fresh.renameTo(stampFile);
        } catch (IOException ignored) { }
    }

    static void install(Context c, File root) {
        timeZone(root);
        if (isUpToDate(c, root)) {
            return;
        }
        copy(c, "assets/audio/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
        installDaemons(c, root);
        daemonJobs(c, root);
        shallowFramebuffer(root);
        registry(c, root);
        camera(c, root);
        writeStamp(new File(Kernel.home(c), STAMP_FILE), installStamp(c));
    }

    private static void camera(Context c, File root) {
        File staging = new File(c.getFilesDir(), "camera-provider");
        if (copy(c, "assets/camera/", staging) == 0) return;
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        try {
            org.json.JSONObject lenses = CameraLink.capabilities(c);
            File inventory = new File(c.getFilesDir(), "camera-capabilities.json");
            android.util.AtomicFile file = new android.util.AtomicFile(inventory);
            FileOutputStream out = file.startWrite();
            try {
                out.write(lenses.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException e) {
                file.failWrite(out);
                throw e;
            }
            if (lenses.length() == 0) return;
            Process p = new ProcessBuilder(fwprep.getPath(), "camera", root.getPath(),
                    new File(staging, "ISP.mediacapture").getPath(), inventory.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(c.getFilesDir(), "fwprep-camera.log")).start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, "Camera preparation timed out");
            } else if (p.exitValue() != 0) Log.w(TAG, "Camera preparation failed (files/fwprep-camera.log)");
        } catch (IOException | android.hardware.camera2.CameraAccessException | org.json.JSONException | SecurityException e) {
            Log.w(TAG, "Cannot prepare camera", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean needsDaemonUpdate(Context c, File root) {
        if (isUpToDate(c, root)) return false;
        byte[] audioDriver = readApkAsset(c, "assets/audio/iDroidAudio.driver/iDroidAudio");
        if (audioDriver != null) {
            File targetAudio = new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver/iDroidAudio");
            try {
                if (!targetAudio.isFile() || targetAudio.length() != audioDriver.length
                        || !Arrays.equals(audioDriver, readAll(targetAudio))) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        byte[] dnsBin = readApkAsset(c, "assets/daemons/idroid-dns");
        if (dnsBin != null) {
            File targetDns = new File(root, "usr/libexec/idroid-dns");
            try {
                if (!targetDns.isFile() || targetDns.length() != dnsBin.length
                        || !Arrays.equals(dnsBin, readAll(targetDns))) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        if (!new File(root, "System/Library/MediaCapture/ISP.mediacapture").isFile()) {
            try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
                if (apk.getEntry("assets/camera/ISP.mediacapture") != null
                        && CameraLink.capabilities(c).length() > 0) {
                    return true;
                }
            } catch (Exception ignored) { }
        }
        if (!ContainerBridge.hasDirectLaunchDaemon(c)) return false;
        byte[] bytes = readApkAsset(c, "assets/daemon/ipabox-daemon");
        if (bytes == null) return false;
        File target = new File(root, "usr/libexec/idroid-installd");
        if (!target.isFile() || target.length() != bytes.length) return true;
        try {
            return !Arrays.equals(bytes, readAll(target));
        } catch (IOException e) {
            return true;
        }
    }

    private static void installDaemons(Context c, File root) {
        File libexec = new File(root, "usr/libexec");
        int count = copy(c, "assets/daemons/", libexec);
        if (count == 0) {
            copy(c, "assets/installer/", libexec);
        }
        if (ContainerBridge.hasDirectLaunchDaemon(c)) {
            byte[] bytes = readApkAsset(c, "assets/daemon/ipabox-daemon");
            if (bytes != null) writeExecutable(new File(libexec, "idroid-installd"), bytes);
        }
    }

    private static boolean writeExecutable(File target, byte[] bytes) {
        try {
            target.getParentFile().mkdirs();
            if (target.exists() && target.length() == bytes.length && Arrays.equals(bytes, readAll(target))) return true;
            File fresh = new File(target.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(bytes);
            }
            if (!fresh.renameTo(target)) return false;
            target.setExecutable(true, false);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot install daemon", e);
            return false;
        }
    }

    private static void shallowFramebuffer(File root) {
        File f = new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist");
        String key = "CAEnableDeepFramebuffer";
        try {
            if (f.exists() && new String(readAll(f), StandardCharsets.ISO_8859_1).contains(key)) return;
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) throw new IOException("no " + f.getParent());
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>" + key + "</key>\n\t<false/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set CAEnableDeepFramebuffer", e);
        }
    }

    private static void timeZone(File root) {
        String zone = java.util.TimeZone.getDefault().getID();
        if (!zone.matches("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")) return;
        if (!new File(root, "usr/share/zoneinfo.default/" + zone).isFile()) {
            Log.w(TAG, "iOS's zone data has no " + zone + ": time zone stays as it is");
            return;
        }
        File link = new File(root, "private/var/db/timezone/localtime");
        String target = "/var/db/timezone/zoneinfo/" + zone;
        try {
            if (target.equals(android.system.Os.readlink(link.getPath()))) return;
        } catch (android.system.ErrnoException ignored) { }
        try {
            File fresh = new File(link.getPath() + ".new");
            fresh.delete();
            link.getParentFile().mkdirs();
            android.system.Os.symlink(target, fresh.getPath());
            android.system.Os.rename(fresh.getPath(), link.getPath());
        } catch (android.system.ErrnoException e) {
            Log.w(TAG, "cannot set iOS's time zone", e);
        }
    }

    private static void registry(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File tree = new File(FirmwareDownload.dir(c), "DeviceTree.d27ap.im4p");
        java.util.List<String> cmd = new java.util.ArrayList<>(
                Arrays.asList(fwprep.getPath(), "registry", "-root", root.getPath()));
        if (tree.exists()) cmd.add(tree.getPath());
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-registry.log"))
                    .start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot update IOKit registry", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void daemonJobs(Context c, File root) {
        if (!new File(root, "System/Library/xpc/launchd.plist").exists()) return;
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: cannot register guest daemons");
                return;
            }
            Process p = new ProcessBuilder(fwprep.getPath(), "job", "-root", root.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot register guest daemons", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] readApkAsset(Context c, String entryName) {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            ZipEntry e = apk.getEntry(entryName);
            if (e == null) return null;
            try (InputStream in = apk.getInputStream(e)) {
                return readAll(in);
            }
        } catch (IOException e) {
            return null;
        }
    }

    private static int copy(Context c, String prefix, File to) {
        int files = 0;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                files++;
                File f = new File(to, e.getName().substring(prefix.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in);
                }
                if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) continue;
                File fresh = new File(f.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                }
                if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                f.setExecutable(true, false);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
        return files;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}
