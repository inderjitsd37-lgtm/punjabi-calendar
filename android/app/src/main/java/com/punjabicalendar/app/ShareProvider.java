package com.punjabicalendar.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Minimal read-only provider that lets other apps (WhatsApp, Gallery, Drive…) read the
 * share-card PNGs the app writes into its private cache folder "shared/".
 * Written by hand so the app keeps working without AndroidX (no FileProvider dependency).
 */
public class ShareProvider extends ContentProvider {
    static final String DIR_NAME = "shared";
    static final String UPDATE_DIR = "update";

    static String authority(android.content.Context ctx) {
        return ctx.getPackageName() + ".share";
    }

    static Uri uriFor(android.content.Context ctx, String fileName) {
        return new Uri.Builder().scheme("content").authority(authority(ctx)).appendPath(fileName).build();
    }

    /** content://<pkg>.share/update/<name> — the downloaded update APK, read by Android's installer. */
    static Uri updateUriFor(android.content.Context ctx, String fileName) {
        return new Uri.Builder().scheme("content").authority(authority(ctx)).appendPath(UPDATE_DIR).appendPath(fileName).build();
    }

    private File fileFor(Uri uri) throws FileNotFoundException {
        java.util.List<String> segs = uri.getPathSegments();
        if (segs == null || getContext() == null) throw new FileNotFoundException("No file");
        String dirName;
        String name;
        if (segs.size() == 1) {
            dirName = DIR_NAME;
            name = segs.get(0);
        } else if (segs.size() == 2 && (DIR_NAME.equals(segs.get(0)) || UPDATE_DIR.equals(segs.get(0)))) {
            dirName = segs.get(0);
            name = segs.get(1);
        } else {
            throw new FileNotFoundException("Unknown path");
        }
        File dir = new File(getContext().getCacheDir(), dirName);
        File file = new File(dir, name);
        try {
            // Never serve anything outside cache/shared (e.g. "../" tricks).
            if (!file.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                throw new FileNotFoundException("Outside share folder");
            }
        } catch (IOException e) {
            throw new FileNotFoundException("Bad path");
        }
        if (!file.isFile()) throw new FileNotFoundException("Missing file");
        return file;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = fileFor(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] cols = projection != null ? projection : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = file.length();
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        String last = uri.getLastPathSegment();
        if (last != null && last.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            return "application/vnd.android.package-archive";
        }
        return "image/png";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
