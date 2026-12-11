// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Reader/writer for Apple binary ("bplist00") and XML Info.plist files without external deps.
 */
public final class BinaryPlist {
    private static final long APPLE_EPOCH_OFFSET_SECS = 978307200L;
    private static final Object NULL_KEY = new Object();

    public static final class PlistDate {
        public final double appleEpochSeconds;

        public PlistDate(double appleEpochSeconds) {
            this.appleEpochSeconds = appleEpochSeconds;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PlistDate)) return false;
            return Double.doubleToLongBits(appleEpochSeconds)
                    == Double.doubleToLongBits(((PlistDate) o).appleEpochSeconds);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(Double.doubleToLongBits(appleEpochSeconds));
        }
    }

    private BinaryPlist() { }

    public static boolean isBinaryPlist(byte[] data) {
        return data != null && data.length >= 8
                && data[0] == 'b' && data[1] == 'p' && data[2] == 'l' && data[3] == 'i'
                && data[4] == 's' && data[5] == 't' && data[6] == '0' && data[7] == '0';
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(File f) throws IOException {
        byte[] data = readFile(f, 8 << 20);
        Object root = parse(data);
        if (root instanceof Map) return (Map<String, Object>) root;
        return new LinkedHashMap<>();
    }

    public static Object parse(byte[] data) throws IOException {
        if (data == null || data.length < 8) throw new IOException("Empty plist");
        if (isBinaryPlist(data)) {
            return parseBinary(data);
        }
        return parseXml(data);
    }

    /**
     * Converts an XML Info.plist file in place to Apple binary ("bplist00") format.
     * Returns true if converted, or false if the file was already binary plist.
     */
    public static boolean convertXmlToBinaryInPlace(File plistFile) throws IOException {
        byte[] data = readFile(plistFile, 8 << 20);
        if (isBinaryPlist(data)) return false;
        Object root = parseXml(data);
        if (!(root instanceof Map)) {
            throw new IOException("Root plist object is not a dictionary: " + plistFile);
        }
        byte[] binary = writeBinary(root);
        File tmp = new File(plistFile.getParentFile(), plistFile.getName() + ".bplist.tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(binary);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(plistFile)) {
            if (!plistFile.delete() || !tmp.renameTo(plistFile)) {
                tmp.delete();
                throw new IOException("Cannot replace " + plistFile);
            }
        }
        return true;
    }

    /**
     * Serializes a parsed plist value graph into Apple "bplist00" binary format.
     */
    public static byte[] writeBinary(Object root) throws IOException {
        List<Object> objects = new ArrayList<>();
        Map<Object, Integer> scalarIds = new HashMap<>();
        IdentityHashMap<Object, Integer> containerIds = new IdentityHashMap<>();
        collectObjects(root, objects, scalarIds, containerIds, 0);

        int numObjects = objects.size();
        int objectRefSize = numObjects <= 256 ? 1 : (numObjects <= 65536 ? 2 : 4);

        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(128, numObjects * 16));
        out.write(new byte[] {'b', 'p', 'l', 'i', 's', 't', '0', '0'});

        long[] offsets = new long[numObjects];
        for (int i = 0; i < numObjects; i++) {
            offsets[i] = out.size();
            writeBinaryObject(out, objects.get(i), objectRefSize, scalarIds, containerIds);
        }

        long offsetTableOffset = out.size();
        long maxOffset = offsetTableOffset;
        int offsetIntSize = maxOffset <= 0xFFL ? 1
                : (maxOffset <= 0xFFFFL ? 2 : (maxOffset <= 0xFFFFFFFFL ? 4 : 8));
        for (long off : offsets) {
            writeUIntBE(out, off, offsetIntSize);
        }

        // 32-byte bplist00 trailer: 6 unused zero bytes + offsetIntSize + objectRefSize + counts.
        out.write(new byte[6]);
        out.write(offsetIntSize);
        out.write(objectRefSize);
        writeUIntBE(out, numObjects, 8);
        writeUIntBE(out, 0L, 8);
        writeUIntBE(out, offsetTableOffset, 8);
        return out.toByteArray();
    }

    private static int collectObjects(Object node, List<Object> objects, Map<Object, Integer> scalarIds,
                                      IdentityHashMap<Object, Integer> containerIds, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("Plist nesting too deep");
        Object normalized = normalizePlistNode(node);
        if (isDedupScalar(normalized)) {
            Object key = normalized == null ? NULL_KEY : normalized;
            Integer existing = scalarIds.get(key);
            if (existing != null) return existing;
            int id = objects.size();
            objects.add(normalized);
            scalarIds.put(key, id);
            return id;
        }
        Integer existing = containerIds.get(normalized);
        if (existing != null) return existing;
        int id = objects.size();
        objects.add(normalized);
        containerIds.put(normalized, id);

        if (normalized instanceof List<?>) {
            for (Object item : (List<?>) normalized) {
                collectObjects(item, objects, scalarIds, containerIds, depth + 1);
            }
        } else if (normalized instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) normalized;
            for (Object key : map.keySet()) {
                collectObjects(String.valueOf(key), objects, scalarIds, containerIds, depth + 1);
            }
            for (Object val : map.values()) {
                collectObjects(val, objects, scalarIds, containerIds, depth + 1);
            }
        }
        return id;
    }

    private static Object normalizePlistNode(Object node) {
        if (node instanceof Integer) return ((Integer) node).longValue();
        if (node instanceof Float) return ((Float) node).doubleValue();
        if (node instanceof Map<?, ?> || node instanceof List<?> || node instanceof String
                || node instanceof Boolean || node instanceof Long || node instanceof Double
                || node instanceof byte[] || node instanceof PlistDate || node == null) {
            return node;
        }
        return String.valueOf(node);
    }

    private static boolean isDedupScalar(Object node) {
        return node == null || node instanceof Boolean || node instanceof String
                || node instanceof Long || node instanceof Double || node instanceof PlistDate;
    }

    private static int lookupId(Object node, Map<Object, Integer> scalarIds,
                                IdentityHashMap<Object, Integer> containerIds) throws IOException {
        Object normalized = normalizePlistNode(node);
        Integer id = isDedupScalar(normalized)
                ? scalarIds.get(normalized == null ? NULL_KEY : normalized)
                : containerIds.get(normalized);
        if (id == null) throw new IOException("Missing object id for plist node");
        return id;
    }

    private static void writeBinaryObject(ByteArrayOutputStream out, Object obj, int refSize,
                                          Map<Object, Integer> scalarIds,
                                          IdentityHashMap<Object, Integer> containerIds) throws IOException {
        if (obj == null) {
            out.write(0x00);
        } else if (obj instanceof Boolean) {
            out.write(((Boolean) obj) ? 0x09 : 0x08);
        } else if (obj instanceof Long) {
            writeIntObject(out, (Long) obj);
        } else if (obj instanceof Double) {
            out.write(0x23);
            writeUIntBE(out, Double.doubleToRawLongBits((Double) obj), 8);
        } else if (obj instanceof PlistDate) {
            out.write(0x33);
            writeUIntBE(out, Double.doubleToRawLongBits(((PlistDate) obj).appleEpochSeconds), 8);
        } else if (obj instanceof byte[]) {
            byte[] bytes = (byte[]) obj;
            writeCount(out, 0x4, bytes.length);
            out.write(bytes);
        } else if (obj instanceof String) {
            String s = (String) obj;
            if (isAsciiString(s)) {
                writeCount(out, 0x5, s.length());
                out.write(s.getBytes(StandardCharsets.ISO_8859_1));
            } else {
                writeCount(out, 0x6, s.length());
                out.write(s.getBytes(StandardCharsets.UTF_16BE));
            }
        } else if (obj instanceof List<?>) {
            List<?> list = (List<?>) obj;
            writeCount(out, 0xA, list.size());
            for (Object item : list) {
                writeUIntBE(out, lookupId(item, scalarIds, containerIds), refSize);
            }
        } else if (obj instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) obj;
            writeCount(out, 0xD, map.size());
            for (Object k : map.keySet()) {
                writeUIntBE(out, lookupId(String.valueOf(k), scalarIds, containerIds), refSize);
            }
            for (Object v : map.values()) {
                writeUIntBE(out, lookupId(v, scalarIds, containerIds), refSize);
            }
        } else {
            throw new IOException("Unsupported plist object type: " + obj.getClass());
        }
    }

    private static boolean isAsciiString(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) return false;
        }
        return true;
    }

    private static void writeIntObject(ByteArrayOutputStream out, long v) {
        if (v < 0) {
            out.write(0x13);
            writeUIntBE(out, v, 8);
        } else if (v <= 0xFFL) {
            out.write(0x10);
            writeUIntBE(out, v, 1);
        } else if (v <= 0xFFFFL) {
            out.write(0x11);
            writeUIntBE(out, v, 2);
        } else if (v <= 0xFFFFFFFFL) {
            out.write(0x12);
            writeUIntBE(out, v, 4);
        } else {
            out.write(0x13);
            writeUIntBE(out, v, 8);
        }
    }

    private static void writeCount(ByteArrayOutputStream out, int kindNibble, int count) {
        if (count < 15) {
            out.write((kindNibble << 4) | count);
        } else {
            out.write((kindNibble << 4) | 0x0F);
            writeIntObject(out, count);
        }
    }

    private static void writeUIntBE(ByteArrayOutputStream out, long val, int byteLen) {
        for (int shift = (byteLen - 1) * 8; shift >= 0; shift -= 8) {
            out.write((int) ((val >>> shift) & 0xFFL));
        }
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
                if (info == 3 && pos + 8 <= data.length) {
                    return new PlistDate(Double.longBitsToDouble(readUInt(data, pos, 8)));
                }
                return null;
            case 0x4: {
                int[] lenPos = readCount(data, pos, info);
                int len = lenPos[0], start = lenPos[1];
                if (start + len > data.length) throw new IOException("Truncated data");
                byte[] bytes = new byte[len];
                System.arraycopy(data, start, bytes, 0, len);
                return bytes;
            }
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
            case "data": {
                String raw = el.getTextContent().trim();
                if (raw.isEmpty()) return new byte[0];
                try {
                    return Base64.getMimeDecoder().decode(raw);
                } catch (IllegalArgumentException e) {
                    return new byte[0];
                }
            }
            case "date": {
                String raw = el.getTextContent().trim();
                try {
                    Instant inst = OffsetDateTime.parse(raw).toInstant();
                    double secs = (inst.getEpochSecond() - APPLE_EPOCH_OFFSET_SECS)
                            + inst.getNano() / 1_000_000_000.0;
                    return new PlistDate(secs);
                } catch (Exception e) {
                    return new PlistDate(0.0);
                }
            }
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
