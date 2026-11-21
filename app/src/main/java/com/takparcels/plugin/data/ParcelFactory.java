package com.takparcels.plugin.data;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.model.ParcelRecord;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Builds {@link ParcelRecord}s from raw attributes + ArcGIS-style rings, using the region's
 * field mapping. Shared by every {@link ParcelSource} so the card looks the same whatever the
 * data came from.
 */
public final class ParcelFactory {

    private final RegionConfig cfg;

    public ParcelFactory(RegionConfig cfg) {
        this.cfg = cfg;
    }

    /**
     * @param attrs raw attributes
     * @param rings ArcGIS-style rings: [[[x(lon), y(lat)], ...], ...]. The largest ring is used
     *              as the outline (handles multipart parcels and holes well enough for display).
     */
    public ParcelRecord build(JSONObject attrs, JSONArray rings) {
        if (attrs == null) return null;
        List<double[]> ring = largestRing(rings);
        if (ring.isEmpty()) return null;

        String id = text(attrs, "id");
        String zone = text(attrs, "zone");
        String owner = text(attrs, "owner");
        String site = text(attrs, "siteAddress");
        String mail = text(attrs, "mailAddress");
        String city = text(attrs, "mailCity");
        String zip = text(attrs, "mailZip");
        String cityZip = city;
        if (zip != null && cityZip != null && !cityZip.contains(zip)) cityZip = cityZip + " " + zip;
        else if (cityZip == null) cityZip = zip;

        String landUse = text(attrs, "landUse");
        String landUseLabel = cfg.lookup("landUse", landUse);
        if (landUseLabel == null) landUseLabel = landUse;

        String muniRaw = text(attrs, "municipality");
        String muni = cfg.lookup("municipality", muniRaw);
        if (muni == null) muni = muniRaw;

        List<String[]> extras = new ArrayList<>();
        for (RegionConfig.FieldSpec f : cfg.extraFields) {
            String v = formatField(attrs, f);
            if (v != null) extras.add(new String[]{f.label, v, f.style});
        }

        final JSONObject a = attrs;
        final String fId = id;
        final String fMuni = muni;
        String link = RegionConfig.expand(cfg.recordUrl, (name, logical) ->
                logical ? logicalValue(a, name, fId, fMuni) : raw(a, name),
                RegionConfig.Escape.URL);

        return new ParcelRecord(id, zone, owner, site, mail, cityZip,
                number(attrs, "acres"), number(attrs, "assessedValue"),
                number(attrs, "marketValue"), landUse, landUseLabel, text(attrs, "school"),
                muni, extras, link, attrs, ring);
    }

    /** Value of a logical field for template expansion ({@code {@name}}). */
    public String logicalValue(JSONObject attrs, String logical, String id, String municipality) {
        if ("id".equals(logical)) return id;
        if ("municipality".equals(logical)) return municipality;
        return text(attrs, logical);
    }

    /** Logical value for a built record (used by enrichment joins). */
    public static String logicalValue(ParcelRecord p, String logical) {
        switch (logical) {
            case "id": return p.id;
            case "zone": return p.zone;
            case "owner": return p.owner;
            case "siteAddress": return p.siteAddress;
            case "mailAddress": return p.mailAddress;
            case "municipality": return p.municipality;
            case "landUse": return p.landUse;
            case "school": return p.school;
            default: return null;
        }
    }

    /** First non-empty attribute mapped to a logical field. */
    public String text(JSONObject attrs, String logical) {
        for (String f : cfg.fieldsFor(logical)) {
            String v = raw(attrs, f);
            if (v != null) return v;
        }
        return null;
    }

    private double number(JSONObject attrs, String logical) {
        String s = text(attrs, logical);
        if (s == null) return 0;
        try {
            return Double.parseDouble(s.replaceAll("[$,\\s]", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Raw attribute as trimmed text; null for missing, empty or "null". Integral doubles lose ".0". */
    public static String raw(JSONObject attrs, String field) {
        if (attrs == null || field == null || !attrs.has(field) || attrs.isNull(field)) return null;
        Object o = attrs.opt(field);
        String s;
        if (o instanceof Double || o instanceof Float) {
            double d = ((Number) o).doubleValue();
            s = d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) d) : String.valueOf(d);
        } else {
            s = String.valueOf(o);
        }
        s = s.trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    /** Formats one configured field (with fallback/format/suffix), or null if empty. */
    public static String formatField(JSONObject attrs, RegionConfig.FieldSpec f) {
        String v = raw(attrs, f.field);
        if (v == null && f.fallback != null) v = raw(attrs, f.fallback);
        if (v == null) return null;
        if ("date".equals(f.format)) {
            try {
                long ms = Long.parseLong(v);
                if (ms <= 0) return null;
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                v = fmt.format(new Date(ms));
            } catch (NumberFormatException ignored) {
                // already a text date
            }
        } else if ("money".equals(f.format)) {
            try {
                v = money(Double.parseDouble(v.replaceAll("[$,\\s]", "")));
            } catch (NumberFormatException ignored) { }
        } else if ("number".equals(f.format)) {
            try {
                v = String.format(Locale.US, "%,.2f", Double.parseDouble(v.replace(",", "")));
            } catch (NumberFormatException ignored) { }
        }
        return f.suffix != null ? v + f.suffix : v;
    }

    public static String money(double v) {
        return "$" + String.format(Locale.US, "%,.0f", v);
    }

    /** Picks the largest-area ring and converts [lon, lat] to [lat, lng]. */
    static List<double[]> largestRing(JSONArray rings) {
        List<double[]> best = new ArrayList<>();
        double bestArea = -1;
        for (int r = 0; rings != null && r < rings.length(); r++) {
            JSONArray ring = rings.optJSONArray(r);
            if (ring == null) continue;
            List<double[]> pts = new ArrayList<>(ring.length());
            for (int i = 0; i < ring.length(); i++) {
                JSONArray pt = ring.optJSONArray(i);
                if (pt == null || pt.length() < 2) continue;
                double lon = pt.optDouble(0, Double.NaN);
                double lat = pt.optDouble(1, Double.NaN);
                if (!Double.isNaN(lat) && !Double.isNaN(lon)) pts.add(new double[]{lat, lon});
            }
            if (pts.size() < 3) continue;
            double area = 0;
            for (int i = 0, j = pts.size() - 1; i < pts.size(); j = i++) {
                area += (pts.get(j)[1] + pts.get(i)[1]) * (pts.get(j)[0] - pts.get(i)[0]);
            }
            area = Math.abs(area);
            if (area > bestArea) {
                bestArea = area;
                best = pts;
            }
        }
        return best;
    }
}
