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
import java.util.List;
import java.util.Locale;

/**
 * Renders parcels on the ATAK map: an outline-only boundary polyline per
 * parcel plus a tappable center dot carrying the owner/tax details.
 *
 * Mirrors the crash-avoidance approach proven in the TAK SafeView NY plugin: clear-and-rebuild
 * is run on the map's active thread (postOnActive) so it serializes with the native geometry
 * renderer, and a cheap signature check skips redundant rebuilds.
 */
public class ParcelMapOverlay {

    private static final String TAG = "ParcelMapOverlay";
    /** UID prefixes used to recognize our map items in tap handling. */
    public static final String UID_PREFIX = "takparcels-dot-";
    public static final String LINE_PREFIX = "takparcels-line-";

    private static final int LINE_COLOR = 0xFFFFEB3B;  // bright yellow boundary
    private static final int DOT_COLOR = 0xFFFFC107;   // amber center dot

    private static final int SELECTED_COLOR = 0xFF00E5FF;  // cyan highlight for selected parcel
    private static final double LINE_WEIGHT = 2.0d;
    private static final double SELECTED_WEIGHT = 5.0d;

    // Near-invisible interior fill so a tap inside the parcel registers a hit, while the map
    // still reads as outline-only (alpha 0x03 ≈ 1%). Selected parcels get a faint cyan tint.
    private static final int HIT_FILL = 0x03FFFFFF;
    private static final int SELECTED_FILL = 0x3300E5FF;

    private final MapView mapView;
    private final RegionConfig cfg;
    private MapGroup parcelGroup;
    private final List<String> activeItemUids = new ArrayList<>();
    // Boundary polyline for each parcel, keyed by its base id (ParcelRecord.key()),
    // so a tapped parcel can be re-styled as "selected" and the previous one reset.
    private final java.util.Map<String, Polyline> linesByKey = new java.util.HashMap<>();
    private String selectedKey = null;
    private String signature = null;

    public ParcelMapOverlay(MapView mapView, RegionConfig cfg) {
        this.mapView = mapView;
        this.cfg = cfg;
        String groupName = cfg.shortName + " Parcels";
        MapGroup root = mapView.getRootGroup();
        parcelGroup = root.findMapGroup(groupName);
        if (parcelGroup == null) {
            parcelGroup = root.addGroup(groupName);
        }
    }

    /** Renders the given parcels, replacing whatever is currently drawn. */
    public void renderParcels(List<ParcelRecord> parcels) {
        if (parcels == null) {
            clearOverlays();
            signature = null;
            return;
        }

        String sig = computeSignature(parcels);
        if (sig.equals(signature) && !activeItemUids.isEmpty()) {
            return;
        }
        signature = sig;

        final List<ParcelRecord> toRender = new ArrayList<>(parcels);
        mapView.postOnActive(new Runnable() {
            @Override
            public void run() {
                clearOverlays();
                for (ParcelRecord p : toRender) {
                    renderParcel(p);
                }
                Log.d(TAG, "Rendered " + activeItemUids.size() + " parcel items");
            }
        });
    }

    private String computeSignature(List<ParcelRecord> parcels) {
        StringBuilder sb = new StringBuilder();
        for (ParcelRecord p : parcels) {
            sb.append(p.key()).append('|');
            double[] c = p.getCentroid();
            if (c != null) {
                sb.append((int) (c[0] * 100000)).append(',').append((int) (c[1] * 100000));
            }
            sb.append(';');
        }
        return sb.toString();
    }

    private void renderParcel(ParcelRecord p) {
        List<double[]> ring = p.getRing();
        if (ring == null || ring.size() < 3) return;

        String base = p.key();

        // --- boundary outline (no fill) ---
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
        String lineUid = LINE_PREFIX + base;
        Polyline line = new Polyline(lineUid);
        line.setPoints(pts);
        // Filled + closed so a tap ANYWHERE inside the parcel hit-tests to this shape (not
        // just the boundary line). The fill is drawn at near-zero alpha so it stays visually
        // "outline only" — invisible shading, but present for touch. When selected we raise
        // the fill alpha slightly to visibly tint the chosen parcel.
        line.setStyle(Polyline.STYLE_STROKE_MASK | Polyline.STYLE_CLOSED_MASK
                | Polyline.STYLE_FILLED_MASK);
        boolean sel = base.equals(selectedKey);
        line.setStrokeColor(sel ? SELECTED_COLOR : LINE_COLOR);
        line.setStrokeWeight(sel ? SELECTED_WEIGHT : LINE_WEIGHT);
        line.setFillColor(sel ? SELECTED_FILL : HIT_FILL);
        line.setMetaString("callsign", parcelCallsign(p));
        line.setMetaString("remarks", buildRemarks(cfg, p));
        line.setMetaBoolean("movable", false);
        line.setMetaBoolean("editable", false);
        line.setMetaBoolean("removable", true);
        parcelGroup.addItem(line);
        activeItemUids.add(lineUid);
        linesByKey.put(base, line);

        // --- center dot marker (tappable), labeled with the owner name ---
        double[] c = p.getCentroid();
        if (c != null) {
            String dotUid = UID_PREFIX + base;
            Marker dot = new Marker(new GeoPoint(c[0], c[1]), dotUid);
            dot.setType("b-m-p-s-m");   // generic spot marker
            dot.setMetaString("callsign", ownerLabel(p));
            dot.setTitle(ownerLabel(p));
            dot.setMetaString("how", "m-g");
            dot.setMetaString("remarks", buildRemarks(cfg, p));
            dot.setMetaBoolean("movable", false);
            dot.setMetaBoolean("editable", false);
            dot.setMetaBoolean("removable", true);
            dot.setMetaInteger("color", DOT_COLOR);
            // Always render the owner-name label next to the dot (not only on tap).
            dot.setMetaString("labels_on", "true");
            dot.setMetaBoolean("labels_on", true);
            dot.setTextRenderFlag(Marker.TEXT_STATE_ALWAYS_SHOW);
            parcelGroup.addItem(dot);
            activeItemUids.add(dotUid);
        }
    }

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

    public void clearOverlays() {
        if (parcelGroup != null) {
            parcelGroup.clearItems();
        }
        activeItemUids.clear();
        linesByKey.clear();
        selectedKey = null;
        signature = null;
    }

    /**
     * Highlights the parcel identified by {@code key} (ParcelRecord.key()) as selected,
     * resetting the previously-selected one. Runs on the active map thread so restyling is
     * serialized with the native renderer.
     */
    public void setSelected(final String key) {
        mapView.postOnActive(new Runnable() {
            @Override
            public void run() {
                if (selectedKey != null && !selectedKey.equals(key)) {
                    Polyline prev = linesByKey.get(selectedKey);
                    if (prev != null) {
                        prev.setStrokeColor(LINE_COLOR);
                        prev.setStrokeWeight(LINE_WEIGHT);
                        prev.setFillColor(HIT_FILL);
                    }
                }
                selectedKey = key;
                Polyline cur = linesByKey.get(key);
                if (cur != null) {
                    cur.setStrokeColor(SELECTED_COLOR);
                    cur.setStrokeWeight(SELECTED_WEIGHT);
                    cur.setFillColor(SELECTED_FILL);
                }
            }
        });
    }

    /** The base key of the currently selected parcel, or null. */
    public String getSelectedKey() {
        return selectedKey;
    }

    public int getActiveOverlayCount() {
        return activeItemUids.size();
    }

    /** True if the given map item belongs to this overlay (a parcel dot or line). */
    public boolean owns(MapItem item) {
        if (item == null || item.getUID() == null) return false;
        String uid = item.getUID();
        return uid.startsWith(UID_PREFIX) || uid.startsWith(LINE_PREFIX);
    }

    public void dispose() {
        clearOverlays();
        if (parcelGroup != null) {
            MapGroup parent = parcelGroup.getParentGroup();
            if (parent != null) {
                parent.removeGroup(parcelGroup);
            }
        }
    }
}
