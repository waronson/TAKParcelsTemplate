package com.takparcels.plugin.data;

import android.text.TextUtils;
import android.util.Log;

import com.takparcels.plugin.api.HttpUtil;
import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.model.ParcelRecord;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * Joins a tapped parcel to an extra ArcGIS layer (E-911 address points, zoning, flood zone...)
 * configured under {@code enrichments} in region.json. Supplemental only: any failure returns
 * null and the parcel card shows without it.
 */
public final class EnrichmentService {

    private static final String TAG = "EnrichmentService";

    private EnrichmentService() { }

    /** Card rows {label, value, style} for one enrichment, or null when nothing matched. */
    public static List<String[]> lookup(final ParcelRecord p, RegionConfig.Enrichment e) {
        try {
            RegionConfig.Resolver r = (name, logical) -> logical
                    ? ParcelFactory.logicalValue(p, name)
                    : ParcelFactory.raw(p.attributes, name);
            String where = RegionConfig.expand(e.where, r, RegionConfig.Escape.SQL);
            if (where == null) return null;   // a join value is missing on this parcel

            List<String> fields = RegionConfig.enrichmentAttributes(e);
            String url = e.url + "/query?where=" + URLEncoder.encode(where, "UTF-8")
                    + "&outFields=" + URLEncoder.encode(
                            fields.isEmpty() ? "*" : TextUtils.join(",", fields), "UTF-8")
                    + "&returnGeometry=false&resultRecordCount=25&f=json";
            JSONObject resp = new JSONObject(HttpUtil.httpGet(url));
            JSONArray feats = resp.optJSONArray("features");
            if (feats == null || feats.length() == 0) return null;

            JSONObject best = pickPreferred(feats, e, r);
            if (best == null) return null;

            List<String[]> rows = new ArrayList<>();
            for (RegionConfig.FieldSpec f : e.fields) {
                String v = ParcelFactory.formatField(best, f);
                if (v == null) continue;
                if (rows.isEmpty() && e.showCount && feats.length() > 1) {
                    v = v + "  (+" + (feats.length() - 1) + " more on parcel)";
                }
                rows.add(new String[]{f.label, v, f.style});
            }
            return rows.isEmpty() ? null : rows;
        } catch (Exception ex) {
            Log.d(TAG, e.title + " lookup failed for " + p.id + ": " + ex.getMessage());
            return null;
        }
    }

    /** First feature matching the earliest "prefer" rule; else the first feature. */
    private static JSONObject pickPreferred(JSONArray feats, RegionConfig.Enrichment e,
                                            RegionConfig.Resolver r) {
        for (String[] rule : e.prefer) {
            String want = RegionConfig.expand(rule[1], r, RegionConfig.Escape.NONE);
            if (want == null) continue;
            for (int i = 0; i < feats.length(); i++) {
                JSONObject a = feats.optJSONObject(i) != null
                        ? feats.optJSONObject(i).optJSONObject("attributes") : null;
                String v = ParcelFactory.raw(a, rule[0]);
                if (v != null && v.equalsIgnoreCase(want.trim())) return a;
            }
        }
        JSONObject f0 = feats.optJSONObject(0);
        return f0 != null ? f0.optJSONObject("attributes") : null;
    }
}
