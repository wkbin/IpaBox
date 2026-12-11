// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Container audio link client (reads PCM stream from guest iDroidAudio HAL on port 27043).
 * Pauses/flushes AudioTrack and drops audio focus when silent so AudioFlinger/DSP can sleep.
 */
final class AudioLink {
    private static final int FORMAT = 0x55414449;
    private static final int IDLE_TIMEOUT_MS = 1500;

    private final AudioManager audioManager;
    private volatile boolean running = true;
    private boolean started;
    private int port = PanelLink.PORT + 1;
    private volatile Socket socket;
    private Thread thread;

    AudioLink(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        Socket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private boolean readPacket(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            try {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) throw new EOFException();
                off += n;
            } catch (SocketTimeoutException e) {
                if (off == 0) return false;
                if (!running) throw e;
            }
        }
        return true;
    }

    private void run() {
        long startedAt = android.os.SystemClock.uptimeMillis();
        byte[] header = new byte[16];
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        AudioFocusRequest focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(change -> { })
                .build();
        while (running) {
            AudioTrack track = null;
            boolean hasFocus = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                InputStream rawIn = s.getInputStream();
                DataInputStream in = new DataInputStream(rawIn);
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int tenth = rate / 10 * frame;
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * tenth,
                                AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                byte[] samples = new byte[tenth / 10];
                final int target = rate * 8 / 100;
                byte[] cushion = new byte[target * frame];
                float level = 0;
                int written = 0;
                int playing = rate;
                boolean active = false;
                while (running) {
                    if (!readPacket(rawIn, samples)) {
                        if (active) {
                            track.pause();
                            track.flush();
                            active = false;
                            if (hasFocus && audioManager != null) {
                                audioManager.abandonAudioFocusRequest(focusReq);
                                hasFocus = false;
                            }
                            s.setSoTimeout(0);
                            level = 0;
                        }
                        continue;
                    }
                    if (!active) {
                        s.setSoTimeout(IDLE_TIMEOUT_MS);
                        if (!hasFocus && audioManager != null) {
                            audioManager.requestAudioFocus(focusReq);
                            hasFocus = true;
                        }
                        if (playing != rate) {
                            track.setPlaybackRate(rate);
                            playing = rate;
                        }
                        track.play();
                        active = true;
                        written = track.getPlaybackHeadPosition();
                        level = 0;
                    }
                    int ahead = written - track.getPlaybackHeadPosition();
                    if (ahead <= 0) {
                        written += Math.max(0, track.write(cushion, 0, cushion.length)) / frame;
                        level = target;
                    } else if (ahead * frame + rawIn.available() > 3 * tenth) {
                        int avail = rawIn.available();
                        int skip = Math.min(avail, ahead * frame + avail - tenth);
                        skip -= skip % frame;
                        while (skip > 0) {
                            int n = rawIn.read(samples, 0, Math.min(skip, samples.length));
                            if (n <= 0) break;
                            skip -= n;
                        }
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
                synchronized (this) {
                    socket = null;
                }
                if (track != null) track.release();
                if (hasFocus && audioManager != null) audioManager.abandonAudioFocusRequest(focusReq);
            }
            try {
                Thread.sleep(android.os.SystemClock.uptimeMillis() - startedAt < 10_000L ? 100L : 500L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
