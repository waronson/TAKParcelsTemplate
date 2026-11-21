package com.takparcels.plugin;

import com.atakmap.android.cot.detail.CotDetailHandler;
import com.atakmap.android.maps.MapItem;
import com.atakmap.comms.CommsMapComponent.ImportResult;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;

/**
 * Round-trips a shared parcel's id through CoT so the marker can reopen the live card on a
 * recipient who has the same region's plugin.
 *
 * Plain {@code setMetaString} values are NOT serialized into CoT, only registered
 * {@code <detail>} elements survive the trip. This handler writes
 * {@code <__takparcels region=".." id=".." zone=".."/>} on send and restores the meta strings on
 * receive. Clients without the plugin ignore the unknown element and still see a normal marker
 * with the details in its remarks. A share from another region's plugin is left alone.
 */
public class ParcelCotDetailHandler extends CotDetailHandler {

    public static final String DETAIL_NAME = "__takparcels";

    /** Notified when a shared parcel for this region is received. */
    public interface ReceiveListener {
        void onSharedParcelReceived(MapItem item, String id, String zone);
    }

    private final String regionId;
    private final ReceiveListener listener;

    public ParcelCotDetailHandler(String regionId, ReceiveListener listener) {
        super(DETAIL_NAME);
        this.regionId = regionId;
        this.listener = listener;
    }

    @Override
    public boolean toCotDetail(MapItem item, CotEvent event, CotDetail root) {
        String id = item.getMetaString(ParcelsPlugin.SHARE_ID_KEY, null);
        if (id == null) return false;
        CotDetail d = new CotDetail(DETAIL_NAME);
        d.setAttribute("region", item.getMetaString(ParcelsPlugin.SHARE_REGION_KEY, regionId));
        d.setAttribute("id", id);
        String zone = item.getMetaString(ParcelsPlugin.SHARE_ZONE_KEY, null);
        if (zone != null) d.setAttribute("zone", zone);
        root.addChild(d);
        return true;
    }

    @Override
    public ImportResult toItemMetadata(MapItem item, CotEvent event, CotDetail detail) {
        String region = detail.getAttribute("region");
        String id = detail.getAttribute("id");
        String zone = detail.getAttribute("zone");
        if (region != null) item.setMetaString(ParcelsPlugin.SHARE_REGION_KEY, region);
        if (id != null && !id.isEmpty()) item.setMetaString(ParcelsPlugin.SHARE_ID_KEY, id);
        if (zone != null && !zone.isEmpty()) item.setMetaString(ParcelsPlugin.SHARE_ZONE_KEY, zone);
        boolean ours = region == null || region.equals(regionId);
        if (ours && id != null && !id.isEmpty() && listener != null) {
            listener.onSharedParcelReceived(item, id, zone);
        }
        return ImportResult.SUCCESS;
    }
}
