// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Checks GitHub Releases (wkbin/IpaBox) for newer IpaBox APK builds, downloads them with
 * progress & cancellation into cache/updates/, and triggers Android package installation.
 */
final class UpdateChecker {
    static final String REPO = "wkbin/IpaBox";
    static final String API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    static final String RELEASES_URL = "https://github.com/" + REPO + "/releases/latest";

    private static final String PREFS = "update_check";
    private static final String KEY_LAST_CHECK = "last_auto_check_ms";
    private static final String KEY_IGNORED_TAG = "ignored_tag";
    private static final long AUTO_CHECK_INTERVAL_MS = 5L * 60L * 1000L;
    private static final String PROVIDER_AUTHORITY = "dev.ipabox.app.updates";
    private static final int MAX_REDIRECTS = 5;

    static final class ReleaseInfo {
        final String tag;
        final String version;
        final String title;
        final String notes;
        final String htmlUrl;
        final String apkName;
        final String apkUrl;
        final long apkSize;
        final boolean isNewer;

        ReleaseInfo(String tag, String version, String title, String notes, String htmlUrl,
                    String apkName, String apkUrl, long apkSize, boolean isNewer) {
            this.tag = tag;
            this.version = version;
            this.title = title;
            this.notes = notes;
            this.htmlUrl = htmlUrl;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.isNewer = isNewer;
        }
    }

    interface ProgressCallback {
        void onProgress(long downloaded, long total);
    }

    private UpdateChecker() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String currentVersion(Context c) {
        try {
            String name = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return name != null && !name.isEmpty() ? name : "0.0.0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0.0.0";
        }
    }

    static boolean shouldAutoCheck(Context c) {
        if (!ContainerSettings.isAutoCheckUpdateEnabled(c)) return false;
        long last = prefs(c).getLong(KEY_LAST_CHECK, 0L);
        return System.currentTimeMillis() - last >= AUTO_CHECK_INTERVAL_MS;
    }

    static void markAutoChecked(Context c) {
        prefs(c).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
    }

    static boolean isIgnored(Context c, String tag) {
        if (tag == null || tag.isEmpty()) return false;
        return tag.equals(prefs(c).getString(KEY_IGNORED_TAG, null));
    }

    static void ignoreTag(Context c, String tag) {
        if (tag != null && !tag.isEmpty()) {
            prefs(c).edit().putString(KEY_IGNORED_TAG, tag).apply();
        }
    }

    static int compareVersions(String a, String b) {
        String va = stripLeadingV(a);
        String vb = stripLeadingV(b);
        int dashA = va.indexOf('-');
        int dashB = vb.indexOf('-');
        String coreA = dashA >= 0 ? va.substring(0, dashA) : va;
        String coreB = dashB >= 0 ? vb.substring(0, dashB) : vb;
        String preA = dashA >= 0 ? va.substring(dashA + 1) : "";
        String preB = dashB >= 0 ? vb.substring(dashB + 1) : "";

        String[] partsA = coreA.isEmpty() ? new String[0] : coreA.split("\\.");
        String[] partsB = coreB.isEmpty() ? new String[0] : coreB.split("\\.");
        int max = Math.max(partsA.length, partsB.length);
        for (int i = 0; i < max; i++) {
            int na = parseIntSegment(i < partsA.length ? partsA[i] : "0");
            int nb = parseIntSegment(i < partsB.length ? partsB[i] : "0");
            if (na != nb) return Integer.compare(na, nb);
        }
        if (preA.isEmpty() && preB.isEmpty()) return 0;
        if (preA.isEmpty()) return 1;
        if (preB.isEmpty()) return -1;
        return preA.compareToIgnoreCase(preB);
    }

    private static String stripLeadingV(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            return trimmed.substring(1).trim();
        }
        return trimmed;
    }

    private static int parseIntSegment(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static ReleaseInfo check(Context c) throws IOException {
        String cur = currentVersion(c);
        HttpURLConnection conn = (HttpURLConnection) new URL(API_LATEST).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "IpaBox/" + cur);
        try {
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return new ReleaseInfo(cur, stripLeadingV(cur), cur, "", RELEASES_URL, null, null, 0L, false);
            }
            if (code == HttpURLConnection.HTTP_FORBIDDEN) {
                throw new IOException("GitHub API rate limit reached (HTTP 403)");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            byte[] raw = readAll(conn.getInputStream());
            JSONObject obj = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            String tag = obj.optString("tag_name", cur);
            String version = stripLeadingV(tag);
            String title = obj.optString("name", tag);
            String notes = obj.optString("body", "");
            String htmlUrl = obj.optString("html_url", RELEASES_URL);

            String bestApkName = null;
            String bestApkUrl = null;
            long bestApkSize = 0L;
            JSONArray assets = obj.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    String name = asset.optString("name", "");
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".apk")) continue;
                    String url = asset.optString("browser_download_url", "");
                    if (!url.startsWith("https://")) continue;
                    long size = asset.optLong("size", 0L);
                    boolean isReleaseApk = lower.contains("release");
                    if (bestApkUrl == null || (isReleaseApk && !bestApkName.toLowerCase(Locale.ROOT).contains("release"))) {
                        bestApkName = name;
                        bestApkUrl = url;
                        bestApkSize = size;
                    }
                }
            }
            boolean newer = compareVersions(tag, cur) > 0;
            return new ReleaseInfo(tag, version, title, notes, htmlUrl, bestApkName, bestApkUrl, bestApkSize, newer);
        } catch (JSONException e) {
            throw new IOException("Invalid release JSON", e);
        } finally {
            conn.disconnect();
        }
    }

    static File updateDir(Context c) {
        return new File(c.getCacheDir(), "updates");
    }

    static File cachedApk(Context c, ReleaseInfo info) {
        String safeName = sanitizeApkName(info);
        if (safeName == null) return null;
        File f = new File(updateDir(c), safeName);
        if (!f.isFile()) return null;
        if (info.apkSize > 0L && f.length() != info.apkSize) return null;
        return f.length() > 0L ? f : null;
    }

    private static String sanitizeApkName(ReleaseInfo info) {
        if (info == null || info.apkName == null) return null;
        String clean = info.apkName.replaceAll("[^A-Za-z0-9._-]", "_");
        return clean.toLowerCase(Locale.ROOT).endsWith(".apk") ? clean : null;
    }

    static File downloadApk(Context c, ReleaseInfo info, ProgressCallback cb, AtomicBoolean cancelled)
            throws IOException {
        if (info == null || info.apkUrl == null || !info.apkUrl.startsWith("https://")) {
            throw new IOException("No valid HTTPS APK asset URL");
        }
        File existing = cachedApk(c, info);
        if (existing != null) {
            if (cb != null) cb.onProgress(existing.length(), existing.length());
            return existing;
        }
        String safeName = sanitizeApkName(info);
        if (safeName == null) {
            safeName = "IpaBox-" + stripLeadingV(info.tag) + ".apk";
        }
        File dir = updateDir(c);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Cannot create update cache directory");
        }
        File[] stale = dir.listFiles();
        if (stale != null) {
            for (File f : stale) {
                f.delete();
            }
        }

        File target = new File(dir, safeName);
        File part = new File(dir, safeName + ".part");
        part.delete();

        String curUrl = info.apkUrl;
        String ua = "IpaBox/" + currentVersion(c);
        HttpURLConnection conn = null;
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (!curUrl.startsWith("https://")) {
                    throw new IOException("Insecure redirect blocked");
                }
                conn = (HttpURLConnection) new URL(curUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setRequestProperty("User-Agent", ua);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.isEmpty()) {
                        throw new IOException("Redirect without Location header");
                    }
                    curUrl = new URL(new URL(curUrl), location).toString();
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("Download failed: HTTP " + code);
                }
                break;
            }
            if (conn == null) {
                throw new IOException("Too many redirects");
            }

            long total = conn.getContentLengthLong();
            if (total <= 0L) total = info.apkSize;
            long done = 0L;
            long lastReportMs = 0L;
            long lastReportBytes = 0L;
            byte[] buf = new byte[64 * 1024];

            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(part)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("cancelled");
                    }
                    out.write(buf, 0, n);
                    done += n;
                    long now = SystemClock.uptimeMillis();
                    if (cb != null && (done - lastReportBytes >= 65536L || now - lastReportMs >= 100L)) {
                        lastReportBytes = done;
                        lastReportMs = now;
                        cb.onProgress(done, total);
                    }
                }
                out.flush();
            } catch (IOException e) {
                part.delete();
                throw e;
            }

            if (total > 0L && done != total) {
                part.delete();
                throw new IOException("Incomplete download (" + done + " / " + total + " bytes)");
            }
            if (info.apkSize > 0L && done != info.apkSize) {
                part.delete();
                throw new IOException("APK size mismatch (" + done + " / " + info.apkSize + " bytes)");
            }
            if (!part.renameTo(target)) {
                part.delete();
                throw new IOException("Cannot save update APK");
            }
            if (cb != null) cb.onProgress(done, done);
            return target;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean installApk(Context c, File apkFile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !c.getPackageManager().canRequestPackageInstalls()) {
            return false;
        }
        Uri uri = FileProvider.getUriForFile(c, PROVIDER_AUTHORITY, apkFile);
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        c.startActivity(intent);
        return true;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
