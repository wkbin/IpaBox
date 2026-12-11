// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.provider.Settings;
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
 * using isolated IpaBox sockets, Mali-G925 / Adreno Turnip fallback, and 120 Hz options.
 */
final class GpuHost {
    private static final String TAG = "IpaBox";
    private static final String SOCKET = "@dev.ipabox.app.gpu";
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libipaboxrelay.so"};
    static final String TURNIP = "libvulkan_freedreno.so";
    private static final String SHIM = "libidroid_vulkan.so";
    private static final String DRIVER = "gpu-driver";
    private static final String BUNDLE_STAMP = "gpu-bundle.stamp";
    private static volatile Process hostProcess;

    private GpuHost() { }

    static boolean isHostAlive() {
        Process p = hostProcess;
        return p != null && p.isAlive();
    }

    static void clearHostProcess() {
        hostProcess = null;
    }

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
            for (boolean turnip : drivers(c, home)) {
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                List<String> flags = Kernel.lines(new File(home, "gpu-host.args"));
                if (flags.isEmpty()) cmd.add("-v"); else cmd.addAll(flags);
                int[] panel = panel(home);
                if (panel != null) {
                    Collections.addAll(cmd, "--mode", panel[0] + "x" + panel[1]);
                }
                Collections.addAll(cmd, "--display", libs + "/libipaboxrelay.so", SOCKET);
                long from = log.length();
                Process p = launch(cmd, dir, log);
                if (listens(p, log, from, SOCKET)) {
                    hostProcess = p;
                    Log.i(TAG, "GPU host is up (" + (turnip ? "Turnip" : "system driver") + ")");
                    remember(c, home, turnip);
                    return options(c, home);
                }
                boolean ended = end(p);
                Log.w(TAG, "GPU host failed to start with " + (turnip ? "Turnip" : "system driver"));
                if (!ended) break;
            }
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
        File home = Kernel.home(c);
        File dir = new File(home, "gpu"), log = new File(home, "gpu-probe.log");
        new File(dir, "tmp").mkdirs();
        log.delete();
        try {
            for (boolean turnip : drivers(c, null)) {
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                Collections.addAll(cmd, "-v", SOCKET + "-probe");
                long from = log.length();
                Process p = launch(cmd, dir, log);
                boolean up = listens(p, log, from, SOCKET + "-probe");
                boolean ended = end(p);
                if (up) {
                    remember(c, home, turnip);
                    return Probe.YES;
                }
                if (!ended) break;
            }
            Log.w(TAG, "GPU probe failed (files/gpu-probe.log)");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "GPU probe error", e);
        }
        return Probe.REFUSED;
    }

    /** Short GPU probe log summary for SetupActivity failure diagnosis. */
    static String probeDetail(Context c, Probe outcome) {
        StringBuilder detail = new StringBuilder();
        if (outcome != Probe.NO_HOST) {
            File log = new File(Kernel.home(c), "gpu-probe.log");
            try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
                byte[] b = new byte[(int) Math.min(r.length(), 65536)];
                r.readFully(b);
                for (String line : new String(b, java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    line = line.trim();
                    if (!line.contains("the device is below the runtime floor: it lacks")
                            && !line.contains("the device is below the runtime's floor: it lacks")
                            && !line.startsWith("gpu-host:")
                            && !line.startsWith("reims-vgpu:")) continue;
                    int limit = Math.min(1024, 4096 - detail.length() - (detail.length() > 0 ? 1 : 0));
                    if (limit < 2) break;
                    if (detail.length() > 0) detail.append('\n');
                    detail.append(line.length() > limit ? line.substring(0, limit - 1) + "…" : line);
                    if (detail.length() >= 4096) break;
                }
            } catch (IOException ignored) { }
        }
        return outcome.name() + "\n" + (detail.length() == 0
                ? c.getString(R.string.gpu_detail_missing) : detail.toString());
    }

    private static List<Boolean> drivers(Context c, File home) {
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        boolean carried = new File(libs, TURNIP).exists() && new File(libs, SHIM).exists();
        boolean last = carried && home != null
                && Kernel.lines(new File(home, DRIVER)).equals(Arrays.asList("turnip", stamp(c)));
        List<Boolean> order = new ArrayList<>();
        order.add(last);
        if (carried) order.add(!last);
        return order;
    }

    private static List<String> driver(Context c, boolean turnip) {
        List<String> o = new ArrayList<>();
        if (!turnip) return o;
        Collections.addAll(o, "--env", "TU_DEBUG=noubwc", "--driver", c.getApplicationInfo().nativeLibraryDir);
        return o;
    }

    private static void remember(Context c, File home, boolean turnip) {
        if (home == null) return;
        String record = (turnip ? "turnip" : "system") + "\n" + stamp(c) + "\n";
        try (OutputStream out = new FileOutputStream(new File(home, DRIVER))) {
            out.write(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record GPU driver", e);
        }
    }

    private static String stamp(Context c) {
        long installed = 0;
        try {
            installed = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "no package info", e);
        }
        return installed + " " + android.os.Build.FINGERPRINT;
    }

    private static boolean end(Process p) throws InterruptedException {
        p.destroy();
        if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
        p.destroyForcibly();
        return p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static Process launch(List<String> cmd, File dir, File log) throws IOException {
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        b.environment().put("HOME", dir.getPath());
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        return b.start();
    }

    private static boolean listens(Process p, File log, long from, String socket)
            throws InterruptedException {
        String ready = "gpu-host: listening on " + socket + "\n";
        for (int i = 0; i < 750; i++) {
            boolean said = says(log, from, ready);
            if (!p.isAlive()) return false;
            if (said) return true;
            Thread.sleep(20);
        }
        return false;
    }

    private static int[] panel(File home) {
        int w = 0, h = 0;
        for (String line : Kernel.lines(new File(home, "root/System/Library/Caches/idroid/identity"))) {
            try {
                if (line.startsWith("panel_width=")) w = Integer.parseInt(line.substring(12).trim());
                else if (line.startsWith("panel_height=")) h = Integer.parseInt(line.substring(13).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return w > 0 && h > 0 ? new int[]{w, h} : null;
    }

    private static List<String> options(Context c, File home) {
        List<String> o = new ArrayList<>();
        Collections.addAll(o, "--gpu", SOCKET);
        // Not cameracaptured, ISP provider or not: it creates compute and render pipelines
        // the runtime refuses (StyleEngine's argument-buffer textures, a YCbCr transform's
        // format) and retries the creation hundreds of times a second, each attempt a full
        // translation in gpu-host.
        Collections.addAll(o, "--gpu-not", "cameracaptured");
        Collections.addAll(o,
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                "--guest-env", "RB_DISABLE_GPU=1",
                "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1");
        if (ContainerSettings.isDisableBackdropCompute(c)) {
            Collections.addAll(o, "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1");
        }
        if (ContainerSettings.isHighRefreshEnabled(c)) {
            // Pace iOS at the rate the system allows (respecting peak_refresh_rate and battery saver)
            // rather than exceeding it with the highest advertised mode.
            float allowed = 0;
            DisplayManager dm = c.getSystemService(DisplayManager.class);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                float peak = Settings.System.getFloat(c.getContentResolver(), "peak_refresh_rate", 0);
                if (Settings.Global.getInt(c.getContentResolver(), "low_power", 0) != 0)
                    peak = Math.min(peak == 0 ? 60 : peak, 60);
                Display.Mode cur = d.getMode();
                float active = cur != null ? cur.getRefreshRate() : 60f;
                for (Display.Mode m : d.getSupportedModes()) {
                    if ((cur == null || (m.getPhysicalWidth() == cur.getPhysicalWidth()
                            && m.getPhysicalHeight() == cur.getPhysicalHeight()))
                            && (peak == 0 || m.getRefreshRate() <= peak + 1)) {
                        allowed = Math.max(allowed, m.getRefreshRate());
                    }
                }
                if (allowed == 0) allowed = peak == 0 ? active : Math.min(active, peak);
            }
            if (allowed >= 10) Collections.addAll(o, "--refresh", String.valueOf(Math.round(allowed)));
        }
        return o;
    }

    private static void installBundle(Context c, File to) throws IOException {
        File stampFile = new File(Kernel.home(c), BUNDLE_STAMP);
        String expected = GuestFiles.installStamp(c);
        if (stampFile.isFile() && new File(to, "reims-graphics").isFile()) {
            try {
                String saved = new String(readAll(stampFile), java.nio.charset.StandardCharsets.UTF_8).trim();
                if (expected.equals(saved)) return;
            } catch (IOException ignored) { }
        }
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
        try {
            File fresh = new File(stampFile.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write((expected + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fresh.renameTo(stampFile);
        } catch (IOException ignored) { }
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
