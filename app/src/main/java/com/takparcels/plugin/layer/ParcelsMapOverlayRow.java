package com.takparcels.plugin.layer;

import android.graphics.drawable.Drawable;
import android.widget.BaseAdapter;

import com.atakmap.android.hierarchy.HierarchyListFilter;
import com.atakmap.android.hierarchy.HierarchyListItem;
import com.atakmap.android.hierarchy.action.Visibility2;
import com.atakmap.android.hierarchy.items.AbstractHierarchyListItem2;
import com.atakmap.android.maps.DeepMapItemQuery;
import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.overlay.AbstractMapOverlay2;

/**
 * The parcel layer's single row in ATAK's Overlay Manager: a title and a visibility toggle.
 * Individual parcels are not listed; there can be thousands and they change as the map moves.
 */
final class ParcelsMapOverlayRow extends AbstractMapOverlay2 {

    /** What the row shows and switches. */
    interface Toggle {
        boolean isLayerOn();
        void setLayerOn(boolean on);
        /** Second line of the row. */
        String describe();
    }

    private final String id;
    private final String title;
    private final Drawable icon;
    private final Toggle toggle;

    ParcelsMapOverlayRow(String id, String title, Drawable icon, Toggle toggle) {
        this.id = id;
        this.title = title;
        this.icon = icon;
        this.toggle = toggle;
    }

    @Override
    public String getIdentifier() {
        return id;
    }

    @Override
    public String getName() {
        return title;
    }

    /** Null: ParcelMapOverlay owns its map groups, so ATAK must not add or remove them. */
    @Override
    public MapGroup getRootGroup() {
        return null;
    }

    @Override
    public DeepMapItemQuery getQueryFunction() {
        return null;
    }

    @Override
    public HierarchyListItem getListModel(BaseAdapter adapter, long capabilities,
                                          HierarchyListFilter filter) {
        return new Row();
    }

    private final class Row extends AbstractHierarchyListItem2 implements Visibility2 {

        @Override
        public String getUID() {
            return id;
        }

        @Override
        public String getTitle() {
            return title;
        }

        @Override
        public String getDescription() {
            return toggle.describe();
        }

        @Override
        public Drawable getIconDrawable() {
            return icon;
        }

        @Override
        public int getVisibility() {
            return toggle.isLayerOn() ? VISIBLE : INVISIBLE;
        }

        @Override
        public boolean isVisible() {
            return toggle.isLayerOn();
        }

        @Override
        public boolean setVisible(boolean visible) {
            toggle.setLayerOn(visible);
            return true;
        }

        /** The row has no children, so without this ATAK would leave it out. */
        @Override
        public boolean hideIfEmpty() {
            return false;
        }

        @Override
        public boolean isChildSupported() {
            return false;
        }

        @Override
        public int getDescendantCount() {
            return 0;
        }

        @Override
        public Object getUserObject() {
            return null;
        }

        @Override
        protected void refreshImpl() { }
    }
}
