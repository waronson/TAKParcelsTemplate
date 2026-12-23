package com.takparcels.plugin.model;

import org.json.JSONObject;

import java.util.List;
import java.util.regex.Pattern;

/**
 * One parcel, in region-neutral terms. Every text field may be null when the region's data
 * does not have it; numbers are 0 when absent. {@link #attributes} keeps the raw source
 * attributes so enrichment joins and record links can use any column.
 *
 * Geometry is a single outer ring of [lat, lng] pairs (WGS84).
 */
public class ParcelRecord {

    private static final Pattern NOT_IN_KEY = Pattern.compile("[^A-Za-z0-9_.-]+");

    public final String id;               // parcel number (SBL, APN, PIN, ...)
    public final String zone;             // optional disambiguator when ids repeat (e.g. SWIS)
    public final String owner;
    public final String siteAddress;      // physical property location
    public final String mailAddress;      // owner mailing / tax address
    public final String mailCityStateZip;
    public final double acres;
    public final double assessedValue;
    public final double marketValue;
    public final String landUse;          // raw code or text
    public final String landUseLabel;     // looked-up label, or the raw value
    public final String school;
    public final String municipality;     // looked-up name, or the raw value
    public final List<String[]> extras;   // {label, value, style} rows from extraFields
    public final String recordUrl;        // county record link, or null
    public final JSONObject attributes;
    private final List<double[]> ring;
    private final String shapeHash;
    private String mapKey;                // made on first use

    public ParcelRecord(String id, String zone, String owner, String siteAddress,
                        String mailAddress, String mailCityStateZip, double acres,
                        double assessedValue, double marketValue, String landUse,
                        String landUseLabel, String school, String municipality,
                        List<String[]> extras, String recordUrl, JSONObject attributes,
                        List<double[]> ring) {
        this.id = id;
        this.zone = zone;
        this.owner = owner;
        this.siteAddress = siteAddress;
        this.mailAddress = mailAddress;
        this.mailCityStateZip = mailCityStateZip;
        this.acres = acres;
        this.assessedValue = assessedValue;
        this.marketValue = marketValue;
        this.landUse = landUse;
        this.landUseLabel = landUseLabel;
        this.school = school;
        this.municipality = municipality;
        this.extras = extras;
        this.recordUrl = recordUrl;
        this.attributes = attributes;
        this.ring = ring;
        this.shapeHash = hash(ring);
    }

    public List<double[]> getRing() { return ring; }

    /** Stable key for a parcel: zone + id with whitespace stripped, or its shape if it has no id. */
    public String key() {
        String base = (zone != null ? zone + "_" : "") + (id != null ? id : "");
        base = NOT_IN_KEY.matcher(base).replaceAll("");
        return id == null || base.isEmpty() ? base + "shape" + shapeHash : base;
    }

    /**
     * Key for one drawn outline. Some layers store a parcel as several features with the same id;
     * the shape tells them apart, and it is the same each time the feature is loaded.
     */
    public String mapKey() {
        String k = mapKey;
        if (k == null) mapKey = k = key() + "~" + shapeHash;
        return k;
    }

    private static String hash(List<double[]> ring) {
        long h = 17;
        if (ring != null) {
            for (double[] c : ring) {
                h = h * 31 + Double.doubleToLongBits(c[0]);
                h = h * 31 + Double.doubleToLongBits(c[1]);
            }
        }
        return Long.toHexString(h);
    }

    /** Bounding box as [minLat, minLng, maxLat, maxLng], or null if no geometry. */
    public double[] getBounds() {
        if (ring == null || ring.isEmpty()) return null;
        double minLat = Double.POSITIVE_INFINITY, minLng = Double.POSITIVE_INFINITY;
        double maxLat = Double.NEGATIVE_INFINITY, maxLng = Double.NEGATIVE_INFINITY;
        for (double[] c : ring) {
            if (c[0] < minLat) minLat = c[0];
            if (c[0] > maxLat) maxLat = c[0];
            if (c[1] < minLng) minLng = c[1];
            if (c[1] > maxLng) maxLng = c[1];
        }
        return new double[]{minLat, minLng, maxLat, maxLng};
    }

    /** Vertex average of the ring as [lat, lng], or null if no geometry. */
    public double[] getCentroid() {
        if (ring == null || ring.isEmpty()) return null;
        double latSum = 0, lngSum = 0;
        for (double[] c : ring) {
            latSum += c[0];
            lngSum += c[1];
        }
        return new double[]{latSum / ring.size(), lngSum / ring.size()};
    }
}
