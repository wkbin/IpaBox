// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Bidirectional volume bridge between iOS iDroidAudio HAL and Android STREAM_MUSIC via volume.sock.
 */
final class VolumeLink {
    private static final int MAGIC = 0x4C564449;  // 'IDVL'

    interface Listener {
        void onVolume(float volume);
    }

    private final String path;
    private final Listener listener;
    private final LinkedBlockingQueue<Float> outgoing = new LinkedBlockingQueue<>();
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private Thread thread;

    VolumeLink(String socketPath, Listener listener) {
        this.path = socketPath;
        this.listener = listener;
    }

    void set(float volume) {
        outgoing.offer(volume);
    }

    void start() {
        thread = new Thread(this::run, "volume-link");
        thread.start();
    }

    void stop() {
        running = false;
        LocalSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (thread != null) thread.interrupt();
    }

    private void run() {
        byte[] record = new byte[8];
        while (running) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                outgoing.clear();
                Thread writer = new Thread(() -> write(s), "volume-link-out");
                writer.start();
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(record);
                    ByteBuffer b = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN);
                    if (b.getInt() == MAGIC) listener.onVolume(b.getFloat());
                }
            } catch (IOException e) {
                // Guest audio HAL not up yet, or exited: retry.
            } finally {
                socket = null;
                try { s.close(); } catch (IOException ignored) { }
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void write(LocalSocket s) {
        try {
            OutputStream out = s.getOutputStream();
            while (running && socket == s) {
                Float v = outgoing.poll(200, TimeUnit.MILLISECONDS);
                if (v == null) continue;
                ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                b.putInt(MAGIC).putFloat(v);
                out.write(b.array());
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) { }
    }
}
