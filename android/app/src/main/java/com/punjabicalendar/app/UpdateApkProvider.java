package com.punjabicalendar.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * Read-only provider that hands the downloaded update APK to Android's package installer
 * (content:// URI, Android 7+). It serves exactly one file: cache/update/PunjabiCalendar-update.apk.
 */
public class UpdateApkProvider extends ContentProvider {
    static final String DIR_NAME = "update";
    static final String APK_NAME = "PunjabiCalendar-update.apk";

    static Uri uriFor(Context ctx) {
        return new Uri.Builder().scheme("content").authority(ctx.getPackageName() + ".updateprovider")
                .appendPath(APK_NAME).build();
    }

    static File apkFile(Context ctx) {
        return new File(new File(ctx.getCacheDir(), DIR_NAME), APK_NAME);
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null || !APK_NAME.equals(uri.getLastPathSegment())) {
            throw new FileNotFoundException("Invalid URI");
        }
        File f = apkFile(ctx);
        if (!f.isFile()) throw new FileNotFoundException("No update downloaded");
        return f;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveFile(uri);
            String[] cols = (projection != null && projection.length > 0)
                    ? projection
                    : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
                else row[i] = null;
            }
            cursor.addRow(row);
            return cursor;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
