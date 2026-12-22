package com.takparcels.plugin.data;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.util.Log;

import com.atakmap.android.maps.MapView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;

/**
 * The parcel database shipped inside the plugin APK ({@code source.sqlite.bundled} in
 * region.json), as {@code assets/parcels/<file>}.
 *
 * Android cannot open a database inside an APK, so it is copied once to ATAK's private storage.
 * The copy is named after the installed APK, so any plugin update replaces it.
 */
final class BundledDatabase {

    private static final String TAG = "BundledDatabase";
    static final String ASSET_DIR = "parcels";
    /** Room to leave on the device beyond the database itself. */
    private static final long SPARE_BYTES = 20L * 1024 * 1024;

    private final Context pluginContext;
    private final String fileName;

    BundledDatabase(Context pluginContext, String fileName) {
        this.pluginContext = pluginContext;
        this.fileName = fileName;
    }

    /**
     * Returns the installed copy, making it first if needed. That takes a while for a big
     * database, so call this on a background thread.
     *
     * @throws InterruptedIOException when the thread is interrupted (the plugin is stopping);
     *         the copy starts over next time
     * @throws IOException with a message fit for the user when the copy cannot be made
     */
    File install() throws IOException {
        // The plugin runs inside ATAK's process, so only ATAK's own folders are writable.
        MapView mapView = MapView.getMapView();
        if (mapView == null) throw new IOException("ATAK is not ready.");
        File dir = new File(mapView.getContext().getNoBackupFilesDir(),
                "takparcels/" + pluginContext.getPackageName());
        File db = new File(dir, installedApk() + ".sqlite");
        if (db.isFile()) return db;

        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        // Older versions and unfinished copies. Removed first: there may not be room for two.
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                if (!f.delete()) Log.w(TAG, "cannot delete " + f);
            }
        }

        long start = System.currentTimeMillis();
        File tmp = new File(dir, "copy.tmp");
        boolean done = false;
        try {
            copyTo(tmp);
            checkComplete(tmp);
            // The final name appears only once the copy is whole.
            if (!tmp.renameTo(db)) throw new IOException("Cannot rename " + tmp);
            done = true;
        } finally {
            if (!done && tmp.exists() && !tmp.delete()) Log.w(TAG, "cannot delete " + tmp);
        }
        Log.d(TAG, "installed " + db + ", " + db.length() + " bytes in "
                + (System.currentTimeMillis() - start) + " ms");
        return db;
    }

    /** Changes whenever the plugin is installed or updated. */
    private String installedApk() throws IOException {
        try {
            PackageInfo p = pluginContext.getPackageManager()
                    .getPackageInfo(pluginContext.getPackageName(), 0);
            return p.versionCode + "-" + p.lastUpdateTime;
        } catch (Exception e) {
            throw new IOException("Cannot read the plugin's version", e);
        }
    }

    private void copyTo(File tmp) throws IOException {
        try (InputStream in = pluginContext.getAssets().open(ASSET_DIR + "/" + fileName,
                AssetManager.ACCESS_STREAMING)) {
            long size = in.available();   // for an asset: everything left to read, uncompressed
            if (tmp.getParentFile().getUsableSpace() < size + SPARE_BYTES) {
                throw new IOException("Not enough storage. Free up "
                        + (size + SPARE_BYTES) / 1_000_000 + " MB, then restart ATAK.");
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    // onStop() interrupts this thread, then waits for it on the UI thread.
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
        }
    }

    /** Compares the file's length with the one in its SQLite header. */
    private static void checkComplete(File f) throws IOException {
        byte[] magic = new byte[16];
        long pageSize, pages;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            if (r.length() < 100) throw new IOException("The parcel data in the plugin is damaged.");
            r.readFully(magic);
            pageSize = r.readUnsignedShort();
            if (pageSize == 1) pageSize = 65536;
            r.seek(28);
            pages = r.readInt() & 0xFFFFFFFFL;
        }
        if (!new String(magic, "US-ASCII").startsWith("SQLite format 3")
                || pageSize * pages != f.length()) {
            throw new IOException("The parcel data in the plugin is damaged.");
        }
    }
}
