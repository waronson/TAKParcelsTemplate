package com.takparcels.plugin.config;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything region-specific about the plugin, loaded from {@code assets/region.json}.
 *
 * The plugin code knows only "logical" parcel fields (id, owner, siteAddress, ...). This class
 * maps each logical field to the attribute name(s) used by the region's data, and carries the
 * labels, lookup tables, links and enrichment layers for that region. See docs/REGION_CONFIG.md
 * for the full format.
 */
public final class RegionConfig {

    /** Logical fields the plugin understands, in card display order. */
    public static final String[] LOGICAL_FIELDS = {
            "id", "zone", "owner", "siteAddress", "mailAddress", "mailCity", "mailZip",
            "acres", "assessedValue", "marketValue", "landUse", "school", "municipality"
    };

    public final String id;
    public final String name;
    public final String shortName;
    public final String subtitle;

    // ---- source ----
    public final String sourceType;          // arcgis | sqlite | auto
    public final String arcgisUrl;           // layer URL (…/FeatureServer/0 or …/MapServer/0)
    public final int arcgisMaxRecords;
    public final String arcgisWhere;         // optional filter, e.g. COUNTY_NAME='Ulster'
    public final String discoveryFolderUrl;  // optional: list services here, pick newest match
    public final String discoveryPattern;    // regex with one numeric capture group
    public final int discoveryLayer;
    public final String versionLabel;        // e.g. "{1} roll"
    public final String sqliteFile;          // file name under atak/tools/parcels/, or in the APK
    public final boolean sqliteBundled;      // the file ships inside the APK (assets/parcels/)

    // ---- map layer ----
    /** Allowed range for the layer threshold, as scale denominators. */
    private static final int MIN_LAYER_SCALE = 500, MAX_LAYER_SCALE = 50000;
    /** 1:15,000: a quarter-acre lot is about 2 mm wide, and a phone shows 1,000 to 2,000. */
    private static final int DEFAULT_LAYER_SCALE = 15000;
    public final int layerMinScale;          // parcels show when zoomed in past 1:layerMinScale

    // ---- fields / display ----
    private final Map<String, List<String>> fields = new LinkedHashMap<>();
    private final Map<String, String> labels = new LinkedHashMap<>();
    public final String municipalitySuffix;
    public final List<String> searchFields;
    public final List<FieldSpec> extraFields;
    public final String recordUrl;
    private final Map<String, Map<String, String>> lookups = new LinkedHashMap<>();
    public final List<Enrichment> enrichments;

    /** A label + attribute row (extra card fields and enrichment fields). */
    public static final class FieldSpec {
        public final String label;
        public final String field;
        public final String fallback;   // attribute used when {@code field} is empty
        public final String format;     // null | date | money | number
        public final String style;      // null | warn | dim
        public final String suffix;

        FieldSpec(JSONObject o) {
            label = o.optString("label", "");
            field = o.optString("field", "");
            fallback = opt(o, "fallback");
            format = opt(o, "format");
            style = opt(o, "style");
            suffix = opt(o, "suffix");
        }
    }

    /** An optional second layer joined to the tapped parcel (e.g. E-911 address points). */
    public static final class Enrichment {
        public final String title;
        public final String url;           // layer URL
        public final String where;         // template, see expand()
        public final List<String[]> prefer;   // {field, equalsTemplate} in priority order
        public final boolean showCount;
        public final List<FieldSpec> fields;

        Enrichment(JSONObject o) {
            title = o.optString("title", "MORE INFO");
            url = stripSlash(o.optString("url", ""));
            where = o.optString("where", "1=0");
            showCount = o.optBoolean("showCount", false);
            prefer = new ArrayList<>();
            JSONArray p = o.optJSONArray("prefer");
            if (p != null) {
                for (int i = 0; i < p.length(); i++) {
                    JSONObject x = p.optJSONObject(i);
                    if (x != null) prefer.add(new String[]{x.optString("field"), x.optString("equals")});
                }
            }
            fields = specs(o.optJSONArray("fields"));
        }
    }

    private RegionConfig(JSONObject o) {
        id = o.optString("id", "region");
        name = o.optString("name", "Parcels");
        shortName = o.optString("shortName", name);
        subtitle = o.optString("subtitle", name + " property parcels");

        JSONObject src = o.optJSONObject("source");
        if (src == null) src = new JSONObject();
        JSONObject ag = src.optJSONObject("arcgis");
        JSONObject sq = src.optJSONObject("sqlite");
        String type = src.optString("type", ag != null ? "arcgis" : "sqlite");
        sourceType = type;
        arcgisUrl = ag != null ? stripSlash(ag.optString("url", "")) : null;
        arcgisMaxRecords = ag != null ? ag.optInt("maxRecords", 2000) : 2000;
        arcgisWhere = ag != null ? opt(ag, "where") : null;
        JSONObject disc = ag != null ? ag.optJSONObject("discovery") : null;
        discoveryFolderUrl = disc != null ? stripSlash(disc.optString("folderUrl", "")) : null;
        discoveryPattern = disc != null ? opt(disc, "servicePattern") : null;
        discoveryLayer = disc != null ? disc.optInt("layer", 0) : 0;
        versionLabel = ag != null ? opt(ag, "versionLabel") : null;
        sqliteFile = sq != null ? sq.optString("file", id + ".sqlite") : id + ".sqlite";
        sqliteBundled = sq != null && sq.optBoolean("bundled", false);

        JSONObject layer = o.optJSONObject("layer");
        layerMinScale = clampScale(layer != null
                ? layer.optInt("minScale", DEFAULT_LAYER_SCALE) : DEFAULT_LAYER_SCALE);

        JSONObject f = o.optJSONObject("fields");
        if (f != null) {
            for (String key : LOGICAL_FIELDS) {
                Object v = f.opt(key);
                List<String> names = new ArrayList<>();
                if (v instanceof JSONArray) {
                    JSONArray a = (JSONArray) v;
                    for (int i = 0; i < a.length(); i++) {
                        String s = a.optString(i, "");
                        if (!s.isEmpty()) names.add(s);
                    }
                } else if (v instanceof String && !((String) v).isEmpty()) {
                    names.add((String) v);
                }
                if (!names.isEmpty()) fields.put(key, names);
            }
        }

        labels.put("id", "Parcel ID");
        labels.put("owner", "Owner");
        labels.put("siteAddress", "LOCATION");
        labels.put("mailAddress", "MAILING / TAX ADDRESS");
        labels.put("municipality", "Municipality");
        labels.put("acres", "Acres");
        labels.put("landUse", "Land Use");
        labels.put("school", "School District");
        labels.put("assessedValue", "Assessed Value");
        labels.put("marketValue", "Market Value");
        JSONObject l = o.optJSONObject("labels");
        if (l != null) {
            JSONArray names = l.names();
            for (int i = 0; names != null && i < names.length(); i++) {
                String k = names.optString(i);
                labels.put(k, l.optString(k));
            }
        }

        municipalitySuffix = o.optString("municipalitySuffix", "");
        recordUrl = opt(o, "recordUrl");

        List<String> sf = new ArrayList<>();
        JSONArray s = o.optJSONArray("searchFields");
        if (s != null) {
            for (int i = 0; i < s.length(); i++) sf.add(s.optString(i));
        } else {
            for (String k : new String[]{"owner", "siteAddress", "mailAddress", "id"}) {
                String a = firstField(k);
                if (a != null) sf.add(a);
            }
        }
        searchFields = Collections.unmodifiableList(sf);
        extraFields = specs(o.optJSONArray("extraFields"));

        JSONObject lk = o.optJSONObject("lookups");
        if (lk != null) {
            JSONArray names = lk.names();
            for (int i = 0; names != null && i < names.length(); i++) {
                String table = names.optString(i);
                JSONObject t = lk.optJSONObject(table);
                if (t == null) continue;
                Map<String, String> m = new LinkedHashMap<>();
                JSONArray keys = t.names();
                for (int j = 0; keys != null && j < keys.length(); j++) {
                    String k = keys.optString(j);
                    m.put(k, t.optString(k));
                }
                lookups.put(table, m);
            }
        }

        List<Enrichment> en = new ArrayList<>();
        JSONArray ea = o.optJSONArray("enrichments");
        for (int i = 0; ea != null && i < ea.length(); i++) {
            JSONObject x = ea.optJSONObject(i);
            if (x != null && !x.optString("url", "").isEmpty()) en.add(new Enrichment(x));
        }
        enrichments = Collections.unmodifiableList(en);
    }

    // ---- loading -----------------------------------------------------------------------------

    public static RegionConfig load(Context pluginContext) throws Exception {
        InputStream in = pluginContext.getAssets().open("region.json");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new RegionConfig(new JSONObject(out.toString("UTF-8")));
        } finally {
            in.close();
        }
    }

    public static RegionConfig parse(String json) throws Exception {
        return new RegionConfig(new JSONObject(json));
    }

    // ---- field mapping -----------------------------------------------------------------------

    /** Attribute names mapped to a logical field (first non-empty wins), or an empty list. */
    public List<String> fieldsFor(String logical) {
        List<String> f = fields.get(logical);
        return f != null ? f : Collections.<String>emptyList();
    }

    public String firstField(String logical) {
        List<String> f = fields.get(logical);
        return f != null && !f.isEmpty() ? f.get(0) : null;
    }

    public boolean has(String logical) {
        return fields.containsKey(logical);
    }

    public String label(String logical) {
        String l = labels.get(logical);
        return l != null ? l : logical;
    }

    /** Every attribute the plugin reads, for ArcGIS {@code outFields}. */
    public List<String> referencedAttributes() {
        List<String> out = new ArrayList<>();
        for (List<String> f : fields.values()) addAll(out, f);
        addAll(out, searchFields);
        for (FieldSpec x : extraFields) {
            add(out, x.field);
            add(out, x.fallback);
        }
        if (recordUrl != null) addAll(out, rawPlaceholders(recordUrl));
        for (Enrichment e : enrichments) {
            addAll(out, rawPlaceholders(e.where));
            for (String[] p : e.prefer) addAll(out, rawPlaceholders(p[1]));
        }
        return out;
    }

    /** Enrichment layer attributes to request. */
    public static List<String> enrichmentAttributes(Enrichment e) {
        List<String> out = new ArrayList<>();
        for (FieldSpec f : e.fields) {
            add(out, f.field);
            add(out, f.fallback);
        }
        for (String[] p : e.prefer) add(out, p[0]);
        return out;
    }

    // ---- lookups -----------------------------------------------------------------------------

    /**
     * Looks a code up in a named table. Exact keys win; otherwise the longest key ending in
     * {@code *} whose prefix matches. {@code {code}} in the value is replaced by the code.
     * Returns null when the table or a match is missing.
     */
    public String lookup(String table, String code) {
        if (code == null) return null;
        Map<String, String> t = lookups.get(table);
        if (t == null) return null;
        String v = t.get(code);
        if (v == null) {
            int best = -1;
            for (Map.Entry<String, String> e : t.entrySet()) {
                String k = e.getKey();
                if (!k.endsWith("*")) continue;
                String prefix = k.substring(0, k.length() - 1);
                if (code.startsWith(prefix) && prefix.length() > best) {
                    best = prefix.length();
                    v = e.getValue();
                }
            }
        }
        return v != null ? v.replace("{code}", code) : null;
    }

    public boolean hasLookup(String table) {
        return lookups.containsKey(table);
    }

    // ---- templates ---------------------------------------------------------------------------

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(@?[A-Za-z0-9_.:]+)\\}");

    /** Resolves a placeholder: {@code @name} = a logical value, otherwise a raw attribute. */
    public interface Resolver {
        String resolve(String name, boolean logical);
    }

    /** Escaping applied to each substituted value. */
    public enum Escape { NONE, SQL, URL }

    /**
     * Expands {@code {attr}} and {@code {@logical}} placeholders. Returns null if any
     * placeholder resolves to nothing (so a link or join is skipped, not half-built).
     */
    public static String expand(String template, Resolver r, Escape esc) {
        if (template == null) return null;
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            boolean logical = key.startsWith("@");
            String v = r.resolve(logical ? key.substring(1) : key, logical);
            if (v == null || v.isEmpty()) return null;
            switch (esc) {
                case SQL: v = v.replace("'", "''"); break;
                case URL:
                    try { v = URLEncoder.encode(v, "UTF-8"); } catch (Exception ignored) { }
                    break;
                default: break;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static List<String> rawPlaceholders(String template) {
        List<String> out = new ArrayList<>();
        if (template == null) return out;
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) {
            if (!m.group(1).startsWith("@")) out.add(m.group(1));
        }
        return out;
    }

    // ---- helpers -----------------------------------------------------------------------------

    private static int clampScale(int denominator) {
        return Math.max(MIN_LAYER_SCALE, Math.min(MAX_LAYER_SCALE, denominator));
    }

    private static List<FieldSpec> specs(JSONArray a) {
        List<FieldSpec> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && !x.optString("field", "").isEmpty()) out.add(new FieldSpec(x));
        }
        return Collections.unmodifiableList(out);
    }

    private static String opt(JSONObject o, String key) {
        String s = o.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    private static String stripSlash(String s) {
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static void add(List<String> out, String s) {
        if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
    }

    private static void addAll(List<String> out, List<String> in) {
        for (String s : in) add(out, s);
    }
}
