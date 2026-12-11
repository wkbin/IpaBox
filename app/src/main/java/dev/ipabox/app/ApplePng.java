// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Pure-Java converter for Apple Xcode CgBI-crushed PNG icons (raw deflate, BGR/BGRA byte order,
 * premultiplied alpha) into standard RGBA PNG bytes readable by Android's BitmapFactory.
 */
public final class ApplePng {
    private static final byte[] PNG_SIG = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final int MAX_DIM = 4096;
    private static final long MAX_RAW_BYTES = 64L << 20;

    private ApplePng() { }

    static final class DecodedPixels {
        final int width;
        final int height;
        final int[] argb;

        DecodedPixels(int width, int height, int[] argb) {
            this.width = width;
            this.height = height;
            this.argb = argb;
        }
    }

    private static final class ParsedCgbi {
        final byte[] ihdr;
        final int width;
        final int height;
        final int colorType;
        final int bpp;
        final byte[] raw;

        ParsedCgbi(byte[] ihdr, int width, int height, int colorType, int bpp, byte[] raw) {
            this.ihdr = ihdr;
            this.width = width;
            this.height = height;
            this.colorType = colorType;
            this.bpp = bpp;
            this.raw = raw;
        }
    }

    static byte[] readBytes(File f) throws IOException {
        long len = f.length();
        if (len <= 0 || len > (16L << 20)) throw new IOException("Unsupported PNG size: " + f);
        byte[] data = new byte[(int) len];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != data.length) throw new IOException("Short read: " + f);
        }
        return data;
    }

    public static byte[] normalize(File f) throws IOException {
        return normalize(readBytes(f));
    }

    static DecodedPixels decodeCgbi(byte[] src) {
        ParsedCgbi parsed = parseAndInflateCgbi(src);
        if (parsed == null) return null;

        int width = parsed.width;
        int height = parsed.height;
        int colorType = parsed.colorType;
        int bpp = parsed.bpp;
        int rowBytes = width * bpp;
        byte[] prevRaw = new byte[rowBytes];
        byte[] curRaw = new byte[rowBytes];
        int[] argb = new int[width * height];

        for (int y = 0; y < height; y++) {
            int inRow = y * (1 + rowBytes);
            int fType = parsed.raw[inRow] & 0xFF;
            if (!unfilterRow(fType, parsed.raw, inRow + 1, prevRaw, curRaw, bpp, rowBytes)) {
                return null;
            }

            int rowOut = y * width;
            if (colorType == 6) {
                for (int i = 0, x = 0; i < rowBytes; i += 4, x++) {
                    int b = curRaw[i] & 0xFF;
                    int g = curRaw[i + 1] & 0xFF;
                    int r = curRaw[i + 2] & 0xFF;
                    int a = curRaw[i + 3] & 0xFF;
                    if (a == 0) {
                        r = 0;
                        g = 0;
                        b = 0;
                    } else if (a < 255) {
                        int half = a >>> 1;
                        r = clamp255((r * 255 + half) / a);
                        g = clamp255((g * 255 + half) / a);
                        b = clamp255((b * 255 + half) / a);
                    }
                    argb[rowOut + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            } else {
                for (int i = 0, x = 0; i < rowBytes; i += 3, x++) {
                    int b = curRaw[i] & 0xFF;
                    int g = curRaw[i + 1] & 0xFF;
                    int r = curRaw[i + 2] & 0xFF;
                    argb[rowOut + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }

            byte[] tmp = prevRaw;
            prevRaw = curRaw;
            curRaw = tmp;
        }
        return new DecodedPixels(width, height, argb);
    }

    public static byte[] normalize(byte[] src) {
        ParsedCgbi parsed = parseAndInflateCgbi(src);
        if (parsed == null) return src;

        int width = parsed.width;
        int height = parsed.height;
        int colorType = parsed.colorType;
        int bpp = parsed.bpp;
        int rowBytes = width * bpp;
        byte[] prevRaw = new byte[rowBytes];
        byte[] curRaw = new byte[rowBytes];
        byte[] outRaw = new byte[parsed.raw.length];

        for (int y = 0; y < height; y++) {
            int inRow = y * (1 + rowBytes);
            int fType = parsed.raw[inRow] & 0xFF;
            if (!unfilterRow(fType, parsed.raw, inRow + 1, prevRaw, curRaw, bpp, rowBytes)) {
                return src;
            }

            int outRow = y * (1 + rowBytes);
            outRaw[outRow] = 0;
            if (colorType == 6) {
                for (int i = 0; i < rowBytes; i += 4) {
                    int b = curRaw[i] & 0xFF;
                    int g = curRaw[i + 1] & 0xFF;
                    int r = curRaw[i + 2] & 0xFF;
                    int a = curRaw[i + 3] & 0xFF;
                    if (a == 0) {
                        r = 0;
                        g = 0;
                        b = 0;
                    } else if (a < 255) {
                        int half = a >>> 1;
                        r = clamp255((r * 255 + half) / a);
                        g = clamp255((g * 255 + half) / a);
                        b = clamp255((b * 255 + half) / a);
                    }
                    outRaw[outRow + 1 + i] = (byte) r;
                    outRaw[outRow + 1 + i + 1] = (byte) g;
                    outRaw[outRow + 1 + i + 2] = (byte) b;
                    outRaw[outRow + 1 + i + 3] = (byte) a;
                }
            } else {
                for (int i = 0; i < rowBytes; i += 3) {
                    outRaw[outRow + 1 + i] = curRaw[i + 2];
                    outRaw[outRow + 1 + i + 1] = curRaw[i + 1];
                    outRaw[outRow + 1 + i + 2] = curRaw[i];
                }
            }

            byte[] tmp = prevRaw;
            prevRaw = curRaw;
            curRaw = tmp;
        }

        byte[] compressed = deflateZlib(outRaw);
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 + compressed.length);
        try {
            out.write(PNG_SIG);
            writeChunk(out, "IHDR", parsed.ihdr);
            writeChunk(out, "IDAT", compressed);
            writeChunk(out, "IEND", new byte[0]);
        } catch (IOException ignored) {
            return src;
        }
        return out.toByteArray();
    }

    private static ParsedCgbi parseAndInflateCgbi(byte[] src) {
        if (src == null || src.length < 24 || !hasPngSig(src)) return null;

        boolean seenCgbi = false;
        byte[] ihdr = null;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();

        int pos = 8;
        while (pos + 12 <= src.length) {
            int len = readIntBE(src, pos);
            if (len < 0 || pos + 12L + len > src.length) return null;
            String type = new String(src, pos + 4, 4, StandardCharsets.US_ASCII);
            int dataStart = pos + 8;

            if ("CgBI".equals(type)) {
                seenCgbi = true;
            } else if ("IHDR".equals(type)) {
                if (len != 13) return null;
                ihdr = new byte[13];
                System.arraycopy(src, dataStart, ihdr, 0, 13);
            } else if ("IDAT".equals(type)) {
                idat.write(src, dataStart, len);
            } else if ("IEND".equals(type)) {
                break;
            }
            pos += 12 + len;
        }

        if (!seenCgbi || ihdr == null || idat.size() == 0) return null;

        int width = readIntBE(ihdr, 0);
        int height = readIntBE(ihdr, 4);
        int bitDepth = ihdr[8] & 0xFF;
        int colorType = ihdr[9] & 0xFF;
        int compression = ihdr[10] & 0xFF;
        int filter = ihdr[11] & 0xFF;
        int interlace = ihdr[12] & 0xFF;

        if (width <= 0 || height <= 0 || width > MAX_DIM || height > MAX_DIM
                || bitDepth != 8 || (colorType != 2 && colorType != 6)
                || compression != 0 || filter != 0 || interlace != 0) {
            return null;
        }

        int bpp = colorType == 6 ? 4 : 3;
        long rowStride = 1L + (long) width * bpp;
        long expectedLong = (long) height * rowStride;
        if (expectedLong > MAX_RAW_BYTES) return null;
        int expected = (int) expectedLong;

        byte[] raw = inflateRaw(idat.toByteArray(), expected);
        if (raw == null) return null;
        return new ParsedCgbi(ihdr, width, height, colorType, bpp, raw);
    }

    private static boolean hasPngSig(byte[] b) {
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (b[i] != PNG_SIG[i]) return false;
        }
        return true;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        byte[] tb = type.getBytes(StandardCharsets.US_ASCII);
        writeIntBE(out, data.length);
        out.write(tb);
        if (data.length > 0) out.write(data);
        CRC32 crc = new CRC32();
        crc.update(tb);
        if (data.length > 0) crc.update(data);
        writeIntBE(out, (int) crc.getValue());
    }

    private static byte[] inflateRaw(byte[] input, int expected) {
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(input);
            byte[] out = new byte[expected];
            int total = 0;
            while (total < expected && !inf.finished()) {
                int n = inf.inflate(out, total, expected - total);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    total += n;
                }
            }
            return total == expected ? out : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static byte[] deflateZlib(byte[] raw) {
        Deflater def = new Deflater();
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 2));
            byte[] buf = new byte[8192];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            def.end();
        }
    }

    private static boolean unfilterRow(int fType, byte[] src, int srcOff,
                                       byte[] prev, byte[] cur, int bpp, int rowBytes) {
        switch (fType) {
            case 0:
                System.arraycopy(src, srcOff, cur, 0, rowBytes);
                return true;
            case 1:
                for (int i = 0; i < rowBytes; i++) {
                    int x = src[srcOff + i] & 0xFF;
                    int a = i >= bpp ? (cur[i - bpp] & 0xFF) : 0;
                    cur[i] = (byte) ((x + a) & 0xFF);
                }
                return true;
            case 2:
                for (int i = 0; i < rowBytes; i++) {
                    int x = src[srcOff + i] & 0xFF;
                    int b = prev[i] & 0xFF;
                    cur[i] = (byte) ((x + b) & 0xFF);
                }
                return true;
            case 3:
                for (int i = 0; i < rowBytes; i++) {
                    int x = src[srcOff + i] & 0xFF;
                    int a = i >= bpp ? (cur[i - bpp] & 0xFF) : 0;
                    int b = prev[i] & 0xFF;
                    cur[i] = (byte) ((x + ((a + b) >>> 1)) & 0xFF);
                }
                return true;
            case 4:
                for (int i = 0; i < rowBytes; i++) {
                    int x = src[srcOff + i] & 0xFF;
                    int a = i >= bpp ? (cur[i - bpp] & 0xFF) : 0;
                    int b = prev[i] & 0xFF;
                    int c = i >= bpp ? (prev[i - bpp] & 0xFF) : 0;
                    cur[i] = (byte) ((x + paeth(a, b, c)) & 0xFF);
                }
                return true;
            default:
                return false;
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        if (pb <= pc) return b;
        return c;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (Math.min(v, 255));
    }
}
