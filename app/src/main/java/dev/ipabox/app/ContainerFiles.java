// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Safe file discovery and Android <-> iOS container I/O (per-app Documents, Files.app On My iPhone,
 * Media/Downloads, and Media/DCIM) inside {@code files/root/private/var/mobile}.
 */
final class ContainerFiles {
    private static final String MCM_META = ".com.apple.mobile_container_manager.metadata.plist";
    private static final String LOCAL_STORAGE_GROUP = "group.com.apple.FileProvider.LocalStorage";
    static final String SHARE_AUTHORITY = "dev.ipabox.app.updates";

    static final class Space {
        final String id;
        final String title;
        final String subtitle;
        final File dir;
        final String bundleId;
        final boolean isApp;

        Space(String id, String title, String subtitle, File dir, String bundleId, boolean isApp) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
            this.dir = dir;
            this.bundleId = bundleId;
            this.isApp = isApp;
        }
    }

    static final class Entry {
        final File file;
        final String name;
        final boolean directory;
        final long size;
        final long lastModified;
        final String mimeType;

        Entry(File file, String name, boolean directory, long size, long lastModified, String mimeType) {
            this.file = file;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.lastModified = lastModified;
            this.mimeType = mimeType;
        }
    }

    private ContainerFiles() { }

    private static final class ImportCommit {
        static { System.loadLibrary("ipaboxfiles"); }

        private static native int renameNoReplace(byte[] source, byte[] target);

        private static byte[] path(File file) {
            return (file.getAbsolutePath() + '\0').getBytes(StandardCharsets.UTF_8);
        }
    }

    static File mobileRoot(Context c) {
        return new File(Kernel.home(c), "root/private/var/mobile");
    }

    static boolean runtimeReady(Context c) {
        return FirmwareInstall.status.phase != FirmwareInstall.Phase.RUNNING && Kernel.hasFirmware(c);
    }

    static void requireRuntime(Context c) throws IOException {
        if (!runtimeReady(c)) throw new IOException("Container storage unavailable");
    }

    static boolean safePath(File file, File root) {
        for (File cur = file; cur != null; cur = cur.getParentFile()) {
            if (Files.isSymbolicLink(cur.toPath()) || ".".equals(cur.getName()) || "..".equals(cur.getName())) return false;
            if (cur.equals(root)) return true;
        }
        return false;
    }

    static boolean isInside(File candidate, File root) {
        if (candidate == null || root == null) return false;
        try {
            String candCanon = candidate.getCanonicalPath();
            String rootCanon = root.getCanonicalPath();
            return candCanon.equals(rootCanon) || candCanon.startsWith(rootCanon + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    static void setContainerPerms(File f, boolean directory) {
        if (f == null) return;
        f.setReadable(true, false);
        f.setWritable(true, false);
        if (directory) f.setExecutable(true, false);
    }

    static File findLocalStorageDir(Context c) {
        File appGroups = new File(mobileRoot(c), "Containers/Shared/AppGroup");
        File[] dirs = appGroups.listFiles();
        if (dirs == null) return null;
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            File meta = new File(dir, MCM_META);
            if (!meta.isFile()) continue;
            try {
                Map<String, Object> map = BinaryPlist.parse(meta);
                if (LOCAL_STORAGE_GROUP.equals(BinaryPlist.getString(map, "MCMMetadataIdentifier"))) {
                    File storage = new File(dir, "File Provider Storage");
                    if (!safePath(storage, mobileRoot(c))) return null;
                    if (!storage.exists()) {
                        storage.mkdirs();
                        setContainerPerms(storage, true);
                    }
                    return storage.isDirectory() && isInside(storage, mobileRoot(c)) ? storage : null;
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            File storage = new File(dir, "File Provider Storage");
            if (storage.isDirectory() && safePath(storage, mobileRoot(c))) {
                return storage;
            }
        }
        return null;
    }

    static File ensureDownloadsDir(Context c) {
        File dir = new File(mobileRoot(c), "Media/Downloads");
        if (!safePath(dir, mobileRoot(c))) return null;
        if (!dir.exists()) {
            dir.mkdirs();
            setContainerPerms(dir, true);
        }
        return dir.isDirectory() ? dir : null;
    }

    static File findDcimDir(Context c) {
        File dcim = new File(mobileRoot(c), "Media/DCIM");
        return dcim.isDirectory() && safePath(dcim, mobileRoot(c)) ? dcim : null;
    }

    static File findAppDocumentsDir(Context c, String bundleId) {
        File dataDir = AppRegistry.findDataContainer(c, bundleId);
        if (dataDir == null || !dataDir.isDirectory()) return null;
        File dataRoot = new File(mobileRoot(c), "Containers/Data/Application");
        if (!isInside(dataDir, dataRoot)) return null;
        File docs = new File(dataDir, "Documents");
        if (!safePath(docs, mobileRoot(c))) return null;
        if (!docs.exists()) {
            docs.mkdirs();
            setContainerPerms(docs, true);
        }
        return docs.isDirectory() && isInside(docs, dataDir) ? docs : null;
    }

    static List<Space> listSpaces(Context c) {
        if (!runtimeReady(c)) return Collections.emptyList();
        List<Space> spaces = new ArrayList<>();
        File localStorage = findLocalStorageDir(c);
        if (localStorage != null) {
            spaces.add(new Space(
                    "local_storage",
                    c.getString(R.string.files_space_on_iphone),
                    "Files.app · File Provider Storage",
                    localStorage,
                    null,
                    false
            ));
        }
        Space downloads = resolveSpace(c, "downloads");
        if (downloads != null) spaces.add(downloads);
        File dcim = findDcimDir(c);
        if (dcim != null) {
            spaces.add(new Space(
                    "dcim",
                    c.getString(R.string.files_space_dcim),
                    "Media/DCIM",
                    dcim,
                    null,
                    false
            ));
        }
        for (AppRegistry.AppInfo app : AppRegistry.scanUserApps(c)) {
            File docs = findAppDocumentsDir(c, app.bundleId);
            if (docs != null) {
                spaces.add(new Space(
                        "app:" + app.bundleId,
                        app.displayName,
                        app.bundleId,
                        docs,
                        app.bundleId,
                        true
                ));
            }
        }
        return spaces;
    }

    static Space resolveSpace(Context c, String spaceId) {
        if (!runtimeReady(c) || spaceId == null || spaceId.isEmpty()) return null;
        if ("local_storage".equals(spaceId)) {
            File dir = findLocalStorageDir(c);
            return dir != null ? new Space(spaceId, c.getString(R.string.files_space_on_iphone),
                    "Files.app · File Provider Storage", dir, null, false) : null;
        }
        if ("downloads".equals(spaceId)) {
            File dir = ensureDownloadsDir(c);
            return dir == null ? null : new Space(spaceId, c.getString(R.string.files_space_downloads),
                    "Media/Downloads", dir, null, false);
        }
        if ("dcim".equals(spaceId)) {
            File dir = findDcimDir(c);
            return dir != null ? new Space(spaceId, c.getString(R.string.files_space_dcim),
                    "Media/DCIM", dir, null, false) : null;
        }
        if (spaceId.startsWith("app:")) {
            String bundleId = spaceId.substring(4);
            File docs = findAppDocumentsDir(c, bundleId);
            if (docs == null) return null;
            AppRegistry.AppInfo app = AppRegistry.findApp(c, bundleId);
            String title = app != null ? app.displayName : bundleId;
            return new Space(spaceId, title, bundleId, docs, bundleId, true);
        }
        return null;
    }

    static List<Entry> listEntries(File dir) {
        if (dir == null || !dir.isDirectory()) return Collections.emptyList();
        File[] children = dir.listFiles();
        if (children == null) return Collections.emptyList();
        List<Entry> out = new ArrayList<>();
        for (File child : children) {
            String name = child.getName();
            if (MCM_META.equals(name) || ".DS_Store".equals(name) || name.startsWith(".ipabox-import.")) {
                continue;
            }
            if (Files.isSymbolicLink(child.toPath())) continue;
            boolean isDir = child.isDirectory();
            long size = isDir ? 0L : child.length();
            String mime = isDir ? "vnd.android.document/directory" : mimeTypeForName(name);
            out.add(new Entry(child, name, isDir, size, child.lastModified(), mime));
        }
        Collections.sort(out, (a, b) -> {
            if (a.directory != b.directory) return a.directory ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return out;
    }

    static String sanitizeName(String raw) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '/' || ch == '\\' || ch == '\0' || ch < 0x20 || ch == 0x7F) continue;
            sb.append(ch);
        }
        String clean = sb.toString().trim();
        if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean)) return null;
        return clean;
    }

    static File uniqueFile(File dir, String desiredName) {
        String name = sanitizeName(desiredName);
        if (name == null) name = "file";
        File candidate = new File(dir, name);
        if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) return candidate;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int idx = 1; idx < 10000; idx++) {
            candidate = new File(dir, base + " (" + idx + ")" + ext);
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) return candidate;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    static File importFromUri(Context c, Uri srcUri, File targetDir) throws IOException {
        requireRuntime(c);
        if (srcUri == null || targetDir == null || !targetDir.isDirectory()
                || Files.isSymbolicLink(targetDir.toPath()) || !isInside(targetDir, mobileRoot(c))) {
            throw new IOException("Invalid target directory");
        }
        String displayName = queryDisplayName(c.getContentResolver(), srcUri);
        String cleanName = sanitizeName(displayName);
        if (cleanName == null) cleanName = "imported_file";
        File part = File.createTempFile(".ipabox-import.", ".part", targetDir);
        try {
            try (InputStream in = c.getContentResolver().openInputStream(srcUri)) {
                if (in == null) throw new IOException("Cannot open input URI");
                try (OutputStream out = new FileOutputStream(part)) {
                    copyStream(in, out);
                }
            }
            setContainerPerms(part, false);
            requireRuntime(c);
            byte[] source = ImportCommit.path(part);
            while (true) {
                File dest = uniqueFile(targetDir, cleanName);
                int error = ImportCommit.renameNoReplace(source, ImportCommit.path(dest));
                if (error == 0) return dest;
                if (error != android.system.OsConstants.EEXIST) {
                    throw new IOException("Cannot publish imported file: " + android.system.Os.strerror(error));
                }
            }
        } finally {
            Files.deleteIfExists(part.toPath());
        }
    }

    static void exportToUri(Context c, File srcFile, Uri destUri) throws IOException {
        if (srcFile == null || !srcFile.isFile() || Files.isSymbolicLink(srcFile.toPath())
                || !isInside(srcFile, mobileRoot(c))) {
            throw new IOException("Invalid source file");
        }
        try (InputStream in = new FileInputStream(srcFile);
             OutputStream out = c.getContentResolver().openOutputStream(destUri)) {
            if (out == null) throw new IOException("Cannot open output URI");
            copyStream(in, out);
        }
    }

    static String exportToDownloads(Context c, File srcFile) throws IOException {
        if (srcFile == null || !srcFile.isFile() || Files.isSymbolicLink(srcFile.toPath())
                || !isInside(srcFile, mobileRoot(c))) {
            throw new IOException("Invalid source file");
        }
        if (Build.VERSION.SDK_INT < 29) {
            throw new UnsupportedOperationException("SAF_REQUIRED");
        }
        ContentResolver cr = c.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, srcFile.getName());
        values.put(MediaStore.Downloads.MIME_TYPE, mimeTypeForName(srcFile.getName()));
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/IpaBox");
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri itemUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (itemUri == null) {
            throw new IOException("MediaStore insert returned null");
        }
        boolean completed = false;
        try {
            try (InputStream in = new FileInputStream(srcFile);
                 OutputStream out = cr.openOutputStream(itemUri)) {
                if (out == null) throw new IOException("Cannot open MediaStore output stream");
                copyStream(in, out);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(itemUri, ready, null, null);
            completed = true;
            String actualName = queryDisplayName(cr, itemUri);
            return "Download/IpaBox/" + (actualName != null ? actualName : srcFile.getName());
        } finally {
            if (!completed) {
                try {
                    cr.delete(itemUri, null, null);
                } catch (Exception ignored) { }
            }
        }
    }

    static void shareFile(Context c, File srcFile) throws IOException {
        if (srcFile == null || !srcFile.isFile() || Files.isSymbolicLink(srcFile.toPath())
                || !isInside(srcFile, mobileRoot(c))) {
            throw new IOException("Invalid source file");
        }
        Uri uri = FileProvider.getUriForFile(c, SHARE_AUTHORITY, srcFile);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mimeTypeForName(srcFile.getName()));
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, srcFile.getName());
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!(c instanceof Activity)) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        c.startActivity(chooser);
    }

    static File createFolder(File parentDir, File spaceRoot, String rawName) throws IOException {
        if (parentDir == null || !parentDir.isDirectory() || !isInside(parentDir, spaceRoot)) {
            throw new IOException("Invalid parent folder");
        }
        String clean = sanitizeName(rawName);
        if (clean == null) throw new IOException("Invalid folder name");
        File dir = new File(parentDir, clean);
        if (!isInside(dir, parentDir) || dir.equals(parentDir)) {
            throw new IOException("Invalid folder path");
        }
        if (dir.exists()) {
            throw new IOException("Folder already exists");
        }
        if (!dir.mkdir()) {
            throw new IOException("Cannot create folder");
        }
        setContainerPerms(dir, true);
        return dir;
    }

    static File renameEntry(File target, File spaceRoot, String rawName) throws IOException {
        if (target == null || !target.exists() || Files.isSymbolicLink(target.toPath())
                || target.equals(spaceRoot) || !isInside(target, spaceRoot)) {
            throw new IOException("Invalid rename target");
        }
        String clean = sanitizeName(rawName);
        if (clean == null) throw new IOException("Invalid name");
        File parent = target.getParentFile();
        if (parent == null || !isInside(parent, spaceRoot)) {
            throw new IOException("Invalid parent");
        }
        File dest = new File(parent, clean);
        if (!isInside(dest, parent) || dest.equals(parent)) {
            throw new IOException("Invalid destination name");
        }
        if (dest.exists()) {
            throw new IOException("Target already exists");
        }
        if (!target.renameTo(dest)) {
            throw new IOException("Rename failed");
        }
        return dest;
    }

    static void deleteEntry(File target, File spaceRoot) throws IOException {
        if (target == null || !target.exists() || target.equals(spaceRoot) || !isInside(target, spaceRoot)) {
            throw new IOException("Invalid delete target");
        }
        deleteRecursively(target);
    }

    static String mimeTypeForName(String name) {
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot + 1 < name.length()) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null && !mime.isEmpty()) return mime;
        }
        return "application/octet-stream";
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor cursor = cr.query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        } catch (RuntimeException ignored) { }
        String seg = uri.getLastPathSegment();
        if (seg != null) {
            int slash = seg.lastIndexOf('/');
            return slash >= 0 ? seg.substring(slash + 1) : seg;
        }
        return null;
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        out.flush();
    }

    private static void deleteRecursively(File f) throws IOException {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children == null) throw new IOException("Cannot list " + f.getName());
            for (File child : children) deleteRecursively(child);
        }
        Files.delete(f.toPath());
    }
}
