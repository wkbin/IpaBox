// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Unpacks Payload/ from IPA archives into /private/var/mobile/Media/iDroidInbox and wakes
 * the guest daemon via its FIFO.
 */
final class IpaInstaller {
    private static final String TAG = "IpaBox";
    static final String ACTION = "dev.ipabox.app.INSTALL";
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    static final class InstallResult {
        final boolean ok;
        final String error;
        final String bundleId;
        final String displayName;

        InstallResult(boolean ok, String error, String bundleId, String displayName) {
            this.ok = ok;
            this.error = error;
            this.bundleId = bundleId;
            this.displayName = displayName;
        }
    }

    private IpaInstaller() { }

    static String displayName(Context c, Uri u) {
        if ("file".equals(u.getScheme())) return u.getLastPathSegment();
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no name for " + u, e);
        }
        return null;
    }

    static void handle(Context c, Intent intent, Runnable onComplete) {
        if (intent == null || !ACTION.equals(intent.getAction()) || intent.getClipData() == null) return;
        Context app = c.getApplicationContext();
        ClipData clip = intent.getClipData();
        for (int i = 0; i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u != null) {
                worker.execute(() -> {
                    boolean ok = install(app, u);
                    if (ok && onComplete != null) onComplete.run();
                });
            }
        }
    }

    private static boolean install(Context c, Uri uri) {
        File inbox = new File(Kernel.home(c), "root/private/var/mobile/Media/iDroidInbox");
        String name = displayName(c, uri);
        if (name == null) name = String.valueOf(uri.getLastPathSegment());
        String entry = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        File part = new File(inbox, entry + ".part");
        File tmpIpa = new File(c.getCacheDir(), "ipa-import-" + entry + ".ipa");
        try {
            if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("cannot make " + inbox);
            long size = size(c, uri), free = new StatFs(inbox.getPath()).getAvailableBytes();
            if (size > 0 && size * 2 > free) {
                toast(c, c.getString(R.string.ipa_no_space, Setup.bytes(size * 2), Setup.bytes(free)));
                return false;
            }
            copyUriToFile(c, uri, tmpIpa);
            int found = unpackZipFile(tmpIpa, part);
            if (found != 0) {
                deleteAll(part);
                toast(c, c.getString(found < 0 ? R.string.ipa_not_zip : R.string.ipa_no_payload, name));
                return false;
            }
            normalizeExtractedAppPlists(new File(part, "Payload"));
            if (!part.renameTo(new File(inbox, entry))) throw new IOException("cannot rename " + part);
        } catch (IOException | SecurityException e) {
            Log.e(TAG, "cannot unpack " + uri, e);
            deleteAll(part);
            toast(c, c.getString(R.string.ipa_read_failed, name));
            return false;
        } finally {
            tmpIpa.delete();
        }
        wake(new File(inbox, ".wake"));
        return true;
    }

    static InstallResult installFile(Context c, File ipaFile, String displayName) {
        if (ipaFile == null || !ipaFile.isFile()) {
            return new InstallResult(false, "Missing IPA file", null, null);
        }
        String name = (displayName != null && !displayName.isEmpty()) ? displayName : ipaFile.getName();
        File inbox = new File(Kernel.home(c), "root/private/var/mobile/Media/iDroidInbox");
        String entry = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        File part = new File(inbox, entry + ".part");
        try {
            if (!inbox.isDirectory() && !inbox.mkdirs()) {
                return new InstallResult(false, "Cannot create inbox directory", null, null);
            }
            long size = ipaFile.length(), free = new StatFs(inbox.getPath()).getAvailableBytes();
            if (size > 0 && size * 2 > free) {
                return new InstallResult(false, c.getString(R.string.ipa_no_space, Setup.bytes(size * 2), Setup.bytes(free)), null, null);
            }
            int found = unpackZipFile(ipaFile, part);
            if (found != 0) {
                deleteAll(part);
                return new InstallResult(false, c.getString(found < 0 ? R.string.ipa_not_zip : R.string.ipa_no_payload, name), null, null);
            }
            File payloadDir = new File(part, "Payload");
            normalizeExtractedAppPlists(payloadDir);
            String[] meta = readBundleMetadata(payloadDir);
            if (!part.renameTo(new File(inbox, entry))) {
                deleteAll(part);
                return new InstallResult(false, "Cannot finalize inbox entry", null, null);
            }
            wake(new File(inbox, ".wake"));
            return new InstallResult(true, null, meta[0], meta[1] != null ? meta[1] : name);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "cannot install uploaded IPA " + name, e);
            deleteAll(part);
            return new InstallResult(false, String.valueOf(e.getMessage()), null, null);
        }
    }

    private static String[] readBundleMetadata(File payloadDir) {
        String[] out = new String[] {null, null};
        File[] items = payloadDir.listFiles();
        if (items == null) return out;
        for (File item : items) {
            if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
            File plist = new File(item, "Info.plist");
            if (!plist.isFile()) continue;
            try {
                Map<String, Object> map = BinaryPlist.parse(plist);
                out[0] = BinaryPlist.getString(map, "CFBundleIdentifier");
                String dn = BinaryPlist.getString(map, "CFBundleDisplayName");
                if (dn == null || dn.isEmpty()) dn = BinaryPlist.getString(map, "CFBundleName");
                if (dn == null || dn.isEmpty()) {
                    String n = item.getName();
                    dn = n.endsWith(".app") ? n.substring(0, n.length() - 4) : n;
                }
                out[1] = dn;
                return out;
            } catch (IOException | RuntimeException ignored) { }
        }
        return out;
    }

    private static void normalizeExtractedAppPlists(File payloadDir) {
        File[] items = payloadDir.listFiles();
        if (items == null) return;
        for (File item : items) {
            if (!item.isDirectory() || !item.getName().endsWith(".app")) continue;
            File plist = new File(item, "Info.plist");
            if (!plist.isFile()) {
                File[] appFiles = item.listFiles();
                if (appFiles != null) {
                    for (File cand : appFiles) {
                        if (cand.isFile() && "Info.plist".equalsIgnoreCase(cand.getName())) {
                            if (cand.renameTo(plist)) break;
                        }
                    }
                }
            }
            if (plist.isFile()) {
                try {
                    if (BinaryPlist.convertXmlToBinaryInPlace(plist)) {
                        Log.i(TAG, "Converted XML Info.plist to binary for " + item.getName());
                    }
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Could not convert Info.plist for " + item.getName(), e);
                }
            }
        }
    }

    private static void copyUriToFile(Context c, Uri uri, File dst) throws IOException {
        try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("no stream");
            BufferedInputStream in = new BufferedInputStream(raw, 1 << 16);
            try (OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
        }
    }

    private static int unpackZipFile(File ipaFile, File to) throws IOException {
        try {
            return tryUnpackWithCharset(ipaFile, to, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException utf8Malformed) {
            deleteAll(to);
            Charset fallback = Charset.isSupported("GBK")
                    ? Charset.forName("GBK")
                    : StandardCharsets.ISO_8859_1;
            return tryUnpackWithCharset(ipaFile, to, fallback);
        } catch (ZipException badZip) {
            Log.w(TAG, "Invalid ZIP archive: " + ipaFile.getName(), badZip);
            return -1;
        }
    }

    private static int tryUnpackWithCharset(File ipaFile, File to, Charset charset) throws IOException {
        boolean any = false, payload = false;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("cannot make " + to);
        String canonTo = to.getCanonicalPath();
        byte[] buf = new byte[1 << 16];
        try (ZipFile zip = new ZipFile(ipaFile, charset)) {
            for (Enumeration<? extends ZipEntry> all = zip.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                any = true;
                String entryName = e.getName().replace('\\', '/');
                while (entryName.startsWith("./")) entryName = entryName.substring(2);
                while (entryName.startsWith("/")) entryName = entryName.substring(1);
                if (!entryName.regionMatches(true, 0, "Payload/", 0, 8)) continue;
                String rel = entryName.substring(8);
                if (rel.isEmpty() || rel.startsWith("._")) continue;
                String normalized = "Payload/" + Normalizer.normalize(rel, Normalizer.Form.NFD);
                payload = true;
                File f = new File(to, normalized);
                if (!f.getCanonicalPath().startsWith(canonTo + File.separator)) continue;
                if (e.isDirectory()) {
                    f.mkdirs();
                    continue;
                }
                File parent = f.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = zip.getInputStream(e); OutputStream out = new FileOutputStream(f)) {
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                }
            }
        }
        return !any ? -1 : payload ? 0 : 1;
    }

    private static long size(Context c, Uri u) {
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no size for " + u, e);
        }
        return -1;
    }

    private static void wake(File fifo) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {'\n'}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException e) {
            Log.i(TAG, "daemon not reading yet (" + e.getMessage() + "): will install on start");
        }
    }

    private static void toast(Context c, String text) {
        Log.w(TAG, text);
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(c, text, Toast.LENGTH_LONG).show());
    }

    private static void deleteAll(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File ch : children) deleteAll(ch);
        f.delete();
    }
}
