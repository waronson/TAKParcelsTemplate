package com.takparcels.plugin.data;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import com.atakmap.coremap.filesystem.FileSystemUtils;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.model.ParcelRecord;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Offline parcels from a SQLite file built by {@code tools/import_parcels.py} from any data the
 * region has (shapefile, file geodatabase, GeoPackage, KML, GeoJSON, CSV, or a full download of
 * an ArcGIS layer). The file either ships inside the plugin APK (see {@link BundledDatabase}), or
 * lives on the device at {@code atak/tools/parcels/<file>}, where it can be copied by USB or a
 * data package and updated without rebuilding the plugin. A bundled plugin ignores the latter, so
 * every device with the same plugin version has the same parcels.
 *
 * Table layout (schema 1): see tools/import_parcels.py.
 */
public class SqliteParcelSource implements ParcelSource {

    private static final String TAG = "SqliteParcelSource";
    public static final String DIR = "tools/parcels";
    private static final int SEARCH_FETCH = 1000;

    private final RegionConfig cfg;
    private final ParcelFactory factory;
    private final BundledDatabase bundled;       // null when the file is not in the APK
    private SQLiteDatabase db;
    private double maxDx = 0.05, maxDy = 0.05;   // largest half-extent of any parcel
    private String importedAt;
    private String bundleError;                  // why the bundled file could not be installed

    public SqliteParcelSource(Context pluginContext, RegionConfig cfg) {
        this.cfg = cfg;
        this.factory = new ParcelFactory(cfg);
        bundled = cfg.sqliteBundled ? new BundledDatabase(pluginContext, cfg.sqliteFile) : null;
    }

    @Override
    public synchronized void init() {
        if (db != null) return;
        File f;
        if (bundled != null) {
            if (bundleError != null) return;   // don't repeat a failed copy on every request
            try {
                f = bundled.install();
            } catch (InterruptedIOException e) {
                Log.d(TAG, "stopped while installing the bundled parcels");
                return;
            } catch (Exception e) {
                Log.e(TAG, "cannot install the bundled parcels", e);
                bundleError = e.getMessage();
                return;
            }
        } else {
            f = FileSystemUtils.getItem(DIR + "/" + cfg.sqliteFile);
        }
        if (f == null || !f.isFile()) {
            Log.d(TAG, "no local parcel file at " + f);
            return;
        }
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            maxDx = metaDouble("max_half_dx", maxDx);
            maxDy = metaDouble("max_half_dy", maxDy);
            importedAt = meta("imported_at");
            Log.d(TAG, "opened " + f + " imported " + importedAt);
        } catch (Exception e) {
            Log.e(TAG, "cannot open " + f, e);
            if (db != null) db.close();
            db = null;
            if (bundled != null) bundleError = "The parcel data cannot be opened.";
        }
    }

    @Override
    public synchronized boolean isAvailable() {
        return db != null;
    }

    @Override
    public String describe() {
        return importedAt != null ? "offline file, " + importedAt : "offline file";
    }

    @Override
    public synchronized Result fetchInExtent(double north, double south, double east, double west)
            throws Exception {
        requireDb();
        String where = "cx BETWEEN ? AND ? AND cy BETWEEN ? AND ?"
                + " AND maxx >= ? AND minx <= ? AND maxy >= ? AND miny <= ?";
        String[] args = {
                d(west - maxDx), d(east + maxDx), d(south - maxDy), d(north + maxDy),
                d(west), d(east), d(south), d(north)};
        // No row cap: the offline file returns every parcel in view (the live source pages
        // by maxRecords instead). Never truncated, so no separate COUNT(*) is needed.
        List<ParcelRecord> out = rows("SELECT attrs, rings FROM parcels WHERE " + where, args);
        return new Result(out, out.size());
    }

    @Override
    public synchronized List<ParcelRecord> search(String q) throws Exception {
        requireDb();
        String needle = q.trim();
        if (needle.isEmpty()) return new ArrayList<>();
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        List<ParcelRecord> hits = rows("SELECT attrs, rings FROM parcels WHERE search LIKE ? ESCAPE '\\'"
                + " LIMIT " + SEARCH_FETCH, new String[]{like});
        return SearchRanker.rank(hits, q, SEARCH_LIMIT);
    }

    @Override
    public synchronized ParcelRecord fetchById(String id, String zone) throws Exception {
        requireDb();
        if (id == null) return null;
        List<ParcelRecord> r;
        if (zone != null && !zone.isEmpty()) {
            r = rows("SELECT attrs, rings FROM parcels WHERE pid = ? AND zone = ? LIMIT 1",
                    new String[]{id.trim(), zone});
        } else {
            r = rows("SELECT attrs, rings FROM parcels WHERE pid = ? LIMIT 1",
                    new String[]{id.trim()});
        }
        return r.isEmpty() ? null : r.get(0);
    }

    @Override
    public synchronized void close() {
        bundleError = null;   // try again on the next start
        if (db != null) {
            db.close();
            db = null;
        }
    }

    private List<ParcelRecord> rows(String sql, String[] args) {
        List<ParcelRecord> out = new ArrayList<>();
        Cursor c = db.rawQuery(sql, args);
        try {
            while (c.moveToNext()) {
                try {
                    ParcelRecord p = factory.build(new JSONObject(c.getString(0)),
                            new JSONArray(c.getString(1)));
                    if (p != null) out.add(p);
                } catch (Exception e) {
                    Log.d(TAG, "bad row: " + e.getMessage());
                }
            }
        } finally {
            c.close();
        }
        return out;
    }

    private void requireDb() throws Exception {
        if (db == null && bundled != null) throw new Exception(
                bundleError != null ? bundleError : "The parcel data is not ready.");
        if (db == null) throw new Exception("No offline parcel file. Copy " + cfg.sqliteFile
                + " to atak/" + DIR + "/ on this device.");
    }

    private String meta(String key) {
        Cursor c = db.rawQuery("SELECT value FROM meta WHERE key = ?", new String[]{key});
        try {
            return c.moveToFirst() ? c.getString(0) : null;
        } finally {
            c.close();
        }
    }

    private double metaDouble(String key, double def) {
        try {
            String v = meta(key);
            return v != null ? Double.parseDouble(v) : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static String d(double v) {
        return Double.toString(v);
    }
}
