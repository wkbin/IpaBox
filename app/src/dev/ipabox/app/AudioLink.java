// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Container audio link client (reads PCM stream from guest iDroidAudio HAL on port 27043).
 */
final class AudioLink {
    static final int PORT = PanelLink.PORT + 1;
    private static final int FORMAT = 0x55414449;

    private volatile boolean running = true;
    private volatile Socket socket;
    private Thread thread;

    void start() {
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        running = false;
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        thread.interrupt();
    }

    private void run() {
        byte[] header = new byte[16];
        while (running) {
            AudioTrack track = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 1000);
                s.setTcpNoDelay(true);
                socket = s;
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int tenth = rate / 10 * frame;
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * tenth,
                                AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                track.play();
                byte[] samples = new byte[tenth / 10];
                final int target = rate * 8 / 100;
                byte[] cushion = new byte[target * frame];
                float level = 0;
                int written = 0;
                int playing = rate;
                while (running) {
                    in.readFully(samples);
                    int ahead = written - track.getPlaybackHeadPosition();
                    if (ahead <= 0) {
                        written += Math.max(0, track.write(cushion, 0, cushion.length)) / frame;
                        level = target;
                    } else if (ahead * frame + in.available() > 3 * tenth) {
                        int skip = Math.min(in.available(), ahead * frame + in.available() - tenth);
                        skip -= skip % frame;
                        while (skip > 0) skip -= in.skipBytes(Math.min(skip, samples.length));
                    }
                    level += (ahead - level) / 50;
                    float off = Math.max(-1, Math.min(1, (level - target) / target));
                    int now = rate + Math.round(off * 10) * rate / 2000;
                    if (now != playing) {
                        track.setPlaybackRate(now);
                        playing = now;
                    }
                    int w = track.write(samples, 0, samples.length);
                    if (w < 0) throw new IOException("AudioTrack: " + w);
                    written += w / frame;
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                socket = null;
                if (track != null) track.release();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
