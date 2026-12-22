package com.takparcels.plugin.overlay;

import android.util.Log;

import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.maps.Marker;
import com.atakmap.android.maps.Polyline;
import com.atakmap.coremap.maps.coords.GeoPoint;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.data.ParcelFactory;
import com.takparcels.plugin.model.ParcelRecord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Draws parcels on the ATAK map: an outline plus a tappable center dot labeled with the owner.
 *
 * There are two independent parts. The parcel layer ({@link #setParcels}) follows the map view.
 * The selected parcel ({@link #select}) is highlighted and stays drawn even when the layer is
 * off or zoomed out.
 *
 * Map changes run through postOnActive, i.e. on the UI thread and only while ATAK is in the
 * foreground. Only parcels that enter or leave are touched, in small batches, so panning neither
 * flickers nor blocks the UI.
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

    /** Parcels added per UI-thread turn. */
    private static final int BATCH = 150;

    /** One parcel on the map. */
    private static final class Drawn {
        final ParcelRecord parcel;
        final List<MapItem> items = new ArrayList<>(2);
        Marker dot;

        Drawn(ParcelRecord parcel) {
            this.parcel = parcel;
        }
    }

    private final MapView mapView;
    private final RegionConfig cfg;
    private final MapGroup layerGroup;
    private final MapGroup selectedGroup;

    /** What the layer should show, by {@link ParcelRecord#mapKey()}. */
    private Map<String, ParcelRecord> wanted = new LinkedHashMap<>();
    /** What the layer shows now. */
    private final Map<String, Drawn> drawn = new HashMap<>();
    private ParcelRecord selected;
    private Drawn selectedDrawn;
    private double labelResolution = Marker.DEFAULT_MAX_LABEL_RENDER_RESOLUTION;
    private boolean syncQueued;
    private boolean disposed;

    public ParcelMapOverlay(MapView mapView, RegionConfig cfg) {
        this.mapView = mapView;
        this.cfg = cfg;
        layerGroup = group(cfg.shortName + " Parcels");
        selectedGroup = group(cfg.shortName + " Selected Parcel");
    }

    private MapGroup group(String name) {
        MapGroup root = mapView.getRootGroup();
        MapGroup g = root.findMapGroup(name);
        if (g == null) g = root.addGroup(name);
        // Overlay Manager has one row for the whole layer; don't list its parcels as objects.
        g.setMetaBoolean("addToObjList", false);
        return g;
    }

    // ---- parcel layer (UI thread) ------------------------------------------------------------

    /** Shows exactly these parcels in the layer. */
    public void setParcels(List<ParcelRecord> parcels) {
        Map<String, ParcelRecord> next = new LinkedHashMap<>();
        for (ParcelRecord p : parcels) next.put(p.mapKey(), p);
        wanted = next;
        queueSync();
    }

    public void clearParcels() {
        if (wanted.isEmpty() && drawn.isEmpty()) return;
        wanted = new LinkedHashMap<>();
        queueSync();
    }

    /** Owner names show when the map is closer than this many meters per pixel. */
    public void setLabelResolution(double metersPerPixel) {
        if (!(metersPerPixel > 0) || metersPerPixel == labelResolution) return;
        labelResolution = metersPerPixel;
        for (Drawn d : drawn.values()) {
            if (d.dot != null) d.dot.setMetaDouble("maxLabelRenderResolution", metersPerPixel);
        }
    }

    private void queueSync() {
        if (syncQueued || disposed) return;
        syncQueued = true;
        mapView.postOnActive(() -> {
            syncQueued = false;
            sync();
        });
    }

    /** Moves the map one step closer to {@link #wanted}, and queues the next step if needed. */
    private void sync() {
        if (disposed) return;
        // The selected parcel has its own items, so the layer leaves it out.
        String skip = selected != null ? selected.mapKey() : null;
        for (Iterator<Map.Entry<String, Drawn>> it = drawn.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Drawn> e = it.next();
            if (!wanted.containsKey(e.getKey()) || e.getKey().equals(skip)) {
                remove(layerGroup, e.getValue());
                it.remove();
            }
        }
        int added = 0;
        for (Map.Entry<String, ParcelRecord> e : wanted.entrySet()) {
            if (drawn.containsKey(e.getKey()) || e.getKey().equals(skip)) continue;
            if (added++ == BATCH) {
                queueSync();
                return;
            }
            drawn.put(e.getKey(), draw(layerGroup, e.getValue(), e.getKey(), false));
        }
    }

    // ---- selected parcel (UI thread) ---------------------------------------------------------

    /** Highlights this parcel, replacing any earlier selection. Null clears it. */
    public void select(ParcelRecord p) {
        if (p == selected) return;
        selected = p;
        mapView.postOnActive(() -> {
            if (disposed || p != selected) return;   // replaced by a later selection
            if (selectedDrawn != null) remove(selectedGroup, selectedDrawn);
            selectedDrawn = p != null ? draw(selectedGroup, p, p.mapKey(), true) : null;
        });
        queueSync();   // the layer takes back the old selection and drops the new one
    }

    public boolean hasSelection() {
        return selected != null;
    }

    // ---- map items ---------------------------------------------------------------------------

    private Drawn draw(MapGroup group, ParcelRecord p, String key, boolean highlight) {
        Drawn d = new Drawn(p);
        List<double[]> ring = p.getRing();
        if (ring == null || ring.size() < 3) return d;
        String prefix = highlight ? SELECTED_PREFIX : "";
        String remarks = buildRemarks(cfg, p);

        // --- boundary outline ---
        List<double[]> closed = new ArrayList<>(ring);
        double[] first = closed.get(0);
        double[] last = closed.get(closed.size() - 1);
        if (first[0] != last[0] || first[1] != last[1]) {
            closed.add(new double[]{first[0], first[1]});
        }
        GeoPoint[] pts = new GeoPoint[closed.size()];
        for (int i = 0; i < closed.size(); i++) {
            pts[i] = new GeoPoint(closed.get(i)[0], closed.get(i)[1]);
        }
        Polyline line = new Polyline(prefix + LINE_PREFIX + key);
        line.setPoints(pts);
        // Filled + closed so a tap ANYWHERE inside the parcel hit-tests to this shape, not just
        // its boundary line.
        line.setStyle(Polyline.STYLE_STROKE_MASK | Polyline.STYLE_CLOSED_MASK
                | Polyline.STYLE_FILLED_MASK);
        line.setStrokeColor(highlight ? SELECTED_COLOR : LINE_COLOR);
        line.setStrokeWeight(highlight ? SELECTED_WEIGHT : LINE_WEIGHT);
        line.setFillColor(highlight ? SELECTED_FILL : HIT_FILL);
        line.setMetaString("callsign", parcelCallsign(p));
        line.setMetaString("remarks", remarks);
        add(group, d, line);

        // --- center dot (tappable), labeled with the owner name ---
        double[] c = p.getCentroid();
        if (c != null) {
            Marker dot = new Marker(new GeoPoint(c[0], c[1]), prefix + DOT_PREFIX + key);
            dot.setType("b-m-p-s-m");   // generic spot marker
            dot.setMetaString("callsign", ownerLabel(p));
            dot.setTitle(ownerLabel(p));
            dot.setMetaString("how", "m-g");
            dot.setMetaString("remarks", remarks);
            dot.setMetaInteger("color", DOT_COLOR);
            if (highlight) {
                dot.setTextRenderFlag(Marker.TEXT_STATE_ALWAYS_SHOW);
            } else {
                dot.setTextRenderFlag(Marker.TEXT_STATE_DEFAULT);
                dot.setMetaDouble("maxLabelRenderResolution", labelResolution);
            }
            add(group, d, dot);
            d.dot = dot;
        }
        return d;
    }

    private static void add(MapGroup group, Drawn d, MapItem item) {
        item.setMetaBoolean("movable", false);
        item.setMetaBoolean("editable", false);
        item.setMetaBoolean("removable", true);
        item.setMetaBoolean("addToObjList", false);
        group.addItem(item);
        d.items.add(item);
    }

    private static void remove(MapGroup group, Drawn d) {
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
        for (MapGroup g : new MapGroup[]{layerGroup, selectedGroup}) {
            g.clearItems();
            MapGroup parent = g.getParentGroup();
            if (parent != null) parent.removeGroup(g);
        }
        drawn.clear();
        wanted.clear();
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
