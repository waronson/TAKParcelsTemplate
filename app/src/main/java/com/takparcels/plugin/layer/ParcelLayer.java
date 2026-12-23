package com.takparcels.plugin.layer;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.atakmap.android.maps.MapView;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.atakmap.coremap.maps.coords.GeoPointMetaData;
import com.atakmap.map.AtakMapView;
import com.atakmap.map.MapSceneModel;
import com.atakmap.map.elevation.ElevationManager;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.data.ParcelSource;
import com.takparcels.plugin.overlay.ParcelMapOverlay;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The parcel map layer. While it is switched on in Overlay Manager and the map is zoomed in past
 * the threshold scale, it keeps the parcels around the current view loaded; otherwise it draws
 * nothing and queries nothing.
 *
 * The zoom is measured from the ground up. ATAK's own map scale is measured from sea level: over
 * high ground it stays small however close the map is, and may never reach the threshold.
 *
 * All state is touched on the UI thread only. Finding the area on screen and querying it run on
 * background threads, and a result is dropped if the layer was switched off, zoomed out or moved
 * on in the meantime.
 */
public class ParcelLayer {

    /** Told when {@link #status()} changes. Called on the UI thread. */
    public interface Listener {
        void onLayerChanged();
    }

    private static final String TAG = "ParcelLayer";

    private static final String KEY_VISIBLE = "layer_visible";

    /** Load once the map has been still for this long... */
    private static final long SETTLE_MS = 300;
    /** ...or at the latest this long after it started moving (e.g. while following a vehicle). */
    private static final long MAX_WAIT_MS = 1500;
    /** Extra area loaded around the view, as a fraction of its size, so small pans are free. */
    private static final double PADDING = 0.15;
    /** Load limit from the view center, as a multiple of the view's half-diagonal. */
    private static final double REACH = 1.5;
    /** Zooming to the threshold exactly could round to just outside it, so go 10% closer. */
    private static final double ZOOM_MARGIN = 0.9;
    /** Owner names need more room than outlines: they show at a third of the scale (1:5,000). */
    private static final double NAMES = 3;

    private final MapView mapView;
    private final RegionConfig cfg;
    private final int threshold;        // scale denominator: 15000 means 1:15,000
    private final ParcelSource source;
    private final ParcelMapOverlay overlay;
    private final Listener listener;
    private final SharedPreferences prefs;
    private final ParcelsMapOverlayRow row;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    // Separate from the loader, so a slow query does not delay noticing that the map moved on.
    private final ExecutorService locator = Executors.newSingleThreadExecutor();

    private boolean started;
    private boolean sourceReady;
    private volatile boolean on;
    private boolean zoomedIn;           // as of the last look at the map
    private String status = "";

    private Extent loaded;              // what is drawn now, or null
    private boolean loadedAll;          // false when the source could not return everything
    private Extent lastView;            // view the drawn parcels were loaded for
    private Extent pending;             // what is being loaded now, or null
    private volatile int generation;    // bumped to make a running or queued load stale
    private int locating;               // bumped to make a running search for the view stale
    private volatile long movingSince;  // 0 when no refresh is scheduled

    // Anonymous classes, not lambdas, for ATAK interfaces: the SDK warns that lambdas can break
    // in obfuscated release builds.
    private final AtakMapView.OnMapMovedListener moveListener =
            new AtakMapView.OnMapMovedListener() {
                @Override
                public void onMapMoved(AtakMapView view, boolean animate) {
                    scheduleRefresh();
                }
            };

    private final Runnable settled = () -> {
        movingSince = 0;
        refresh();
    };

    public ParcelLayer(MapView mapView, RegionConfig cfg, ParcelSource source,
                       ParcelMapOverlay overlay, Drawable icon, Listener listener) {
        this.mapView = mapView;
        this.cfg = cfg;
        this.source = source;
        this.overlay = overlay;
        this.listener = listener;
        prefs = mapView.getContext().getSharedPreferences("takparcels." + cfg.id,
                Context.MODE_PRIVATE);
        on = prefs.getBoolean(KEY_VISIBLE, true);
        threshold = cfg.layerMinScale;
        row = new ParcelsMapOverlayRow("takparcels." + cfg.id, cfg.shortName + " Parcels", icon,
                new ParcelsMapOverlayRow.Toggle() {
                    @Override
                    public boolean isLayerOn() {
                        return on;
                    }

                    @Override
                    public void setLayerOn(final boolean value) {
                        // Overlay Manager may switch several overlays from a worker thread.
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            setOn(value);
                        } else {
                            main.post(() -> setOn(value));
                        }
                    }

                    @Override
                    public String describe() {
                        return "Shown when zoomed in past " + formatScale(threshold);
                    }
                });
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    /** Adds the layer to Overlay Manager. Nothing loads until {@link #onSourceReady()}. */
    public void start() {
        started = true;
        mapView.getMapOverlayManager().addOverlay(row);
        mapView.addOnMapMovedListener(moveListener);
        refresh();
    }

    /** Call when the source has finished its setup. */
    public void onSourceReady() {
        sourceReady = true;
        refresh();
    }

    public void stop() {
        started = false;
        mapView.removeOnMapMovedListener(moveListener);
        mapView.getMapOverlayManager().removeOverlay(row);
        main.removeCallbacksAndMessages(null);
        generation++;
        locating++;
        locator.shutdownNow();
        loader.shutdownNow();
    }

    // ---- settings ----------------------------------------------------------------------------

    public boolean isOn() {
        return on;
    }

    private void setOn(boolean value) {
        if (on == value) return;
        on = value;
        prefs.edit().putBoolean(KEY_VISIBLE, value).apply();
        refresh();
    }

    // ---- zoom --------------------------------------------------------------------------------

    /** True when the map was close enough to show parcels when it last stood still. */
    public boolean isZoomedIn() {
        return zoomedIn;
    }

    /** Goes to this place, just close enough for parcels to show. */
    public void zoomTo(double lat, double lng) {
        double elevation = elevation(lat, lng);
        MapSceneModel scene = mapView.getSceneModel();
        double resolution = resolutionAt(threshold) * ZOOM_MARGIN;
        // ATAK counts the height of the ground as part of the distance to the map.
        if (scene.camera.perspective) {
            resolution += Math.abs(elevation) * pixelAngle(scene);
        }
        mapView.getMapController().panZoomTo(new GeoPoint(lat, lng, elevation),
                mapView.mapResolutionAsMapScale(resolution), true);
    }

    /** Height of the ground in meters; 0 where ATAK has no elevation data and draws it flat. */
    private static double elevation(double lat, double lng) {
        double e = ElevationManager.getElevation(lat, lng, null);
        return Double.isNaN(e) ? 0 : e;
    }

    /** Meters per pixel at 1:denominator on this screen. */
    private double resolutionAt(double denominator) {
        return mapView.getMapResolution(1 / denominator);
    }

    /** Size of a pixel at 1 m from the camera, in meters. */
    private static double pixelAngle(MapSceneModel scene) {
        return 2 * Math.tan(Math.toRadians(scene.camera.fov / 2)) / scene.height;
    }

    /** Meters per pixel on the ground at this place, seen from where the camera is. */
    private static double groundResolution(MapSceneModel scene, GeoPoint ground) {
        if (!scene.camera.perspective) return scene.gsd;
        GeoPoint camera = scene.mapProjection.inverse(scene.camera.location, null);
        double north = (camera.getLatitude() - ground.getLatitude()) * Extent.METERS_PER_DEGREE;
        double east = Math.IEEEremainder(camera.getLongitude() - ground.getLongitude(), 360)
                * Extent.METERS_PER_DEGREE * Math.cos(Math.toRadians(ground.getLatitude()));
        double elevation = ground.getAltitude();
        if (Double.isNaN(elevation)) {
            elevation = elevation(ground.getLatitude(), ground.getLongitude());
        }
        double up = camera.getAltitude() - elevation;
        return Math.sqrt(north * north + east * east + up * up) * pixelAngle(scene);
    }

    public static String formatScale(int denominator) {
        return String.format(Locale.US, "1:%,d", denominator);
    }

    /** One line on what the layer is doing, for the plugin pane. */
    public String status() {
        return status;
    }

    private void setStatus(String s) {
        if (s.equals(status)) return;
        status = s;
        listener.onLayerChanged();
    }

    // ---- loading -----------------------------------------------------------------------------

    /** Called for every frame of a map move, possibly off the UI thread, so it must be cheap. */
    private void scheduleRefresh() {
        long now = SystemClock.uptimeMillis();
        if (movingSince == 0) movingSince = now;
        long wait = Math.min(SETTLE_MS, Math.max(0, movingSince + MAX_WAIT_MS - now));
        main.removeCallbacks(settled);
        main.postDelayed(settled, wait);
    }

    private void refresh() {
        if (!started) return;
        if (!on) {
            unload();
            setStatus("The parcel layer is off. Turn on “" + row.getName()
                    + "” in Overlay Manager to see parcels.");
        }
        final int w = mapView.getWidth(), h = mapView.getHeight();
        final int search = ++locating;
        // Looking up the ground is a ray cast against the terrain, too slow for the UI thread.
        locator.execute(() -> {
            final View view = look(w, h);
            main.post(() -> {
                if (search == locating) show(view);
            });
        });
    }

    /** Shows what belongs in this view. Null when the map is not ready or shows only sky. */
    private void show(View view) {
        zoomedIn = view != null && view.resolution <= resolutionAt(threshold);
        if (!on) return;
        if (!zoomedIn) {
            unload();
            setStatus("Zoom in past " + formatScale(threshold) + " to see parcels.");
            return;
        }
        overlay.showNames(view.resolution <= resolutionAt(threshold / NAMES));
        if (!sourceReady) {
            setStatus("Preparing parcel data…");
            return;
        }
        loadFor(view.extent);
    }

    /** Loads the parcels for this view, unless they are there or on their way. */
    private void loadFor(final Extent view) {
        if (pending != null) {
            if (pending.contains(view)) return;          // already on its way
        } else if (loaded != null && loaded.contains(view)
                && (loadedAll || view.contains(lastView))) {
            // Nothing new to see. (An incomplete load is only worth repeating for a smaller or
            // different view.)
            return;
        }

        final Extent padded = view.pad(PADDING);
        final int gen = ++generation;
        pending = padded;
        setStatus("Loading parcels…");
        loader.execute(() -> load(gen, view, padded));
    }

    /** Background thread. */
    private void load(final int gen, final Extent view, Extent padded) {
        if (gen != generation) return;
        ParcelSource.Result r = null;
        Extent area = padded;
        String error = null;
        try {
            r = fetch(padded);
            // Too many for one request: spend the source's limit on what is actually in view.
            if (r.truncated && gen == generation) {
                area = view;
                r = fetch(view);
            }
        } catch (Exception e) {
            Log.w(TAG, "load failed", e);
            error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
        final ParcelSource.Result result = r;
        final Extent loadedArea = area;
        final String failure = error;
        main.post(() -> {
            // Stale: switched off, zoomed out or panned away. Drawing it anyway would also bring
            // a hidden layer back.
            if (gen != generation || !started) return;
            pending = null;
            if (failure != null) {
                // Keep what is drawn; the next map move tries again.
                loaded = null;
                setStatus("Error loading parcels: " + failure);
            } else {
                show(result, loadedArea, view);
            }
        });
    }

    private ParcelSource.Result fetch(Extent e) throws Exception {
        return source.fetchInExtent(e.north, e.south, e.east, e.west);
    }

    private void show(ParcelSource.Result r, Extent area, Extent view) {
        loaded = area;
        loadedAll = !r.truncated;
        lastView = view;
        overlay.setParcels(r.parcels);
        String from = " · " + source.describe();
        if (r.parcels.isEmpty()) {
            setStatus("No parcels here. Pan to " + cfg.shortName + from);
        } else if (r.truncated) {
            setStatus(String.format(Locale.US,
                    "⚠ Showing %,d of %,d parcels. Zoom in for full coverage%s",
                    r.parcels.size(), r.totalInView, from));
        } else {
            setStatus(String.format(Locale.US, "Showing %,d parcels%s", r.parcels.size(), from));
        }
    }

    private void unload() {
        generation++;
        locating++;
        pending = null;
        loaded = null;
        lastView = null;
        overlay.clearParcels();
    }

    /** What the map shows. */
    private static final class View {
        final double resolution;   // meters per pixel on the ground, at the center
        final Extent extent;       // limited in reach when the map is tilted

        View(double resolution, Extent extent) {
            this.resolution = resolution;
            this.extent = extent;
        }
    }

    /** Null when the map is not ready or its center is sky. Background thread. */
    private View look(int w, int h) {
        if (w <= 0 || h <= 0) return null;
        MapSceneModel scene = mapView.getSceneModel();
        GeoPoint center = ground(w / 2f, h / 2f);
        if (scene == null || center == null) return null;
        double resolution = groundResolution(scene, center);
        if (!(resolution > 0)) return null;
        double[][] corners = {latLng(ground(0, 0)), latLng(ground(w, 0)),
                latLng(ground(w, h)), latLng(ground(0, h))};
        return new View(resolution, Extent.ofView(center.getLatitude(), center.getLongitude(),
                corners, REACH * resolution * Math.hypot(w, h) / 2));
    }

    /** The ground at a screen position, or null when that is sky. */
    private GeoPoint ground(float x, float y) {
        GeoPointMetaData m = mapView.inverse(new PointF(x, y), AtakMapView.InverseMode.RayCast);
        GeoPoint p = m != null ? m.get() : null;
        return p != null && p.isValid() ? p : null;
    }

    private static double[] latLng(GeoPoint p) {
        return p != null ? new double[]{p.getLatitude(), p.getLongitude()} : null;
    }
}
