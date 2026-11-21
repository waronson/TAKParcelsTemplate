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
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live parcels from a public (token-free) ArcGIS FeatureServer or MapServer layer: ArcGIS
 * Server, ArcGIS Enterprise and ArcGIS Online hosted layers all speak this query API.
 *
 * Optional discovery: when the region publishes one service per year (e.g. Tax_Roll_Parcels_2023,
 * then _2024), the plugin lists the folder, takes the highest-numbered match, and adopts it if it
 * answers queries without a token. On any failure it keeps the configured URL.
 */
public class ArcGisParcelSource implements ParcelSource {

    private static final String TAG = "ArcGisParcelSource";
    private static final int SEARCH_FETCH = 1000;

    private final RegionConfig cfg;
    private final ParcelFactory factory;
    private volatile String layerUrl;
    private volatile String version;   // discovery capture, e.g. "2024"
    private volatile int maxRecords;
    private final String outFields;

    public ArcGisParcelSource(RegionConfig cfg) {
        this.cfg = cfg;
        this.factory = new ParcelFactory(cfg);
        this.layerUrl = cfg.arcgisUrl;
        this.maxRecords = cfg.arcgisMaxRecords;
        List<String> attrs = cfg.referencedAttributes();
        this.outFields = attrs.isEmpty() ? "*" : TextUtils.join(",", attrs);
        if (cfg.discoveryPattern != null && cfg.arcgisUrl != null) {
            Matcher m = Pattern.compile(cfg.discoveryPattern).matcher(cfg.arcgisUrl);
            if (m.find() && m.groupCount() >= 1) version = m.group(1);
        }
    }

    @Override
    public void init() {
        discoverNewest();
        // Respect the server's page size if it is smaller than the configured one.
        try {
            JSONObject info = new JSONObject(HttpUtil.httpGet(layerUrl + "?f=json"));
            int serverMax = info.optInt("maxRecordCount", 0);
            if (serverMax > 0 && serverMax < maxRecords) maxRecords = serverMax;
        } catch (Exception e) {
            Log.d(TAG, "layer info failed: " + e.getMessage());
        }
    }

    @Override
    public boolean isAvailable() {
        return layerUrl != null && !layerUrl.isEmpty();
    }

    @Override
    public String describe() {
        if (version != null && cfg.versionLabel != null) {
            return cfg.versionLabel.replace("{1}", version);
        }
        return "live";
    }

    private void discoverNewest() {
        if (cfg.discoveryFolderUrl == null || cfg.discoveryPattern == null) return;
        try {
            JSONObject o = new JSONObject(HttpUtil.httpGet(cfg.discoveryFolderUrl + "?f=json"));
            JSONArray services = o.optJSONArray("services");
            if (services == null) return;
            Pattern p = Pattern.compile(cfg.discoveryPattern);
            long best = -1;
            String bestName = null, bestType = null, bestCapture = null;
            for (int i = 0; i < services.length(); i++) {
                JSONObject s = services.getJSONObject(i);
                String name = s.optString("name", "");
                Matcher m = p.matcher(name);
                if (!m.find() || m.groupCount() < 1) continue;
                try {
                    long n = Long.parseLong(m.group(1));
                    if (n > best) {
                        best = n;
                        bestName = name;
                        bestType = s.optString("type", "FeatureServer");
                        bestCapture = m.group(1);
                    }
                } catch (NumberFormatException ignored) { }
            }
            if (bestName == null || bestCapture.equals(version)) return;
            int root = cfg.discoveryFolderUrl.indexOf("/rest/services");
            if (root < 0) return;
            String candidate = cfg.discoveryFolderUrl.substring(0, root + "/rest/services".length())
                    + "/" + bestName + "/" + bestType + "/" + cfg.discoveryLayer;
            boolean newer = version == null || best > Long.parseLong(version);
            if (newer && isPublic(candidate)) {
                layerUrl = candidate;
                version = bestCapture;
                Log.d(TAG, "Using newest service " + candidate);
            }
        } catch (Exception e) {
            Log.d(TAG, "discovery failed, keeping " + layerUrl + ": " + e.getMessage());
        }
    }

    private boolean isPublic(String url) {
        try {
            JSONObject o = new JSONObject(HttpUtil.httpGet(url + "/query?where="
                    + URLEncoder.encode(scoped("1=1"), "UTF-8") + "&returnCountOnly=true&f=json"));
            return !o.has("error") && o.has("count");
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public Result fetchInExtent(double north, double south, double east, double west)
            throws Exception {
        String envelope = west + "," + south + "," + east + "," + north;
        String geom = "&geometry=" + URLEncoder.encode(envelope, "UTF-8")
                + "&geometryType=esriGeometryEnvelope&inSR=4326"
                + "&spatialRel=esriSpatialRelIntersects";

        int total = -1;
        try {
            JSONObject c = query("where=" + enc(scoped("1=1")) + geom + "&returnCountOnly=true");
            total = c.optInt("count", -1);
        } catch (Exception e) {
            Log.d(TAG, "count failed: " + e.getMessage());
        }

        JSONObject r = query("where=" + enc(scoped("1=1")) + geom
                + "&outFields=" + enc(outFields) + "&returnGeometry=true&outSR=4326"
                + "&resultRecordCount=" + maxRecords);
        List<ParcelRecord> parcels = parse(r);
        return new Result(parcels, total);
    }

    @Override
    public List<ParcelRecord> search(String q) throws Exception {
        String needle = q.trim().replace("'", "''").toUpperCase(Locale.US);
        if (needle.isEmpty() || cfg.searchFields.isEmpty()) return new ArrayList<>();
        StringBuilder where = new StringBuilder();
        for (String f : cfg.searchFields) {
            if (where.length() > 0) where.append(" OR ");
            where.append("UPPER(").append(f).append(") LIKE '%").append(needle).append("%'");
        }
        String order = cfg.firstField("owner");
        JSONObject r = query("where=" + enc(scoped(where.toString()))
                + "&outFields=" + enc(outFields) + "&returnGeometry=true&outSR=4326"
                + (order != null ? "&orderByFields=" + enc(order) : "")
                + "&resultRecordCount=" + Math.min(SEARCH_FETCH, maxRecords));
        return SearchRanker.rank(parse(r), q, SEARCH_LIMIT);
    }

    @Override
    public ParcelRecord fetchById(String id, String zone) throws Exception {
        if (id == null || id.trim().isEmpty()) return null;
        String idField = cfg.firstField("id");
        if (idField == null) return null;
        StringBuilder where = new StringBuilder(idField).append("='")
                .append(id.trim().replace("'", "''")).append("'");
        String zoneField = cfg.firstField("zone");
        if (zone != null && !zone.isEmpty() && zoneField != null) {
            where.append(" AND ").append(zoneField).append("='")
                    .append(zone.replace("'", "''")).append("'");
        }
        JSONObject r = query("where=" + enc(scoped(where.toString())) + "&outFields=" + enc(outFields)
                + "&returnGeometry=true&outSR=4326&resultRecordCount=1");
        List<ParcelRecord> list = parse(r);
        return list.isEmpty() ? null : list.get(0);
    }

    @Override
    public void close() { }

    /** Applies the region's optional layer filter (for statewide / multi-county layers). */
    private String scoped(String where) {
        if (cfg.arcgisWhere == null) return where;
        return "(" + cfg.arcgisWhere + ") AND (" + where + ")";
    }

    private JSONObject query(String params) throws Exception {
        JSONObject o = new JSONObject(HttpUtil.httpGet(layerUrl + "/query?" + params + "&f=json"));
        if (o.has("error")) {
            throw new Exception("Service error: "
                    + o.getJSONObject("error").optString("message", "unknown"));
        }
        return o;
    }

    private List<ParcelRecord> parse(JSONObject response) {
        List<ParcelRecord> out = new ArrayList<>();
        JSONArray features = response.optJSONArray("features");
        for (int i = 0; features != null && i < features.length(); i++) {
            try {
                JSONObject f = features.getJSONObject(i);
                JSONObject g = f.optJSONObject("geometry");
                ParcelRecord p = factory.build(f.optJSONObject("attributes"),
                        g != null ? g.optJSONArray("rings") : null);
                if (p != null) out.add(p);
            } catch (Exception e) {
                Log.d(TAG, "bad feature " + i + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }
}
