package my.astro.iptv;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * v3.6 — SQLite cache of the parsed playlist (Emperor TV pattern).
 * Channels persist across sessions, so a failed network load NEVER empties
 * the list: the app shows the cached playlist instantly at startup and on
 * load failure, and refreshes it only when a fetch actually succeeds.
 * Cache is keyed to the playlist URL that produced it — switching playlists
 * skips the cache so a stale list from another source is never shown.
 */
public final class PlaylistCache extends SQLiteOpenHelper {

    private static final String DB = "mytv_cache.db";
    private static final int VER = 1;

    public PlaylistCache(Context c) {
        super(c, DB, null, VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE channels (ord INTEGER, name TEXT, grp TEXT, url TEXT,"
            + " ua TEXT, referrer TEXT, drmKid TEXT, drmKey TEXT, drmB64 INTEGER, mtype TEXT)");
        db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int o, int n) {
        db.execSQL("DROP TABLE IF EXISTS channels");
        db.execSQL("DROP TABLE IF EXISTS meta");
        onCreate(db);
    }

    /** Replace the whole cache with the current channel list (background thread). */
    public void saveAll(List<MainActivity.Channel> channels, String playlistUrl) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("channels", null, null);
            ContentValues m = new ContentValues();
            m.put("k", "playlist_url");
            m.put("v", playlistUrl == null ? "" : playlistUrl);
            db.insertWithOnConflict("meta", null, m, SQLiteDatabase.CONFLICT_REPLACE);

            ContentValues cv = new ContentValues();
            int ord = 0;
            for (MainActivity.Channel ch : channels) {
                cv.clear();
                cv.put("ord", ord++);
                cv.put("name", ch.name);
                cv.put("grp", ch.group);
                cv.put("url", ch.url);
                cv.put("ua", ch.userAgent);
                cv.put("referrer", ch.referrer);
                cv.put("drmKid", ch.drmKid);
                cv.put("drmKey", ch.drmKey);
                cv.put("drmB64", ch.drmAlreadyB64 ? 1 : 0);
                cv.put("mtype", ch.manifestType);
                db.insert("channels", null, cv);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Cached channels for THIS playlist URL (empty if cache missing / other source). */
    public List<MainActivity.Channel> loadAll(String playlistUrl) {
        List<MainActivity.Channel> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String savedUrl = null;
        try (Cursor mc = db.query("meta", new String[]{"v"}, "k=?",
                new String[]{"playlist_url"}, null, null, null)) {
            if (mc.moveToFirst()) savedUrl = mc.getString(0);
        } catch (Exception ignored) { }
        if (savedUrl == null || playlistUrl == null || !savedUrl.equals(playlistUrl)) {
            return out;  // cache from another playlist — don't show stale source
        }
        try (Cursor c = db.query("channels",
                new String[]{"name", "grp", "url", "ua", "referrer", "drmKid", "drmKey", "drmB64", "mtype"},
                null, null, null, null, "ord")) {
            while (c.moveToNext()) {
                MainActivity.Channel ch = new MainActivity.Channel();
                ch.name = c.getString(0);
                ch.group = c.getString(1) == null ? "" : c.getString(1);
                ch.url = c.getString(2);
                ch.userAgent = c.getString(3);
                ch.referrer = c.getString(4);
                ch.drmKid = c.getString(5);
                ch.drmKey = c.getString(6);
                ch.drmAlreadyB64 = c.getInt(7) == 1;
                ch.manifestType = c.getString(8);
                if (ch.url != null) out.add(ch);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Same as loadAll but ignores the saved playlist URL — used by AutoMediaService. */
    public List<MainActivity.Channel> loadAllAny() {
        List<MainActivity.Channel> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("channels",
                new String[]{"name", "grp", "url", "ua", "referrer", "drmKid", "drmKey", "drmB64", "mtype"},
                null, null, null, null, "ord")) {
            while (c.moveToNext()) {
                MainActivity.Channel ch = new MainActivity.Channel();
                ch.name = c.getString(0);
                ch.group = c.getString(1) == null ? "" : c.getString(1);
                ch.url = c.getString(2);
                ch.userAgent = c.getString(3);
                ch.referrer = c.getString(4);
                ch.drmKid = c.getString(5);
                ch.drmKey = c.getString(6);
                ch.drmAlreadyB64 = c.getInt(7) == 1;
                ch.manifestType = c.getString(8);
                if (ch.url != null) out.add(ch);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** The playlist URL that produced the current cache (null if none). */
    public String savedUrl() {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor mc = db.query("meta", new String[]{"v"}, "k=?",
                new String[]{"playlist_url"}, null, null, null)) {
            if (mc.moveToFirst()) return mc.getString(0);
        } catch (Exception ignored) { }
        return null;
    }
}
