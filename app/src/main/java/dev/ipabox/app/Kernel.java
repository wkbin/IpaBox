// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Container process lifecycle manager: boots ikernel + GPU host, tracks running status,
 * and gracefully stops gpu-host via SIGTERM so Vulkan pipeline caches flush to disk.
 */
final class Kernel {
    private static final String TAG = "IpaBox";
    private static final long HOST_EXIT_MS = 3000;
    private static Process process;
    private static volatile boolean bootedWithGpu;

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static File home(Context c) {
        return c.getFilesDir();
    }

    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    static boolean isRunning() {
        return (process != null && process.isAlive()) || panelAnswers();
    }

    static boolean isGpuHostRunning() {
        if (GpuHost.isHostAlive()) return true;
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return false;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/" + GpuHost.HOST)) return true;
            } catch (ErrnoException ignored) { }
        }
        return false;
    }

    static boolean isHealthy(Context c) {
        if (!isRunning()) return false;
        boolean expectGpu = bootedWithGpu
                || (ContainerSettings.isGpuEnabled(c)
                    && new File(c.getApplicationInfo().nativeLibraryDir, GpuHost.HOST).exists()
                    && !new File(home(c), "no-gpu").exists());
        return !expectGpu || isGpuHostRunning();
    }

    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        boolean daemonUpdateNeeded = GuestFiles.needsDaemonUpdate(c, new File(home(c), "root"));
        if (!daemonUpdateNeeded && isHealthy(c)) {
            if (ContainerSettings.isKeepAliveEnabled(c)) ContainerKeepAliveService.start(c);
            return State.RUNNING;
        }
        killAll();
        BatteryLink.start(c);
        File home = home(c);
        HomeReady.forget(c);
        ContainerBridge.clearPendingLaunchCommands(c);
        ContainerBridge.clearLastLaunchResult(c);
        ContainerBridge.clearForegroundState(c);
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        List<String> cmd = new ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        GuestFiles.install(c, new File(home, "root"));
        List<String> gpu = GpuHost.start(c, home);
        bootedWithGpu = !gpu.isEmpty();
        cmd.addAll(gpu);
        if (gpu.isEmpty()) {
            cmd.add("--guest-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        cmd.addAll(lines(new File(home, "ikernel.args")));
        List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            if (ContainerSettings.isKeepAliveEnabled(c)) ContainerKeepAliveService.start(c);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    static boolean started() {
        return process != null;
    }

    static boolean ended() {
        return process != null && !process.isAlive();
    }

    static String why(Context c) {
        File log = new File(home(c), "ikernel.log");
        final int tail = 64 * 1024;
        try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            long from = Math.max(0, f.length() - tail);
            f.seek(from);
            byte[] b = new byte[(int) (f.length() - from)];
            f.readFully(b);
            String[] lines = new String(b, StandardCharsets.UTF_8).split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                if (line.contains("guest breakpoint") || line.contains("exits, status")
                        || line.contains("panic") || line.contains("abort")) {
                    return line.length() > 200 ? line.substring(0, 200) : line;
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot read the end of " + log, e);
        }
        return null;
    }

    static List<String> lines(File f) {
        List<String> args = new ArrayList<>();
        if (!f.exists()) return args;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    static synchronized void shutdown() {
        ContainerKeepAliveService.stopRunningInstance();
        ContainerActivity.clearLastActiveBundle();
        killAll();
        process = null;
        bootedWithGpu = false;
    }

    static synchronized void shutdown(Context c) {
        shutdown();
        HomeReady.forget(c);
        ContainerBridge.clearPendingLaunchCommands(c);
        ContainerBridge.clearLastLaunchResult(c);
        ContainerBridge.clearForegroundState(c);
    }

    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PanelLink.PORT), 250);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void killAll() {
        GpuHost.clearHostProcess();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        List<Integer> hosts = new ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
            } catch (ErrnoException x) {
                continue;
            }
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/libikernel.so")) {
                    android.os.Process.killProcess(pid);
                } else if (exe.endsWith("/" + GpuHost.HOST)) {
                    hosts.add(pid);
                } else {
                    for (String program : GpuHost.PROGRAMS)
                        if (exe.endsWith("/" + program)) android.os.Process.killProcess(pid);
                }
            } catch (ErrnoException x) {
                // ignore
            }
        }
        for (int pid : hosts) {
            try {
                Os.kill(pid, OsConstants.SIGTERM);
            } catch (ErrnoException ignored) { }
        }
        long deadline = android.os.SystemClock.uptimeMillis() + HOST_EXIT_MS;
        for (int pid : hosts) {
            while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (new File("/proc/" + pid).exists()) android.os.Process.killProcess(pid);
        }
    }
}
