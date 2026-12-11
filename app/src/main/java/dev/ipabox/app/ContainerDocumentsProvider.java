// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Exposes IpaBox container storage spaces (per-app Documents, Files.app On My iPhone,
 * Media/Downloads, Media/DCIM) to Android's system file picker and third-party SAF file managers.
 */
public final class ContainerDocumentsProvider extends DocumentsProvider {
    static final String AUTHORITY = "dev.ipabox.app.documents";
    private static final String ROOT_ID = "ipabox_root";
    private static final String ROOT_DOC_ID = "root";
    private static final String SPACE_PREFIX = "space/";

    private static final String[] DEFAULT_ROOT_PROJECTION = {
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
    };

    static final class ResolvedDoc {
        final ContainerFiles.Space space;
        final File file;
        final boolean isVirtualRoot;
        final boolean isSpaceRoot;

        ResolvedDoc(ContainerFiles.Space space, File file, boolean isVirtualRoot, boolean isSpaceRoot) {
            this.space = space;
            this.file = file;
            this.isVirtualRoot = isVirtualRoot;
            this.isSpaceRoot = isSpaceRoot;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        Context ctx = getContext();
        String[] cols = projection != null ? projection : DEFAULT_ROOT_PROJECTION;
        MatrixCursor cursor = new MatrixCursor(cols);
        if (ctx == null) return cursor;

        MatrixCursor.RowBuilder row = cursor.newRow();
        long available = Kernel.home(ctx).getUsableSpace();
        for (String col : cols) {
            switch (col) {
                case Root.COLUMN_ROOT_ID:
                    row.add(ROOT_ID);
                    break;
                case Root.COLUMN_DOCUMENT_ID:
                    row.add(ROOT_DOC_ID);
                    break;
                case Root.COLUMN_TITLE:
                    row.add(ctx.getString(R.string.app_name));
                    break;
                case Root.COLUMN_SUMMARY:
                    row.add(ctx.getString(R.string.files_provider_summary));
                    break;
                case Root.COLUMN_ICON:
                    row.add(R.mipmap.ic_launcher);
                    break;
                case Root.COLUMN_FLAGS:
                    row.add(Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD);
                    break;
                case Root.COLUMN_AVAILABLE_BYTES:
                    row.add(available);
                    break;
                default:
                    row.add(null);
                    break;
            }
        }
        return cursor;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        Context ctx = requireContextCompat();
        String[] cols = projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION;
        MatrixCursor cursor = new MatrixCursor(cols);
        ResolvedDoc resolved = resolveDoc(ctx, documentId);
        if (resolved.isVirtualRoot) {
            addRow(cursor, cols, ROOT_DOC_ID, ctx.getString(R.string.app_name),
                    Document.MIME_TYPE_DIR, 0L, 0L, 0, null);
        } else if (resolved.isSpaceRoot) {
            addRow(cursor, cols, documentId, resolved.space.title,
                    Document.MIME_TYPE_DIR, 0L, resolved.file.lastModified(),
                    Document.FLAG_DIR_SUPPORTS_CREATE, resolved.space.subtitle);
        } else {
            addFileRow(cursor, cols, documentId, resolved.file);
        }
        return cursor;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        Context ctx = requireContextCompat();
        String[] cols = projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION;
        MatrixCursor cursor = new MatrixCursor(cols);
        ResolvedDoc parent = resolveDoc(ctx, parentDocumentId);
        if (parent.isVirtualRoot) {
            for (ContainerFiles.Space space : ContainerFiles.listSpaces(ctx)) {
                String docId = spaceDocId(space.id);
                addRow(cursor, cols, docId, space.title, Document.MIME_TYPE_DIR, 0L,
                        space.dir.lastModified(), Document.FLAG_DIR_SUPPORTS_CREATE, space.subtitle);
            }
        } else {
            if (!parent.file.isDirectory()) {
                throw new FileNotFoundException("Not a directory: " + parentDocumentId);
            }
            for (ContainerFiles.Entry entry : ContainerFiles.listEntries(parent.file)) {
                String childDocId = parentDocumentId + "/" + entry.name;
                addFileRow(cursor, cols, childDocId, entry.file);
            }
        }
        Uri notifyUri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId);
        cursor.setNotificationUri(ctx.getContentResolver(), notifyUri);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        Context ctx = requireContextCompat();
        ResolvedDoc doc = resolveDoc(ctx, documentId);
        if (doc.isVirtualRoot || doc.isSpaceRoot || doc.file.isDirectory()
                || Files.isSymbolicLink(doc.file.toPath())) {
            throw new FileNotFoundException("Not an openable file: " + documentId);
        }
        final int accessMode = ParcelFileDescriptor.parseMode(mode);
        final boolean isWrite = mode != null && mode.indexOf('w') >= 0;
        if (!isWrite) {
            return ParcelFileDescriptor.open(doc.file, accessMode);
        }
        try {
            return ParcelFileDescriptor.open(doc.file, accessMode,
                    new Handler(Looper.getMainLooper()), e -> {
                        ContainerFiles.setContainerPerms(doc.file, false);
                        notifyParentChanged(ctx, parentDocId(documentId));
                    });
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to open for write: " + e.getMessage());
        }
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        Context ctx = requireContextCompat();
        ResolvedDoc parent = resolveDoc(ctx, parentDocumentId);
        if (parent.isVirtualRoot || !parent.file.isDirectory()) {
            throw new FileNotFoundException("Cannot create document inside: " + parentDocumentId);
        }
        String cleanName = ContainerFiles.sanitizeName(displayName);
        if (cleanName == null) {
            cleanName = Document.MIME_TYPE_DIR.equals(mimeType) ? "New Folder" : "file";
        }
        File dest = ContainerFiles.uniqueFile(parent.file, cleanName);
        if (!ContainerFiles.isInside(dest, parent.space.dir)) {
            throw new FileNotFoundException("Invalid destination path");
        }
        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            if (!dest.mkdir()) {
                throw new FileNotFoundException("Failed to create folder: " + dest.getName());
            }
            ContainerFiles.setContainerPerms(dest, true);
        } else {
            try {
                if (!dest.createNewFile()) {
                    throw new FileNotFoundException("Failed to create file: " + dest.getName());
                }
                ContainerFiles.setContainerPerms(dest, false);
            } catch (IOException e) {
                throw new FileNotFoundException("Failed to create file: " + e.getMessage());
            }
        }
        notifyParentChanged(ctx, parentDocumentId);
        return parentDocumentId + "/" + dest.getName();
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        Context ctx = requireContextCompat();
        ResolvedDoc doc = resolveDoc(ctx, documentId);
        if (doc.isVirtualRoot || doc.isSpaceRoot) {
            throw new FileNotFoundException("Cannot delete root space: " + documentId);
        }
        try {
            ContainerFiles.deleteEntry(doc.file, doc.space.dir);
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to delete: " + e.getMessage());
        } finally {
            notifyParentChanged(ctx, parentDocId(documentId));
        }
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        Context ctx = requireContextCompat();
        ResolvedDoc doc = resolveDoc(ctx, documentId);
        if (doc.isVirtualRoot || doc.isSpaceRoot) {
            throw new FileNotFoundException("Cannot rename root space: " + documentId);
        }
        File renamed;
        try {
            renamed = ContainerFiles.renameEntry(doc.file, doc.space.dir, displayName);
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to rename: " + e.getMessage());
        }
        String parentId = parentDocId(documentId);
        notifyParentChanged(ctx, parentId);
        return parentId + "/" + renamed.getName();
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        try {
            Context ctx = requireContextCompat();
            ResolvedDoc parent = resolveDoc(ctx, parentDocumentId);
            if (parentDocumentId.equals(documentId)) return true;
            ResolvedDoc child = resolveDoc(ctx, documentId);
            if (parent.isVirtualRoot) return !child.isVirtualRoot;
            return !child.isVirtualRoot && parent.file.isDirectory()
                    && parent.space.id.equals(child.space.id)
                    && !parent.file.equals(child.file)
                    && ContainerFiles.isInside(child.file, parent.file);
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    private Context requireContextCompat() throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null) throw new FileNotFoundException("Provider context unavailable");
        return ctx;
    }

    private static String spaceDocId(String spaceId) {
        return SPACE_PREFIX + Uri.encode(spaceId);
    }

    private static String parentDocId(String docId) {
        if (docId == null || ROOT_DOC_ID.equals(docId)) return ROOT_DOC_ID;
        int slash = docId.lastIndexOf('/');
        if (slash <= SPACE_PREFIX.length() - 1) return ROOT_DOC_ID;
        String parent = docId.substring(0, slash);
        return parent.equals("space") ? ROOT_DOC_ID : parent;
    }

    static void notifyParentChanged(Context ctx, String parentDocumentId) {
        if (ctx == null || parentDocumentId == null) return;
        ctx.getContentResolver().notifyChange(
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId),
                null,
                false
        );
    }

    static ResolvedDoc resolveDoc(Context ctx, String documentId) throws FileNotFoundException {
        if (ROOT_DOC_ID.equals(documentId)) {
            return new ResolvedDoc(null, null, true, false);
        }
        if (documentId == null || !documentId.startsWith(SPACE_PREFIX)) {
            throw new FileNotFoundException("Unknown documentId: " + documentId);
        }
        String rest = documentId.substring(SPACE_PREFIX.length());
        int slash = rest.indexOf('/');
        String encodedSpaceId = slash >= 0 ? rest.substring(0, slash) : rest;
        String relPath = slash >= 0 ? rest.substring(slash + 1) : "";

        String spaceId = Uri.decode(encodedSpaceId);
        ContainerFiles.Space space = ContainerFiles.resolveSpace(ctx, spaceId);
        if (space == null || space.dir == null || !ContainerFiles.isInside(space.dir, ContainerFiles.mobileRoot(ctx))) {
            throw new FileNotFoundException("Space unavailable: " + spaceId);
        }
        if (slash < 0) {
            return new ResolvedDoc(space, space.dir, false, true);
        }
        if (relPath.contains("\\")) {
            throw new FileNotFoundException("Invalid path: " + documentId);
        }
        File cur = space.dir;
        for (String seg : relPath.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new FileNotFoundException("Invalid path segment: " + documentId);
            }
            cur = new File(cur, seg);
        }
        if (!ContainerFiles.safePath(cur, space.dir) || !cur.exists() || !ContainerFiles.isInside(cur, space.dir)) {
            throw new FileNotFoundException("Not found: " + documentId);
        }
        return new ResolvedDoc(space, cur, false, false);
    }

    private static void addFileRow(MatrixCursor cursor, String[] cols, String docId, File file) {
        boolean isDir = file.isDirectory();
        String mime = isDir ? Document.MIME_TYPE_DIR : ContainerFiles.mimeTypeForName(file.getName());
        int flags = isDir
                ? (Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME)
                : (Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME);
        long size = isDir ? 0L : file.length();
        addRow(cursor, cols, docId, file.getName(), mime, size, file.lastModified(), flags, null);
    }

    private static void addRow(
            MatrixCursor cursor,
            String[] cols,
            String docId,
            String displayName,
            String mimeType,
            long size,
            long lastModified,
            int flags,
            String summary
    ) {
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String col : cols) {
            switch (col) {
                case Document.COLUMN_DOCUMENT_ID:
                    row.add(docId);
                    break;
                case Document.COLUMN_DISPLAY_NAME:
                    row.add(displayName);
                    break;
                case Document.COLUMN_MIME_TYPE:
                    row.add(mimeType);
                    break;
                case Document.COLUMN_SIZE:
                    row.add(size);
                    break;
                case Document.COLUMN_LAST_MODIFIED:
                    row.add(lastModified);
                    break;
                case Document.COLUMN_FLAGS:
                    row.add(flags);
                    break;
                case Document.COLUMN_SUMMARY:
                    row.add(summary);
                    break;
                default:
                    row.add(null);
                    break;
            }
        }
    }
}
