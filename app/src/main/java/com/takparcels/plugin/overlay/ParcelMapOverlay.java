package com.takparcels.plugin.overlay;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapTextFormat;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.maps.Marker;
import com.atakmap.android.maps.Polyline;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.atakmap.map.layer.opengl.GLLayerFactory;
import com.atakmap.map.opengl.GLMapSurface;
import com.atakmap.map.opengl.GLMapView;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.data.ParcelFactory;
import com.takparcels.plugin.model.ParcelRecord;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Draws parcels on the ATAK map: an outline plus a tappable center dot labeled with the owner.
 *
 * There are two independent parts. The parcel layer ({@link #setParcels}) follows the map view.
 * The selected parcel ({@link #select}) is highlighted and stays drawn even when the layer is
 * off or zoomed out.
 *
 * Everything that can be prepared is prepared on a worker thread. The UI thread only adds and
 * removes finished map items (through postOnActive, i.e. while ATAK is in the foreground), and
 * only for a few milliseconds per frame, so the map keeps moving smoothly under the finger.
 *
 * The owner names ({@link OwnerLabels}) and the parts of outlines that are behind 3D buildings
 * ({@link HiddenOutlines}) are drawn separately, because buildings cover ordinary map items.
 */
public class ParcelMapOverlay {

    private static final String TAG = "ParcelMapOverlay";
    private static final String DOT_PREFIX = "takparcels-dot-";
    private static final String LINE_PREFIX = "takparcels-line-";
    private static final String SELECTED_PREFIX = "takparcels-selected-";

    private static final int LINE_COLOR = 0xFFFFEB3B;  // bright yellow boundary
    private static final int DOT_COLOR = 0xFFFFC107;   // amber center dot

    private static final int SELECTED_COLOR = 0xFF00E5FF;  // cyan highlight for selected parcel
    private static final double LINE_WEIGHT = 2.0d;
    private static final double SELECTED_WEIGHT = 5.0d;

    // Near-invisible interior fill so a tap inside the parcel registers a hit, while the map
    // still reads as outline-only (alpha 0x03 ≈ 1%). The selected parcel gets a faint cyan tint.
    private static final int HIT_FILL = 0x03FFFFFF;
    private static final int SELECTED_FILL = 0x3300E5FF;

    /** Time the UI thread spends on map items at once, and the pause before it continues. */
    private static final long SLICE_NANOS = 4_000_000;
    private static final long PAUSE_MS = 16;

    /** Ignore terrain updates that move the outlines by less than this. */
    private static final double TERRAIN_STEP_METERS = 0.5;

    /** One parcel with its map items. */
    private static final class Drawn {
        final ParcelRecord parcel;
        final List<MapItem> items = new ArrayList<>(2);
        Marker dot;
        OwnerLabels.Label label;
        boolean removed;   // was on the map before; ATAK items are not put back

        Drawn(ParcelRecord parcel) {
            this.parcel = parcel;
        }
    }

    private final MapView mapView;
    private final RegionConfig cfg;
    private final MapGroup layerGroup;
    private final MapGroup selectedGroup;
    private final HiddenOutlines hiddenOutlines;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    // UI thread only
    /** What the layer should show, by {@link ParcelRecord#mapKey()}. */
    private Map<String, Drawn> wanted = Collections.emptyMap();
    /** What the layer shows now. */
    private final Map<String, Drawn> drawn = new HashMap<>();
    private final Deque<String> toAdd = new ArrayDeque<>();
    private final Deque<String> toRemove = new ArrayDeque<>();
    private ParcelRecord selected;
    private Drawn selectedDrawn;
    private boolean filled;         // false when the layer was last told to be empty
    private boolean sliceQueued;

    // Shared
    private volatile int generation;   // bumped to make parcels in preparation stale
    private volatile double labelResolution = Marker.DEFAULT_MAX_LABEL_RENDER_RESOLUTION;
    private volatile boolean disposed;
    private GLMapView glMap;           // null: not ready, so markers show the names themselves

    // Worker thread only
    private Map<String, Drawn> prepared = Collections.emptyMap();
    private Drawn preparedSelection;
    private OwnerLabels labels;
    private double[] layerSegments = new double[0];
    private double[] selectedSegments = new double[0];

    public ParcelMapOverlay(MapView mapView, RegionConfig cfg) {
        this.mapView = mapView;
        this.cfg = cfg;
        layerGroup = group(cfg.shortName + " Parcels");
        selectedGroup = group(cfg.shortName + " Selected Parcel");
        hiddenOutlines = new HiddenOutlines(cfg.shortName + " Parcels behind buildings",
                () -> onWorker(this::followTerrain));
        GLLayerFactory.register(HiddenOutlines.SPI);
        // First among the points: after the buildings, before ATAK's icons.
        mapView.addLayer(MapView.RenderStack.POINT_OVERLAYS, 0, hiddenOutlines);
    }

    private MapGroup group(String name) {
        MapGroup root = mapView.getRootGroup();
        MapGroup g = root.findMapGroup(name);
        if (g == null) g = root.addGroup(name);
        // Overlay Manager has one row for the whole layer; don't list its parcels as objects.
        g.setMetaBoolean("addToObjList", false);
        return g;
    }

    private void onWorker(Runnable task) {
        try {
            worker.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    Log.e(TAG, "could not prepare parcels", e);
                }
            });
        } catch (RejectedExecutionException e) {
            Log.d(TAG, "overlay is gone, task dropped");
        }
    }

    private synchronized GLMapView glMap() {
        if (glMap == null) {
            GLMapSurface surface = mapView.getGLSurface();
            glMap = surface != null ? surface.getGLMapView() : null;
        }
        return glMap;
    }

    // ---- parcel layer (UI thread) ------------------------------------------------------------

    /** Shows exactly these parcels in the layer. */
    public void setParcels(List<ParcelRecord> parcels) {
        filled = true;
        final int gen = ++generation;
        onWorker(() -> prepare(gen, parcels));
    }

    public void clearParcels() {
        if (!filled) return;
        filled = false;
        generation++;
        wanted = Collections.emptyMap();
        plan();
        onWorker(() -> {
            prepared = Collections.emptyMap();
            refreshLabels();
            refreshOutlines();
        });
    }

    /** Owner names show when the map is closer than this many meters per pixel. */
    public void setLabelResolution(double metersPerPixel) {
        if (!(metersPerPixel > 0) || metersPerPixel == labelResolution) return;
        labelResolution = metersPerPixel;
        onWorker(this::refreshLabels);
        for (Drawn d : drawn.values()) {
            if (d.dot != null && d.label == null) {
                d.dot.setMetaDouble("maxLabelRenderResolution", metersPerPixel);
            }
        }
    }

    /** Works out what to add and remove, and starts doing it. */
    private void plan() {
        // The selected parcel has its own items, so the layer leaves it out.
        String skip = selected != null ? selected.mapKey() : null;
        toAdd.clear();
        toRemove.clear();
        for (String key : wanted.keySet()) {
            if (!drawn.containsKey(key) && !key.equals(skip)) toAdd.add(key);
        }
        for (String key : drawn.keySet()) {
            if (!wanted.containsKey(key) || key.equals(skip)) toRemove.add(key);
        }
        queueSlice(0);
    }

    private void queueSlice(long delay) {
        if (sliceQueued || disposed || (toAdd.isEmpty() && toRemove.isEmpty())) return;
        sliceQueued = true;
        Runnable slice = () -> mapView.postOnActive(() -> {
            sliceQueued = false;
            slice();
        });
        if (delay > 0) main.postDelayed(slice, delay);
        else slice.run();
    }

    /** Adds and removes map items until the time is up, then continues after a pause. */
    private void slice() {
        if (disposed) return;
        long start = System.nanoTime();
        do {
            String key;
            if ((key = toAdd.poll()) != null) {
                Drawn d = wanted.get(key);
                if (d.removed) d = build(d.parcel, key, false);
                addTo(layerGroup, d);
                drawn.put(key, d);
            } else if ((key = toRemove.poll()) != null) {
                removeFrom(layerGroup, drawn.remove(key));
            } else {
                return;
            }
        } while (System.nanoTime() - start < SLICE_NANOS);
        queueSlice(PAUSE_MS);
    }

    // ---- selected parcel (UI thread) ---------------------------------------------------------

    /** Highlights this parcel, replacing any earlier selection. Null clears it. */
    public void select(ParcelRecord p) {
        if (p == selected) return;
        selected = p;
        final Drawn next = p != null ? build(p, p.mapKey(), true) : null;
        mapView.postOnActive(() -> {
            if (disposed || p != selected) return;   // replaced by a later selection
            if (selectedDrawn != null) removeFrom(selectedGroup, selectedDrawn);
            selectedDrawn = next;
            if (next != null) addTo(selectedGroup, next);
        });
        plan();   // the layer takes back the old selection and drops the new one
        onWorker(() -> {
            preparedSelection = next;
            refreshLabels();
            refreshOutlines();
        });
    }

    public boolean hasSelection() {
        return selected != null;
    }

    // ---- preparation (worker thread) ---------------------------------------------------------

    private void prepare(final int gen, List<ParcelRecord> parcels) {
        final Map<String, Drawn> next = new LinkedHashMap<>();
        for (ParcelRecord p : parcels) {
            if (gen != generation) return;   // the map has moved on
            String key = p.mapKey();
            Drawn d = prepared.get(key);
            next.put(key, d != null ? d : build(p, key, false));
        }
        prepared = next;
        main.post(() -> {
            if (gen != generation || disposed) return;
            wanted = next;
            plan();
        });
        refreshLabels();
        refreshOutlines();
    }

    private String preparedSelectionKey() {
        return preparedSelection != null ? preparedSelection.parcel.mapKey() : null;
    }

    private void refreshLabels() {
        GLMapView gl = glMap();
        if (gl == null || disposed) return;
        if (labels == null) labels = new OwnerLabels(gl.getLabelManager());
        String skip = preparedSelectionKey();
        Map<String, OwnerLabels.Label> show = new HashMap<>();
        for (Map.Entry<String, Drawn> e : prepared.entrySet()) {
            OwnerLabels.Label l = e.getValue().label;
            if (l != null && !e.getKey().equals(skip)) show.put(e.getKey(), l);
        }
        if (skip != null && preparedSelection.label != null) {
            show.put(SELECTED_PREFIX + skip, preparedSelection.label);
        }
        labels.show(show, labelResolution);
        gl.requestRefresh();
    }

    private void refreshOutlines() {
        if (glMap() == null || disposed) return;
        String skip = preparedSelectionKey();
        List<List<double[]>> rings = new ArrayList<>(prepared.size());
        for (Map.Entry<String, Drawn> e : prepared.entrySet()) {
            if (!e.getKey().equals(skip)) rings.add(e.getValue().parcel.getRing());
        }
        layerSegments = OutlineGeometry.segments(rings);
        selectedSegments = skip == null ? new double[0] : OutlineGeometry.segments(
                Collections.singletonList(preparedSelection.parcel.getRing()));
        drapeOutlines(true);
    }

    /** The terrain on screen changed, for example because more detail was loaded. */
    private void followTerrain() {
        if (glMap() != null && !disposed) drapeOutlines(false);
    }

    private void drapeOutlines(boolean always) {
        GLMapView gl = glMap();
        int terrain = gl.getTerrainVersion();
        double change = Math.max(OutlineGeometry.drape(layerSegments, gl::getTerrainMeshElevation),
                OutlineGeometry.drape(selectedSegments, gl::getTerrainMeshElevation));
        if (!always && change < TERRAIN_STEP_METERS) {
            hiddenOutlines.terrainChecked(terrain);
            return;
        }
        List<HiddenOutlines.Chunk> chunks = new ArrayList<>();
        HiddenOutlines.addChunks(chunks, layerSegments, LINE_COLOR, LINE_WEIGHT);
        HiddenOutlines.addChunks(chunks, selectedSegments, SELECTED_COLOR, SELECTED_WEIGHT);
        hiddenOutlines.show(chunks, terrain);
        gl.requestRefresh();
    }

    // ---- map items ---------------------------------------------------------------------------

    /** Makes a parcel's map items without adding them to the map. Any thread. */
    private Drawn build(ParcelRecord p, String key, boolean highlight) {
        Drawn d = new Drawn(p);
        List<double[]> ring = p.getRing();
        if (ring == null || ring.size() < 3) return d;
        String prefix = highlight ? SELECTED_PREFIX : "";
        String lineUid = prefix + LINE_PREFIX + key;
        String name = ownerLabel(p);
        // Only the selected parcel is ever opened, so only it needs the full text.
        String remarks = highlight ? buildRemarks(cfg, p) : null;

        // --- boundary outline ---
        double[] first = ring.get(0);
        double[] last = ring.get(ring.size() - 1);
        boolean open = first[0] != last[0] || first[1] != last[1];
        GeoPoint[] pts = new GeoPoint[ring.size() + (open ? 1 : 0)];
        for (int i = 0; i < pts.length; i++) {
            double[] c = ring.get(i % ring.size());
            pts[i] = new GeoPoint(c[0], c[1]);
        }
        Polyline line = new Polyline(lineUid);
        line.setPoints(pts);
        // Filled + closed so a tap ANYWHERE inside the parcel hit-tests to this shape, not just
        // its boundary line.
        line.setStyle(Polyline.STYLE_STROKE_MASK | Polyline.STYLE_CLOSED_MASK
                | Polyline.STYLE_FILLED_MASK);
        line.setStrokeColor(highlight ? SELECTED_COLOR : LINE_COLOR);
        line.setStrokeWeight(highlight ? SELECTED_WEIGHT : LINE_WEIGHT);
        line.setFillColor(highlight ? SELECTED_FILL : HIT_FILL);
        // When a tap hits several items, ATAK lists them by title. Without one, a shape is
        // listed by its uid.
        line.setTitle(name);
        line.setMetaString("callsign", parcelCallsign(p));
        finish(d, line, remarks);

        // --- center dot (tappable), labeled with the owner name ---
        double[] c = p.getCentroid();
        if (c != null) {
            Marker dot = new Marker(new GeoPoint(c[0], c[1]), prefix + DOT_PREFIX + key);
            dot.setType("b-m-p-s-m");   // generic spot marker
            dot.setMetaString("callsign", name);
            dot.setTitle(name);
            dot.setMetaString("how", "m-g");
            // Tells ATAK that both belong together, so that list has one entry per parcel.
            dot.setMetaString("shapeUID", lineUid);
            dot.setMetaInteger("color", DOT_COLOR);
            if (glMap() != null) {
                dot.setTextRenderFlag(Marker.TEXT_STATE_NEVER_SHOW);
                d.label = new OwnerLabels.Label(name, c[0], c[1], highlight,
                        new MapTextFormat(dot.getLabelTypeface(), dot.getLabelTextSize()),
                        dot.getTextColor());
            } else if (highlight) {
                dot.setTextRenderFlag(Marker.TEXT_STATE_ALWAYS_SHOW);
            } else {
                dot.setTextRenderFlag(Marker.TEXT_STATE_DEFAULT);
                dot.setMetaDouble("maxLabelRenderResolution", labelResolution);
            }
            finish(d, dot, remarks);
            d.dot = dot;
        }
        return d;
    }

    private static void finish(Drawn d, MapItem item, String remarks) {
        if (remarks != null) item.setMetaString("remarks", remarks);
        item.setMetaBoolean("movable", false);
        item.setMetaBoolean("editable", false);
        item.setMetaBoolean("removable", true);
        item.setMetaBoolean("addToObjList", false);
        d.items.add(item);
    }

    private static void addTo(MapGroup group, Drawn d) {
        for (MapItem item : d.items) group.addItem(item);
    }

    private static void removeFrom(MapGroup group, Drawn d) {
        d.removed = true;
        for (MapItem item : d.items) group.removeItem(item);
    }

    /** The parcel a map item belongs to, or null if it is not one of ours. */
    public ParcelRecord parcelFor(MapItem item) {
        String uid = item != null ? item.getUID() : null;
        if (uid == null) return null;
        if (uid.startsWith(SELECTED_PREFIX)) {
            return selectedDrawn != null && selectedDrawn.items.contains(item)
                    ? selectedDrawn.parcel : null;
        }
        Drawn d = null;
        if (uid.startsWith(LINE_PREFIX)) d = drawn.get(uid.substring(LINE_PREFIX.length()));
        else if (uid.startsWith(DOT_PREFIX)) d = drawn.get(uid.substring(DOT_PREFIX.length()));
        return d != null && d.items.contains(item) ? d.parcel : null;
    }

    public void dispose() {
        disposed = true;
        generation++;
        main.removeCallbacksAndMessages(null);
        mapView.removeLayer(MapView.RenderStack.POINT_OVERLAYS, hiddenOutlines);
        GLLayerFactory.unregister(HiddenOutlines.SPI);
        onWorker(() -> {
            if (labels != null) labels.clear();
            prepared = Collections.emptyMap();
        });
        worker.shutdown();   // still runs the cleanup above
        for (MapGroup g : new MapGroup[]{layerGroup, selectedGroup}) {
            g.clearItems();
            MapGroup parent = g.getParentGroup();
            if (parent != null) parent.removeGroup(g);
        }
        drawn.clear();
        wanted = Collections.emptyMap();
        toAdd.clear();
        toRemove.clear();
        selected = null;
        selectedDrawn = null;
        Log.d(TAG, "removed parcel overlay");
    }

    // ---- text --------------------------------------------------------------------------------

    /** Short label shown under the dot — owner name (or parcel id fallback). */
    private String ownerLabel(ParcelRecord p) {
        if (p.owner != null && !p.owner.isEmpty()) return p.owner;
        if (p.id != null) return p.id;
        return "Parcel";
    }

    /** "OWNER  [id]" — used for map item titles and shared-marker callsigns. */
    public static String parcelCallsign(ParcelRecord p) {
        StringBuilder sb = new StringBuilder();
        if (p.owner != null) sb.append(p.owner);
        if (p.id != null) {
            if (sb.length() > 0) sb.append("  ");
            sb.append("[").append(p.id).append("]");
        }
        if (sb.length() == 0) sb.append("Parcel");
        return sb.toString();
    }

    /** Full multi-line detail block shown in ATAK's native marker popup (and shared CoT). */
    public static String buildRemarks(RegionConfig cfg, ParcelRecord p) {
        StringBuilder sb = new StringBuilder();
        String line = "──────────────────────────────\n";
        sb.append("⌂ ").append(cfg.name.toUpperCase(Locale.US)).append(" PARCEL\n");
        sb.append(line);
        row(sb, cfg.label("owner"), p.owner);
        row(sb, "Location", p.siteAddress);
        row(sb, "Mailing", p.mailAddress);
        row(sb, "", p.mailCityStateZip);
        sb.append(line);
        row(sb, cfg.label("id"), p.id);
        row(sb, cfg.label("municipality"),
                p.municipality != null ? p.municipality + cfg.municipalitySuffix : null);
        row(sb, cfg.label("acres"), p.acres > 0 ? String.format(Locale.US, "%.2f", p.acres) : null);
        row(sb, cfg.label("landUse"), p.landUseLabel);
        row(sb, cfg.label("school"), p.school);
        for (String[] x : p.extras) row(sb, x[0], x[1]);
        if (p.assessedValue > 0 || p.marketValue > 0) {
            sb.append(line);
            row(sb, cfg.label("assessedValue"),
                    p.assessedValue > 0 ? ParcelFactory.money(p.assessedValue) : null);
            row(sb, cfg.label("marketValue"),
                    p.marketValue > 0 ? ParcelFactory.money(p.marketValue) : null);
        }
        sb.append(line);
        double[] c = p.getCentroid();
        if (c != null) sb.append(String.format(Locale.US, "  ⌖ %.5f, %.5f", c[0], c[1]));
        return sb.toString();
    }

    private static void row(StringBuilder sb, String label, String value) {
        if (value == null || value.isEmpty()) return;
        sb.append("  ");
        if (!label.isEmpty()) sb.append(label).append(": ");
        else sb.append("  ");
        sb.append(value).append("\n");
    }
}
