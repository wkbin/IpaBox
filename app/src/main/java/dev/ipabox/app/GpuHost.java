// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Hardware Vulkan GPU host launcher (libgpuhost.so + libreims_vgpu.so + libreims_vgpu_compile.so)
 * using isolated IpaBox sockets and Mali-G925 / 120 Hz options.
 */
final class GpuHost {
    private static final String TAG = "IpaBox";
    private static final String SOCKET = "@dev.ipabox.app.gpu";
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libipaboxrelay.so"};

    private GpuHost() { }

    static List<String> start(Context c, File home) {
        if (!ContainerSettings.isGpuEnabled(c)) return Collections.emptyList();
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists() || new File(home, "no-gpu").exists()) return Collections.emptyList();
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        new File(dir, "tmp").mkdirs();
        try {
            installBundle(c, new File(home, "root/System/Library/Extensions/reims-graphics.bundle"));
            log.delete();
            List<String> cmd = new ArrayList<>();
            cmd.add(host.getPath());
            List<String> flags = Kernel.lines(new File(home, "gpu-host.args"));
            if (flags.isEmpty()) cmd.add("-v"); else cmd.addAll(flags);
            Collections.addAll(cmd, "--display", libs + "/libipaboxrelay.so", SOCKET);
            ProcessBuilder b = new ProcessBuilder(cmd)
                    .directory(dir)
                    .redirectErrorStream(true)
                    .redirectOutput(log);
            b.environment().put("HOME", dir.getPath());
            b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
            long from = log.length();
            Process p = b.start();
            for (int i = 0; i < 150; i++) {
                boolean said = says(log, from, "gpu-host: listening on " + SOCKET + "\n");
                if (!p.isAlive()) break;
                if (said) {
                    Log.i(TAG, "GPU host is up");
                    return options(c);
                }
                Thread.sleep(100);
            }
            end(p);
            Log.w(TAG, "GPU host failed to start; falling back to CPU");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "GPU host error; falling back to CPU", e);
        }
        return Collections.emptyList();
    }

    enum Probe { YES, NO_HOST, REFUSED }

    static Probe probe(Context c) {
        File host = new File(c.getApplicationInfo().nativeLibraryDir, HOST);
        if (!host.exists()) return Probe.NO_HOST;
        File dir = new File(Kernel.home(c), "gpu"), log = new File(Kernel.home(c), "gpu-probe.log");
        new File(dir, "tmp").mkdirs();
        log.delete();
        Process p = null;
        try {
            long from = log.length();
            ProcessBuilder b = new ProcessBuilder(host.getPath(), "-v", SOCKET + "-probe")
                    .directory(dir)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            b.environment().put("HOME", dir.getPath());
            b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
            p = b.start();
            boolean up = false;
            for (int i = 0; i < 150; i++) {
                boolean said = says(log, from, "gpu-host: listening on " + SOCKET + "-probe\n");
                if (!p.isAlive()) break;
                if (said) {
                    up = true;
                    break;
                }
                Thread.sleep(100);
            }
            end(p);
            p = null;
            return up ? Probe.YES : Probe.REFUSED;
        } catch (IOException | InterruptedException e) {
            return Probe.REFUSED;
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    private static boolean end(Process p) throws InterruptedException {
        p.destroy();
        if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
        p.destroyForcibly();
        return p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static List<String> options(Context c) {
        List<String> o = new ArrayList<>();
        Collections.addAll(o, "--gpu", SOCKET, "--gpu-not", "cameracaptured",
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                "--guest-env", "RB_DISABLE_GPU=1",
                "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1");
        if (ContainerSettings.isDisableBackdropCompute(c)) {
            Collections.addAll(o, "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1");
        }
        if (ContainerSettings.isHighRefreshEnabled(c)) {
            float fastest = 0;
            DisplayManager dm = c.getSystemService(DisplayManager.class);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d != null) for (Display.Mode m : d.getSupportedModes()) fastest = Math.max(fastest, m.getRefreshRate());
            if (Math.round(fastest) > 60) Collections.addAll(o, "--refresh", String.valueOf(Math.round(fastest)));
        }
        return o;
    }

    private static void installBundle(Context c, File to) throws IOException {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(BUNDLE)) continue;
                File f = new File(to, e.getName().substring(BUNDLE.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                try (InputStream in = apk.getInputStream(e)) {
                    byte[] bytes = readAll(in);
                    if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) continue;
                    File fresh = new File(f.getPath() + ".new");
                    try (OutputStream out = new FileOutputStream(fresh)) {
                        out.write(bytes);
                    }
                    if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                }
            }
        }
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

    private static boolean says(File log, long from, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            r.seek(Math.min(from, r.length()));
            byte[] b = new byte[(int) Math.min(r.length() - r.getFilePointer(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
