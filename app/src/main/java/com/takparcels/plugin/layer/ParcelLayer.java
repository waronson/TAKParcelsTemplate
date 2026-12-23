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
 * All state is touched on the UI thread only. Finding the area on screen and querying it run on
 * background threads, and a result is dropped if the layer was switched off, zoomed out or moved
 * on in the meantime.
 */
public class ParcelLayer {

    /** Told when {@link #status()} or {@link #threshold()} changes. Called on the UI thread. */
    public interface Listener {
        void onLayerChanged();
    }

    private static final String TAG = "ParcelLayer";

    private static final String KEY_VISIBLE = "layer_visible";
    private static final String KEY_THRESHOLD = "layer_min_scale";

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

    private final MapView mapView;
    private final RegionConfig cfg;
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
    private int threshold;              // scale denominator: 10000 means 1:10,000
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
        threshold = RegionConfig.clampScale(prefs.getInt(KEY_THRESHOLD, cfg.layerMinScale));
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
        applyLabelScale();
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

    /** Scale denominator past which parcels show, e.g. 10000 for 1:10,000. */
    public int threshold() {
        return threshold;
    }

    /** True when this device overrides the region's default threshold. */
    public boolean hasCustomThreshold() {
        return prefs.contains(KEY_THRESHOLD);
    }

    /**
     * Makes the current zoom the threshold.
     *
     * @return false when the map is zoomed out too far for that (nothing changes)
     */
    public boolean useCurrentZoom() {
        double scale = mapView.getMapScale();
        if (!(scale > 0)) return false;
        // Round up, so parcels show at exactly this zoom.
        double denominator = Math.ceil(1 / scale / 100) * 100;
        if (denominator > RegionConfig.MAX_LAYER_SCALE) return false;
        setThreshold(RegionConfig.clampScale((int) denominator), true);
        return true;
    }

    /** Goes back to the region's default threshold. */
    public void resetThreshold() {
        setThreshold(cfg.layerMinScale, false);
    }

    private void setThreshold(int value, boolean custom) {
        if (custom) prefs.edit().putInt(KEY_THRESHOLD, value).apply();
        else prefs.edit().remove(KEY_THRESHOLD).apply();
        threshold = value;
        applyLabelScale();
        refresh();
        listener.onLayerChanged();
    }

    /** Owner names need more room than outlines, so they show at half the threshold (1:5,000). */
    private void applyLabelScale() {
        overlay.setLabelResolution(mapView.getMapResolution(2.0 / threshold));
    }

    // ---- zoom --------------------------------------------------------------------------------

    /** True when zoomed in far enough. False too while ATAK has no scale yet (NaN). */
    public boolean isZoomedIn() {
        return mapView.getMapScale() >= 1.0 / threshold;
    }

    /** Map scale just inside the threshold, for "zoom to parcel". */
    public double visibleScale() {
        return 1.0 / (threshold * ZOOM_MARGIN);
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
            return;
        }
        if (!isZoomedIn()) {
            unload();
            setStatus("Zoom in past " + formatScale(threshold) + " to see parcels.");
            return;
        }
        if (!sourceReady) {
            setStatus("Preparing parcel data…");
            return;
        }
        final int w = mapView.getWidth(), h = mapView.getHeight();
        final double resolution = mapView.getMapResolution();
        final int search = ++locating;
        // Each corner is a ray cast against the terrain, too slow for the UI thread.
        locator.execute(() -> {
            final Extent view = currentView(w, h, resolution);
            main.post(() -> {
                if (search == locating) loadFor(view);
            });
        });
    }

    /** Loads the parcels for this view, unless they are there or on their way. */
    private void loadFor(final Extent view) {
        if (view == null) {
            setStatus("Loading parcels…");
            return;
        }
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
        applyLabelScale();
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

    /**
     * The area on screen, limited in reach when the map is tilted; null if not known yet.
     * Background thread.
     */
    private Extent currentView(int w, int h, double resolution) {
        if (w <= 0 || h <= 0 || !(resolution > 0)) return null;
        double[] center = ground(w / 2f, h / 2f);
        if (center == null) return null;
        double[][] corners = {ground(0, 0), ground(w, 0), ground(w, h), ground(0, h)};
        return Extent.ofView(center[0], center[1], corners,
                REACH * resolution * Math.hypot(w, h) / 2);
    }

    /** {lat, lng} of the ground at a screen position, or null when that is sky. */
    private double[] ground(float x, float y) {
        GeoPointMetaData m = mapView.inverse(new PointF(x, y), AtakMapView.InverseMode.RayCast);
        GeoPoint p = m != null ? m.get() : null;
        return p != null && p.isValid() ? new double[]{p.getLatitude(), p.getLongitude()} : null;
    }
}
