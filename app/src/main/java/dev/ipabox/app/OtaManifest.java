// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java parser for `itms-services://` URLs, LAN host detection, and OTA `manifest.plist`
 * payloads with zero Android framework dependencies.
 */
public final class OtaManifest {
    public static final class ManifestInfo {
        public final String ipaUrl;
        public final String title;
        public final String bundleId;
        public final String version;

        public ManifestInfo(String ipaUrl, String title, String bundleId, String version) {
            this.ipaUrl = ipaUrl;
            this.title = title;
            this.bundleId = bundleId;
            this.version = version;
        }
    }

    private OtaManifest() { }

    public static String extractDownloadUrl(String rawInput) {
        if (rawInput == null) return null;
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("itms-services://")) {
            int qIdx = trimmed.indexOf('?');
            if (qIdx < 0) return null;
            String qs = trimmed.substring(qIdx + 1);
            for (String pair : qs.split("&")) {
                if (pair.startsWith("url=")) {
                    try {
                        String val = URLDecoder.decode(pair.substring(4), "UTF-8").trim();
                        String vl = val.toLowerCase(Locale.ROOT);
                        if (vl.startsWith("https://") || vl.startsWith("http://")) {
                            return val;
                        }
                    } catch (IllegalArgumentException | IOException ignored) { }
                }
            }
            return null;
        }
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return trimmed;
        }
        return null;
    }

    public static boolean isPrivateLanUrl(String urlStr) {
        if (urlStr == null || urlStr.isEmpty()) return false;
        try {
            URI uri = URI.create(urlStr.trim());
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            if ("localhost".equals(h) || "::1".equals(h) || h.endsWith(".local") || h.endsWith(".lan")) {
                return true;
            }
            String[] parts = h.split("\\.");
            if (parts.length == 4) {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 127 || a == 10) return true;
                if (a == 192 && b == 168) return true;
                if (a == 172 && b >= 16 && b <= 31) return true;
                if (a == 169 && b == 254) return true;
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    @SuppressWarnings("unchecked")
    public static ManifestInfo parseManifest(byte[] plistBytes, String baseManifestUrl) throws IOException {
        Object parsed = BinaryPlist.parse(plistBytes);
        if (!(parsed instanceof Map)) throw new IOException("Invalid OTA manifest root");
        Map<String, Object> root = (Map<String, Object>) parsed;
        Object itemsObj = root.get("items");
        if (!(itemsObj instanceof List) || ((List<?>) itemsObj).isEmpty()) {
            throw new IOException("Manifest contains no items");
        }
        Object firstObj = ((List<?>) itemsObj).get(0);
        if (!(firstObj instanceof Map)) throw new IOException("Invalid manifest item");
        Map<String, Object> item = (Map<String, Object>) firstObj;

        String ipaUrl = null;
        Object assetsObj = item.get("assets");
        if (assetsObj instanceof List) {
            for (Object aObj : (List<?>) assetsObj) {
                if (!(aObj instanceof Map)) continue;
                Map<String, Object> asset = (Map<String, Object>) aObj;
                if ("software-package".equals(asset.get("kind")) && asset.get("url") instanceof String) {
                    ipaUrl = ((String) asset.get("url")).trim();
                    break;
                }
            }
        }
        if (ipaUrl == null || ipaUrl.isEmpty()) {
            throw new IOException("Manifest has no software-package URL");
        }
        if (baseManifestUrl != null && !ipaUrl.toLowerCase(Locale.ROOT).startsWith("http://")
                && !ipaUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            ipaUrl = URI.create(baseManifestUrl).resolve(ipaUrl).toString();
        }

        String title = null, bundleId = null, version = null;
        Object metaObj = item.get("metadata");
        if (metaObj instanceof Map) {
            Map<String, Object> meta = (Map<String, Object>) metaObj;
            title = strOrNull(meta.get("title"));
            if (title == null) title = strOrNull(meta.get("subtitle"));
            bundleId = strOrNull(meta.get("bundle-identifier"));
            version = strOrNull(meta.get("bundle-version"));
        }
        return new ManifestInfo(ipaUrl, title, bundleId, version);
    }

    private static String strOrNull(Object o) {
        return o instanceof String && !((String) o).isEmpty() ? (String) o : null;
    }
}
