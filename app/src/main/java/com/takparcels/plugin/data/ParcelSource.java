package com.takparcels.plugin.data;

import com.takparcels.plugin.model.ParcelRecord;

import java.util.List;

/** Where parcels come from: a live ArcGIS layer or a local SQLite file. */
public interface ParcelSource {

    /** Max results shown after search ranking. */
    int SEARCH_LIMIT = 100;

    /** Result of an extent query: the parcels drawn plus the true total in the view. */
    final class Result {
        public final List<ParcelRecord> parcels;
        public final int totalInView;
        public final boolean truncated;

        public Result(List<ParcelRecord> parcels, int totalInView) {
            this.parcels = parcels;
            this.totalInView = Math.max(totalInView, parcels.size());
            this.truncated = this.totalInView > parcels.size();
        }
    }

    /** One-time setup on a background thread (service discovery, opening files). Never throws. */
    void init();

    /** True when the source can answer queries (e.g. the local file exists). */
    boolean isAvailable();

    /** Short description for the status line, e.g. "2024 roll" or "offline file". */
    String describe();

    Result fetchInExtent(double north, double south, double east, double west) throws Exception;

    /** Region-wide text search, ranked best match first, at most {@link #SEARCH_LIMIT}. */
    List<ParcelRecord> search(String query) throws Exception;

    /** One parcel by id (and zone, when the region uses one), or null. */
    ParcelRecord fetchById(String id, String zone) throws Exception;

    void close();
}
