package org.sketchfield.prototype.editor;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Test APK's own DocumentsUI root, in a separate process (no target APK or Kotlin runtime).
 * No shared Downloads, network, shell file grants or permission granted to the editor. */
public final class SyntheticDocuments extends DocumentsProvider {
    static final String TITLE = "Sketchfield test files";
    private static final String ROOT = "synthetic";
    private static final String NAME = "synthetic-r[0-9]+-[0-9]+\\.(sf-backup|png)";
    private static final String BACKUP = "application/octet-stream";
    private static final String PNG = "image/png";

    private static String mimeType(String name) { return name.endsWith(".png") ? PNG : BACKUP; }
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        String[] defaults = {Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_MIME_TYPES};
        MatrixCursor c = new MatrixCursor(projection == null ? defaults : projection);
        c.newRow().add(Root.COLUMN_ROOT_ID, ROOT).add(Root.COLUMN_DOCUMENT_ID, ROOT).add(Root.COLUMN_TITLE, TITLE)
            .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD)
            .add(Root.COLUMN_ICON, android.R.drawable.ic_menu_save).add(Root.COLUMN_MIME_TYPES, BACKUP + "\n" + PNG);
        return c;
    }

    private File file(String id) throws FileNotFoundException {
        if (!id.matches(NAME)) throw new FileNotFoundException("Not a synthetic document");
        return new File(getContext().getFilesDir(), id);
    }

    private void document(MatrixCursor c, String id) throws FileNotFoundException {
        boolean root = ROOT.equals(id);
        File f = root ? getContext().getFilesDir() : file(id);
        if (!f.exists()) throw new FileNotFoundException();
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, root ? TITLE : id)
            .add(Document.COLUMN_MIME_TYPE, root ? Document.MIME_TYPE_DIR : mimeType(id))
            .add(Document.COLUMN_FLAGS, root ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE)
            .add(Document.COLUMN_SIZE, root ? null : f.length()).add(Document.COLUMN_LAST_MODIFIED, f.lastModified());
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection == null ? COLUMNS : projection);
        document(c, id);
        return c;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sort) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection == null ? COLUMNS : projection);
        // List just the last created synthetic file so repeats do not depend on scrolling. Earlier
        // files still exist under their own granted IDs; the test checks the source after editing.
        String last = getContext().getSharedPreferences(ROOT, 0).getString("last", null);
        if (ROOT.equals(parent) && last != null) document(c, last);
        return c;
    }

    @Override public boolean isChildDocument(String parent, String id) { return ROOT.equals(parent) && id.matches(NAME); }

    @Override public String createDocument(String parent, String mime, String displayName) throws FileNotFoundException {
        try {
            if (ROOT.equals(parent) && mimeType(displayName).equals(mime) && file(displayName).createNewFile()) {
                getContext().getSharedPreferences(ROOT, 0).edit().putString("last", displayName).apply();
                return displayName;
            }
        } catch (IOException e) { throw new FileNotFoundException(e.toString()); }
        throw new FileNotFoundException();
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }
}
