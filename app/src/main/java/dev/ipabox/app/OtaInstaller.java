// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Locale;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Installs IPA packages from `itms-services://?action=download-manifest&url=...` OTA links,
 * `manifest.plist` URLs, or direct `.ipa` URLs, with opt-in per-connection trust for
 * self-signed LAN HTTPS distribution servers (no Android system CA install required).
 */
public final class OtaInstaller {
    static final String ACTION_OTA = "dev.ipabox.app.OTA_INSTALL";
    private static final String TAG = "IpaBoxOta";
    private static final int MAX_MANIFEST_BYTES = 4 << 20;
    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private OtaInstaller() { }

    public static String extractDownloadUrl(String rawInput) {
        return OtaManifest.extractDownloadUrl(rawInput);
    }

    public static boolean isPrivateLanUrl(String urlStr) {
        return OtaManifest.isPrivateLanUrl(urlStr);
    }

    public static OtaManifest.ManifestInfo parseManifest(byte[] plistBytes, String baseManifestUrl) throws IOException {
        return OtaManifest.parseManifest(plistBytes, baseManifestUrl);
    }

    public interface ProgressListener {
        void onProgress(String phase, long done, long total);
    }

    public static final class Result {
        public final boolean ok;
        public final boolean tlsUntrusted;
        public final String error;
        public final String bundleId;
        public final String displayName;

        Result(boolean ok, boolean tlsUntrusted, String error, String bundleId, String displayName) {
            this.ok = ok;
            this.tlsUntrusted = tlsUntrusted;
            this.error = error;
            this.bundleId = bundleId;
            this.displayName = displayName;
        }
    }

    static Result downloadAndInstall(Context c, String rawUrl, boolean allowSelfSignedTls, ProgressListener listener) {
        if (Setup.needed(c)) {
            return new Result(false, false, c.getString(R.string.ipa_no_ios), null, null);
        }
        String targetUrl = extractDownloadUrl(rawUrl);
        if (targetUrl == null) {
            return new Result(false, false, "Unsupported URL (use itms-services://, http:// or https://)", null, null);
        }

        Context app = c.getApplicationContext();
        File tmpFile = new File(app.getCacheDir(), "ota-" + System.currentTimeMillis() + ".ipa");
        try {
            String ipaUrl = targetUrl;
            String displayName = fileNameFromUrl(targetUrl);

            if (!looksLikeIpaUrl(targetUrl)) {
                if (listener != null) listener.onProgress("manifest", 0, 0);
                byte[] body = fetchBytes(targetUrl, allowSelfSignedTls, MAX_MANIFEST_BYTES);
                if (isZipHeader(body)) {
                    try (OutputStream out = new FileOutputStream(tmpFile)) {
                        out.write(body);
                    }
                    ipaUrl = null;
                } else {
                    OtaManifest.ManifestInfo info = parseManifest(body, targetUrl);
                    ipaUrl = info.ipaUrl;
                    if (info.title != null && !info.title.isEmpty()) {
                        displayName = info.title.endsWith(".ipa") ? info.title : info.title + ".ipa";
                    } else {
                        displayName = fileNameFromUrl(ipaUrl);
                    }
                }
            }

            if (ipaUrl != null) {
                downloadToFile(ipaUrl, allowSelfSignedTls, tmpFile, listener);
            }

            if (listener != null) listener.onProgress("installing", tmpFile.length(), tmpFile.length());
            IpaInstaller.InstallResult res = IpaInstaller.installFile(app, tmpFile, displayName);
            if (!res.ok) {
                return new Result(false, false, res.error != null ? res.error : "Install failed", null, null);
            }
            if (!Kernel.isRunning()) {
                Kernel.boot(app);
            }
            return new Result(true, false, null, res.bundleId, res.displayName);
        } catch (SSLException e) {
            Log.w(TAG, "OTA TLS error for " + targetUrl, e);
            return new Result(false, true, String.valueOf(e.getMessage()), null, null);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "OTA install error for " + targetUrl, e);
            return new Result(false, false, String.valueOf(e.getMessage()), null, null);
        } finally {
            tmpFile.delete();
        }
    }

    private static byte[] fetchBytes(String urlStr, boolean allowSelfSignedTls, int maxBytes) throws IOException {
        HttpURLConnection conn = openConnection(urlStr, allowSelfSignedTls);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code + " " + conn.getResponseMessage());
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int total = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > maxBytes) throw new IOException("Manifest exceeds max size");
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void downloadToFile(String urlStr, boolean allowSelfSignedTls, File dst, ProgressListener listener)
            throws IOException {
        HttpURLConnection conn = openConnection(urlStr, allowSelfSignedTls);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code + " " + conn.getResponseMessage());
            long totalLen = conn.getContentLengthLong();
            if (listener != null) listener.onProgress("downloading", 0, Math.max(0L, totalLen));
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                long done = 0L;
                long lastNotify = 0L;
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    done += n;
                    if (listener != null && done - lastNotify >= 64 * 1024) {
                        lastNotify = done;
                        listener.onProgress("downloading", done, Math.max(0L, totalLen));
                    }
                }
                if (listener != null) listener.onProgress("downloading", done, Math.max(0L, totalLen));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConnection(String urlStr, boolean allowSelfSignedTls) throws IOException {
        String current = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "IpaBox-OTA/1.0");
            if (allowSelfSignedTls && conn instanceof HttpsURLConnection) {
                applyPermissiveTls((HttpsURLConnection) conn);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                current = URI.create(current).resolve(loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static void applyPermissiveTls(HttpsURLConnection conn) throws IOException {
        try {
            TrustManager[] trustAll = new TrustManager[] {
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) { }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) { }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            SSLSocketFactory sf = sc.getSocketFactory();
            HostnameVerifier allHosts = (hostname, session) -> true;
            conn.setSSLSocketFactory(sf);
            conn.setHostnameVerifier(allHosts);
        } catch (Exception e) {
            throw new IOException("TLS setup failed", e);
        }
    }

    private static boolean looksLikeIpaUrl(String urlStr) {
        String clean = urlStr;
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#');
        if (h >= 0) clean = clean.substring(0, h);
        return clean.toLowerCase(Locale.ROOT).endsWith(".ipa");
    }

    private static String fileNameFromUrl(String urlStr) {
        try {
            String path = URI.create(urlStr).getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                String name = slash >= 0 ? path.substring(slash + 1) : path;
                if (!name.isEmpty()) return name;
            }
        } catch (RuntimeException ignored) { }
        return "ota-app.ipa";
    }

    private static boolean isZipHeader(byte[] b) {
        return b != null && b.length >= 4 && b[0] == 0x50 && b[1] == 0x4B && b[2] == 0x03 && b[3] == 0x04;
    }
}
