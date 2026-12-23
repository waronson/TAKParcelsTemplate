package com.takparcels.plugin.overlay;

import android.graphics.Color;

import com.atakmap.android.maps.MapTextFormat;
import com.atakmap.map.layer.feature.Feature;
import com.atakmap.map.layer.feature.geometry.Point;
import com.atakmap.map.layer.raster.osm.OSMUtils;
import com.atakmap.map.opengl.GLLabelManager;
import com.atakmap.map.opengl.GLMapSurface;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Owner names on the map, in front of 3D buildings.
 *
 * These look like ordinary marker labels and share ATAK's label manager, so they still make room
 * for other labels. A marker's own label cannot be used: buildings hide it, and ATAK has no
 * setting on the marker to change that.
 *
 * Not thread safe; the overlay uses it on its worker thread only.
 */
final class OwnerLabels {

    static final class Label {
        final String text;
        final double lat, lng;
        final boolean always;        // at any zoom, not just close up
        final MapTextFormat format;
        final int color;

        Label(String text, double lat, double lng, boolean always, MapTextFormat format,
              int color) {
            this.text = text;
            this.lat = lat;
            this.lng = lng;
            this.always = always;
            this.format = format;
            this.color = color;
        }
    }

    /**
     * Moves the text toward the viewer without moving it on screen. Depth runs from -1 (nearest)
     * to 1, and with ATAK's camera buildings and ground are all well beyond 0.5.
     */
    private static final double TOWARD_VIEWER = -0.5;

    // As ATAK draws marker labels.
    private static final double ABOVE_DOT = 24;
    private static final int BACKGROUND = Color.argb(153, 0, 0, 0);
    private static final int MAX_LEVEL = 33;

    private final GLLabelManager manager;
    private final Map<String, Integer> ids = new HashMap<>();
    private final Map<String, Label> shown = new HashMap<>();
    private double resolution;
    private boolean visible = true;

    OwnerLabels(GLLabelManager manager) {
        this.manager = manager;
    }

    /** Shows exactly these labels. A key always stands for the same label. */
    void show(Map<String, Label> wanted, double metersPerPixel) {
        // ATAK's own setting for labels on the map.
        boolean nowVisible = GLMapSurface.SETTING_displayLabels;
        boolean changed = metersPerPixel != resolution || nowVisible != visible;
        resolution = metersPerPixel;
        visible = nowVisible;

        for (Iterator<Map.Entry<String, Integer>> it = ids.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Integer> e = it.next();
            if (!wanted.containsKey(e.getKey())) {
                manager.removeLabel(e.getValue());
                shown.remove(e.getKey());
                it.remove();
            } else if (changed) {
                applyVisibility(e.getValue(), shown.get(e.getKey()));
            }
        }
        for (Map.Entry<String, Label> e : wanted.entrySet()) {
            if (ids.containsKey(e.getKey())) continue;
            ids.put(e.getKey(), add(e.getValue()));
            shown.put(e.getKey(), e.getValue());
        }
    }

    private int add(Label l) {
        int id = manager.addLabel();
        applyVisibility(id, l);
        manager.setTextFormat(id, l.format);
        manager.setFill(id, true);
        manager.setBackgroundColor(id, BACKGROUND);
        manager.setColor(id, l.color);
        manager.setHitTestable(id, false);   // taps belong to the parcel underneath
        manager.setGeometry(id, new Point(l.lng, l.lat, 0));
        manager.setAltitudeMode(id, Feature.AltitudeMode.ClampToGround);
        manager.setVerticalAlignment(id, GLLabelManager.VerticalAlignment.Top);
        manager.setDesiredOffset(id, 0, ABOVE_DOT, TOWARD_VIEWER);
        // Should something still be in front, the name shines through it.
        manager.setHints(id, manager.getHints(id) | GLLabelManager.HINT_XRAY);
        manager.setText(id, l.text);
        return id;
    }

    private void applyVisibility(int id, Label l) {
        manager.setVisible(id, visible);
        manager.setLevelOfDetail(id, l.always ? 0 : OSMUtils.mapnikTileLevel(resolution),
                MAX_LEVEL);
    }

    void clear() {
        for (int id : ids.values()) manager.removeLabel(id);
        ids.clear();
        shown.clear();
    }
}
