package com.bustracker.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal FileProvider for in-app updates (v2.3.3): serves only
 * the downloaded update APK from the app's external Downloads
 * folder (getExternalFilesDir(DIRECTORY_DOWNLOADS)/updates) to
 * the Android package installer via a content:// URI with a
 * temporary read grant. No AndroidX dependency. Path traversal
 * outside the updates folder is refused.
 */
public class UpdateFileProvider extends ContentProvider {
    public static final String AUTHORITY =
            "com.bustracker.app.fileprovider";

    public static File updatesDir(android.content.Context ctx) {
        File base = ctx.getExternalFilesDir(
                Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = ctx.getFilesDir();
        File dir = new File(base, "updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static Uri uriForFile(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("updates")
                .appendPath(file.getName())
                .build();
    }

    private File fileForUri(Uri uri) throws FileNotFoundException {
        if (getContext() == null)
            throw new FileNotFoundException("no context");
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("\\")
                || name.contains("..")
                || !name.toLowerCase().endsWith(".apk")) {
            throw new FileNotFoundException("bad update file");
        }
        File dir = updatesDir(getContext());
        File file = new File(dir, name);
        try {
            String dirPath = dir.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(dirPath + File.separator))
                throw new FileNotFoundException("outside updates");
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new FileNotFoundException("bad update path");
        }
        return file;
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File file = fileForUri(uri);
        if (!file.exists() || file.length() <= 0)
            throw new FileNotFoundException("update apk missing");
        return ParcelFileDescriptor.open(file,
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection,
            String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        try {
            File file = fileForUri(uri);
            if (file.exists())
                cursor.addRow(new Object[]{file.getName(), file.length()});
        } catch (Exception ignored) {}
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read only");
    }

    @Override public int delete(Uri uri, String selection,
            String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }

    @Override public int update(Uri uri, ContentValues values,
            String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }
}
