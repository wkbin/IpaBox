// SPDX-License-Identifier: GPL-3.0-or-later

import dev.ipabox.app.ApplePng;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import javax.imageio.ImageIO;

public final class TestApplePng {
    private static final byte[] PNG_SIG = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    public static void main(String[] args) throws Exception {
        testStandardPassthrough();
        testCgbiRgbaAllFilters();
        testCgbiRgbSwap();
        System.out.println("PASS: TestApplePng (standard + CgBI RGBA all 5 filters + CgBI RGB)");
    }

    private static void testStandardPassthrough() throws Exception {
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, 0xFF112233);
        img.setRGB(3, 3, 0x80AA5500);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        byte[] std = baos.toByteArray();
        byte[] out = ApplePng.normalize(std);
        if (out != std && !Arrays.equals(out, std)) {
            throw new AssertionError("Standard PNG was unexpectedly altered");
        }
    }

    private static void testCgbiRgbaAllFilters() throws Exception {
        final int w = 5, h = 5, bpp = 4;
        // Expected straight RGBA pixels: cover alpha=0, alpha=255, and partial alpha.
        int[][] expected = {
                {240,  40,  20, 255},
                {  0,   0,   0,   0},
                { 40, 200,  80, 128},
                { 10,  60, 220, 200},
                {180, 180,  30, 255}
        };

        byte[] ihdr = new byte[13];
        putIntBE(ihdr, 0, w);
        putIntBE(ihdr, 4, h);
        ihdr[8] = 8;  // bitDepth
        ihdr[9] = 6;  // RGBA
        ihdr[10] = 0;
        ihdr[11] = 0;
        ihdr[12] = 0;

        int rowBytes = w * bpp;
        byte[] prev = new byte[rowBytes];
        byte[] raw = new byte[h * (1 + rowBytes)];
        for (int y = 0; y < h; y++) {
            byte[] cur = new byte[rowBytes];
            for (int x = 0; x < w; x++) {
                int[] rgba = expected[(x + y) % expected.length];
                int r = rgba[0], g = rgba[1], b = rgba[2], a = rgba[3];
                int pr = (r * a + 127) / 255;
                int pg = (g * a + 127) / 255;
                int pb = (b * a + 127) / 255;
                cur[x * 4] = (byte) pb;
                cur[x * 4 + 1] = (byte) pg;
                cur[x * 4 + 2] = (byte) pr;
                cur[x * 4 + 3] = (byte) a;
            }
            int fType = y % 5; // exercise 0, 1, 2, 3, 4
            int rowOff = y * (1 + rowBytes);
            raw[rowOff] = (byte) fType;
            filterRow(fType, cur, prev, raw, rowOff + 1, bpp, rowBytes);
            prev = cur;
        }

        byte[] cgbi = buildCgbiPng(ihdr, raw);
        byte[] norm = ApplePng.normalize(cgbi);
        if (Arrays.equals(cgbi, norm)) {
            throw new AssertionError("CgBI RGBA PNG was not converted");
        }

        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(norm));
        if (decoded == null || decoded.getWidth() != w || decoded.getHeight() != h) {
            throw new AssertionError("Decoded normalized PNG invalid");
        }

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int[] exp = expected[(x + y) % expected.length];
                int argb = decoded.getRGB(x, y);
                int gotA = (argb >>> 24) & 0xFF;
                int gotR = (argb >>> 16) & 0xFF;
                int gotG = (argb >>> 8) & 0xFF;
                int gotB = argb & 0xFF;
                if (gotA != exp[3]) {
                    throw new AssertionError("Alpha mismatch at (" + x + "," + y + "): " + gotA + " vs " + exp[3]);
                }
                if (exp[3] > 0) {
                    // Premultiplied 8-bit round-trip can have small rounding drift at low alpha.
                    int tol = exp[3] < 255 ? 2 : 0;
                    if (Math.abs(gotR - exp[0]) > tol
                            || Math.abs(gotG - exp[1]) > tol
                            || Math.abs(gotB - exp[2]) > tol) {
                        throw new AssertionError("RGB mismatch at (" + x + "," + y + "): got=("
                                + gotR + "," + gotG + "," + gotB + ") exp=("
                                + exp[0] + "," + exp[1] + "," + exp[2] + ")");
                    }
                }
            }
        }
    }

    private static void testCgbiRgbSwap() throws Exception {
        final int w = 2, h = 2, bpp = 3;
        byte[] ihdr = new byte[13];
        putIntBE(ihdr, 0, w);
        putIntBE(ihdr, 4, h);
        ihdr[8] = 8;
        ihdr[9] = 2; // RGB
        int rowBytes = w * bpp;
        byte[] raw = new byte[h * (1 + rowBytes)];
        // Pixel RGB=(250, 120, 10) stored in BGR=(10, 120, 250)
        for (int y = 0; y < h; y++) {
            int off = y * (1 + rowBytes);
            raw[off] = 0;
            for (int x = 0; x < w; x++) {
                raw[off + 1 + x * 3] = 10;
                raw[off + 1 + x * 3 + 1] = 120;
                raw[off + 1 + x * 3 + 2] = (byte) 250;
            }
        }
        byte[] norm = ApplePng.normalize(buildCgbiPng(ihdr, raw));
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(norm));
        int rgb = decoded.getRGB(1, 1);
        int r = (rgb >>> 16) & 0xFF, g = (rgb >>> 8) & 0xFF, b = rgb & 0xFF;
        if (r != 250 || g != 120 || b != 10) {
            throw new AssertionError("RGB swap mismatch: got (" + r + "," + g + "," + b + ")");
        }
    }

    private static byte[] buildCgbiPng(byte[] ihdr, byte[] raw) throws Exception {
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, true); // nowrap raw deflate
        byte[] compressed;
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream c = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n > 0) c.write(buf, 0, n);
            }
            compressed = c.toByteArray();
        } finally {
            def.end();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(PNG_SIG);
        writeChunk(out, "CgBI", new byte[] {0x50, 0x00, 0x20, 0x06});
        writeChunk(out, "IHDR", ihdr);
        writeChunk(out, "IDAT", compressed);
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void filterRow(int fType, byte[] cur, byte[] prev, byte[] out, int outOff, int bpp, int rowBytes) {
        for (int i = 0; i < rowBytes; i++) {
            int x = cur[i] & 0xFF;
            int a = i >= bpp ? (cur[i - bpp] & 0xFF) : 0;
            int b = prev[i] & 0xFF;
            int c = i >= bpp ? (prev[i - bpp] & 0xFF) : 0;
            int pred;
            switch (fType) {
                case 0: pred = 0; break;
                case 1: pred = a; break;
                case 2: pred = b; break;
                case 3: pred = (a + b) >>> 1; break;
                case 4: {
                    int p = a + b - c;
                    int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
                    pred = (pa <= pb && pa <= pc) ? a : (pb <= pc ? b : c);
                    break;
                }
                default: throw new IllegalArgumentException();
            }
            out[outOff + i] = (byte) ((x - pred) & 0xFF);
        }
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws Exception {
        byte[] tb = type.getBytes(StandardCharsets.US_ASCII);
        byte[] lb = new byte[4];
        putIntBE(lb, 0, data.length);
        out.write(lb);
        out.write(tb);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(tb);
        crc.update(data);
        byte[] cb = new byte[4];
        putIntBE(cb, 0, (int) crc.getValue());
        out.write(cb);
    }
}
