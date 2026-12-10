// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Minimal reader for Apple binary ("bplist00") and XML Info.plist files without external deps.
 */
public final class BinaryPlist {
    private BinaryPlist() { }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(File f) throws IOException {
        byte[] data = readFile(f, 8 << 20);
        Object root = parse(data);
        if (root instanceof Map) return (Map<String, Object>) root;
        return new LinkedHashMap<>();
    }

    public static Object parse(byte[] data) throws IOException {
        if (data == null || data.length < 8) throw new IOException("Empty plist");
        if (data[0] == 'b' && data[1] == 'p' && data[2] == 'l' && data[3] == 'i'
                && data[4] == 's' && data[5] == 't' && data[6] == '0' && data[7] == '0') {
            return parseBinary(data);
        }
        return parseXml(data);
    }

    public static String getString(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        return v instanceof String ? (String) v : null;
    }

    public static String getFirstIconName(Map<String, Object> map) {
        List<String> names = getIconNames(map);
        return names.isEmpty() ? null : names.get(0);
    }

    @SuppressWarnings("unchecked")
    public static List<String> getIconNames(Map<String, Object> map) {
        Set<String> out = new LinkedHashSet<>();
        if (map == null) return new ArrayList<>();
        for (String bundleKey : new String[] {"CFBundleIcons", "CFBundleIcons~ipad"}) {
            Object icons = map.get(bundleKey);
            if (icons instanceof Map) {
                Object primary = ((Map<String, Object>) icons).get("CFBundlePrimaryIcon");
                if (primary instanceof Map) {
                    Map<String, Object> pm = (Map<String, Object>) primary;
                    Object files = pm.get("CFBundleIconFiles");
                    if (files instanceof List) {
                        List<?> list = (List<?>) files;
                        for (int i = list.size() - 1; i >= 0; i--) {
                            if (list.get(i) instanceof String) addNonEmpty(out, (String) list.get(i));
                        }
                    }
                    addNonEmpty(out, getString(pm, "CFBundleIconName"));
                }
            }
        }
        Object topFiles = map.get("CFBundleIconFiles");
        if (topFiles instanceof List) {
            List<?> list = (List<?>) topFiles;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i) instanceof String) addNonEmpty(out, (String) list.get(i));
            }
        }
        addNonEmpty(out, getString(map, "CFBundleIconFile"));
        return new ArrayList<>(out);
    }

    private static void addNonEmpty(Set<String> out, String value) {
        if (value != null && !value.isEmpty()) out.add(value);
    }

    private static Object parseBinary(byte[] data) throws IOException {
        if (data.length < 40) throw new IOException("Truncated bplist");
        int tr = data.length - 32;
        int offsetIntSize = data[tr + 6] & 0xFF;
        int objectRefSize = data[tr + 7] & 0xFF;
        long numObjects = readUInt(data, tr + 8, 8);
        long topObject = readUInt(data, tr + 16, 8);
        long offsetTableOffset = readUInt(data, tr + 24, 8);
        if (offsetIntSize <= 0 || offsetIntSize > 8 || objectRefSize <= 0 || objectRefSize > 8)
            throw new IOException("Unsupported bplist sizes");
        if (numObjects <= 0 || numObjects > 1_000_000) throw new IOException("Bad bplist object count");
        long tableEnd = offsetTableOffset + numObjects * offsetIntSize;
        if (offsetTableOffset < 8 || tableEnd > tr) throw new IOException("Corrupt bplist offset table");

        int[] offsets = new int[(int) numObjects];
        for (int i = 0; i < offsets.length; i++) {
            long off = readUInt(data, (int) offsetTableOffset + i * offsetIntSize, offsetIntSize);
            if (off < 8 || off >= offsetTableOffset) throw new IOException("Bad bplist object offset");
            offsets[i] = (int) off;
        }
        return readBinaryObject(data, offsets, objectRefSize, (int) topObject, 0);
    }

    private static Object readBinaryObject(byte[] data, int[] offsets, int refSize, int ref, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("bplist nesting too deep");
        if (ref < 0 || ref >= offsets.length) throw new IOException("Invalid bplist object ref: " + ref);
        int pos = offsets[ref];
        int marker = data[pos++] & 0xFF;
        int kind = (marker >> 4) & 0x0F;
        int info = marker & 0x0F;

        switch (kind) {
            case 0x0:
                if (info == 0x8) return Boolean.FALSE;
                if (info == 0x9) return Boolean.TRUE;
                return null;
            case 0x1: {
                int len = 1 << info;
                if (len > 8 || pos + len > data.length) return 0L;
                return readUInt(data, pos, len);
            }
            case 0x2: {
                int len = 1 << info;
                if (len == 4 && pos + 4 <= data.length) {
                    return (double) Float.intBitsToFloat((int) readUInt(data, pos, 4));
                }
                if (len == 8 && pos + 8 <= data.length) {
                    return Double.longBitsToDouble(readUInt(data, pos, 8));
                }
                return 0.0;
            }
            case 0x3:
                return null;  // Date
            case 0x4:
                return null;  // Raw data skipped for lightweight manifest scanning
            case 0x5: {
                int[] lenPos = readCount(data, pos, info);
                int len = lenPos[0], start = lenPos[1];
                if (start + len > data.length) throw new IOException("Truncated ASCII string");
                return new String(data, start, len, StandardCharsets.ISO_8859_1);
            }
            case 0x6: {
                int[] lenPos = readCount(data, pos, info);
                int count = lenPos[0], start = lenPos[1];
                int bytes = count * 2;
                if (start + bytes > data.length) throw new IOException("Truncated UTF-16 string");
                return new String(data, start, bytes, StandardCharsets.UTF_16BE);
            }
            case 0x8:
                return readUInt(data, pos, Math.min(8, info + 1));
            case 0xA:
            case 0xC: {
                int[] lenPos = readCount(data, pos, info);
                int count = lenPos[0], start = lenPos[1];
                List<Object> list = new ArrayList<>(Math.min(count, 256));
                for (int i = 0; i < count; i++) {
                    int r = (int) readUInt(data, start + i * refSize, refSize);
                    list.add(readBinaryObject(data, offsets, refSize, r, depth + 1));
                }
                return list;
            }
            case 0xD: {
                int[] lenPos = readCount(data, pos, info);
                int count = lenPos[0], start = lenPos[1];
                Map<String, Object> dict = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    int kr = (int) readUInt(data, start + i * refSize, refSize);
                    int vr = (int) readUInt(data, start + (count + i) * refSize, refSize);
                    Object k = readBinaryObject(data, offsets, refSize, kr, depth + 1);
                    Object v = readBinaryObject(data, offsets, refSize, vr, depth + 1);
                    if (k != null) dict.put(String.valueOf(k), v);
                }
                return dict;
            }
            default:
                return null;
        }
    }

    private static int[] readCount(byte[] data, int pos, int info) throws IOException {
        if (info != 0x0F) return new int[] {info, pos};
        if (pos >= data.length) throw new IOException("Truncated count");
        int intMarker = data[pos++] & 0xFF;
        if ((intMarker & 0xF0) != 0x10) throw new IOException("Bad count marker");
        int len = 1 << (intMarker & 0x0F);
        if (len > 8 || pos + len > data.length) throw new IOException("Truncated count int");
        long val = readUInt(data, pos, len);
        if (val < 0 || val > Integer.MAX_VALUE) throw new IOException("Count overflow");
        return new int[] {(int) val, pos + len};
    }

    private static long readUInt(byte[] data, int pos, int len) throws IOException {
        if (pos < 0 || pos + len > data.length) throw new IOException("Read past end");
        long v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | (data[pos + i] & 0xFFL);
        return v;
    }

    private static Object parseXml(byte[] data) throws IOException {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(false);
            try {
                f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
                f.setFeature("http://xml.org/sax/features/external-general-entities", false);
                f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            } catch (Exception ignored) { }
            DocumentBuilder b = f.newDocumentBuilder();
            b.setEntityResolver((pub, sys) -> new InputSource(new StringReader("")));
            Document doc = b.parse(new ByteArrayInputStream(data));
            Element root = doc.getDocumentElement();
            if (root == null) return new LinkedHashMap<>();
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node n = children.item(i);
                if (n instanceof Element) return readXmlNode((Element) n);
            }
            return new LinkedHashMap<>();
        } catch (Exception e) {
            throw new IOException("Invalid XML plist", e);
        }
    }

    private static Object readXmlNode(Element el) {
        String tag = el.getTagName();
        switch (tag) {
            case "dict": {
                Map<String, Object> dict = new LinkedHashMap<>();
                NodeList nl = el.getChildNodes();
                String key = null;
                for (int i = 0; i < nl.getLength(); i++) {
                    Node n = nl.item(i);
                    if (!(n instanceof Element)) continue;
                    Element c = (Element) n;
                    if ("key".equals(c.getTagName())) {
                        key = c.getTextContent();
                    } else if (key != null) {
                        dict.put(key, readXmlNode(c));
                        key = null;
                    }
                }
                return dict;
            }
            case "array": {
                List<Object> list = new ArrayList<>();
                NodeList nl = el.getChildNodes();
                for (int i = 0; i < nl.getLength(); i++) {
                    Node n = nl.item(i);
                    if (n instanceof Element) list.add(readXmlNode((Element) n));
                }
                return list;
            }
            case "string":
                return el.getTextContent();
            case "integer":
                try { return Long.parseLong(el.getTextContent().trim()); }
                catch (NumberFormatException e) { return 0L; }
            case "real":
                try { return Double.parseDouble(el.getTextContent().trim()); }
                catch (NumberFormatException e) { return 0.0; }
            case "true":
                return Boolean.TRUE;
            case "false":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    private static byte[] readFile(File f, int maxBytes) throws IOException {
        long len = f.length();
        if (len > maxBytes) throw new IOException("Plist too large: " + f);
        byte[] out = new byte[(int) len];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != out.length) throw new IOException("Short read: " + f);
        }
        return out;
    }
}
