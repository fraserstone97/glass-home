package app.glasshome.launcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

/**
 * Tells other apps whether Glass Home has something in the top-right corner of the screen (the mute
 * circle, the sleep timer's warning), so one with a clock there (Glassfin) can put it away
 * meanwhile. One row, one column: in_use, 0 or 1. Watch the address to hear when it changes.
 */
public final class CornerProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://app.glasshome.launcher.corner/in_use");

    /** How many windows are up there now. */
    private static int up;
    private static volatile boolean inUse;

    /** A window has gone up (1) or come down (-1); on the main thread. */
    static void count(Context c, int by) {
        up = Math.max(0, up + by);
        boolean now = up > 0;
        if (now == inUse) return;
        inUse = now;
        c.getContentResolver().notifyChange(URI, null);
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(new String[]{"in_use"}, 1);
        c.addRow(new Object[]{inUse ? 1 : 0});
        return c;
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues v) {
        return null;
    }

    @Override public int delete(Uri uri, String where, String[] args) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues v, String where, String[] args) {
        return 0;
    }
}
