package com.takparcels.plugin.data;

import android.content.Context;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.model.ParcelRecord;

import java.util.List;

/**
 * Creates the {@link ParcelSource} named by {@code source.type} in region.json:
 * <ul>
 *   <li>{@code arcgis} – live layer only</li>
 *   <li>{@code sqlite} – offline file only</li>
 *   <li>{@code auto}   – the offline file when it is on the device, otherwise the live layer.
 *       The file is checked again on each request, so copying it in later just works.</li>
 * </ul>
 * With {@code source.sqlite.bundled} the offline file comes from inside the plugin APK.
 */
public final class Sources {

    private Sources() { }

    public static ParcelSource create(Context pluginContext, RegionConfig cfg) {
        switch (cfg.sourceType) {
            case "sqlite":
                return new SqliteParcelSource(pluginContext, cfg);
            case "auto":
                return new Auto(pluginContext, cfg);
            default:
                return new ArcGisParcelSource(cfg);
        }
    }

    private static final class Auto implements ParcelSource {
        private final SqliteParcelSource local;
        private final ArcGisParcelSource live;

        Auto(Context pluginContext, RegionConfig cfg) {
            local = new SqliteParcelSource(pluginContext, cfg);
            live = cfg.arcgisUrl != null ? new ArcGisParcelSource(cfg) : null;
        }

        private ParcelSource pick() {
            if (!local.isAvailable()) local.init();
            if (local.isAvailable() || live == null) return local;
            return live;
        }

        @Override public void init() {
            local.init();
            if (live != null && !local.isAvailable()) live.init();
        }
        @Override public boolean isAvailable() { return pick().isAvailable(); }
        @Override public String describe() { return pick().describe(); }
        @Override public Result fetchInExtent(double n, double s, double e, double w) throws Exception {
            return pick().fetchInExtent(n, s, e, w);
        }
        @Override public List<ParcelRecord> search(String q) throws Exception { return pick().search(q); }
        @Override public ParcelRecord fetchById(String id, String zone) throws Exception {
            return pick().fetchById(id, zone);
        }
        @Override public void close() {
            local.close();
            if (live != null) live.close();
        }
    }
}
