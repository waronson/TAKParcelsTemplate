package com.takparcels.plugin.overlay;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns parcel rings into line segments draped on the terrain, for {@link HiddenOutlines}.
 *
 * Segments are flat arrays of lng, lat, altitude: two points (six numbers) per segment.
 */
final class OutlineGeometry {

    /** Height of the ground at a position, NaN when unknown. */
    interface Terrain {
        double elevation(double lat, double lng);
    }

    /** Longer edges are split, so that they follow the ground instead of cutting through hills. */
    private static final double MAX_SEGMENT_METERS = 50;
    private static final int MAX_SPLIT = 200;
    private static final double METERS_PER_DEGREE = 111_320;

    /** Just above the ground, so an outline in plain sight does not count as hidden by it. */
    private static final double LIFT_METERS = 1;

    private OutlineGeometry() { }

    /** The edges of all rings ([lat, lng] points). An edge shared by two parcels comes once. */
    static double[] segments(Iterable<List<double[]>> rings) {
        double[] out = new double[6 * 1024];
        int n = 0;
        Set<Long> seen = new HashSet<>();
        for (List<double[]> ring : rings) {
            if (ring == null || ring.size() < 3) continue;
            double[] a = ring.get(ring.size() - 1);
            for (double[] b : ring) {
                long ka = pointKey(a[0], a[1]), kb = pointKey(b[0], b[1]);
                // The same edge runs the other way in the neighboring parcel.
                if (ka != kb && seen.add(Math.min(ka, kb) * 1_000_003L + Math.max(ka, kb))) {
                    int parts = parts(a, b);
                    if (n + parts * 6 > out.length) {
                        out = Arrays.copyOf(out, Math.max(out.length * 2, n + parts * 6));
                    }
                    for (int i = 0; i < parts; i++) {
                        n = put(out, n, a, b, (double) i / parts);
                        n = put(out, n, a, b, (double) (i + 1) / parts);
                    }
                }
                a = b;
            }
        }
        return Arrays.copyOf(out, n);
    }

    private static int parts(double[] a, double[] b) {
        double north = (b[0] - a[0]) * METERS_PER_DEGREE;
        double east = (b[1] - a[1]) * METERS_PER_DEGREE * Math.cos(Math.toRadians(a[0]));
        double parts = Math.ceil(Math.hypot(north, east) / MAX_SEGMENT_METERS);
        return (int) Math.max(1, Math.min(MAX_SPLIT, parts));
    }

    private static int put(double[] out, int n, double[] a, double[] b, double t) {
        out[n] = a[1] + (b[1] - a[1]) * t;
        out[n + 1] = a[0] + (b[0] - a[0]) * t;
        return n + 3;
    }

    /** Position rounded to about 1 cm. */
    private static long pointKey(double lat, double lng) {
        return Math.round(lat * 1e7) * 4_000_000_007L + Math.round(lng * 1e7);
    }

    /**
     * Sets every point's altitude from the terrain.
     *
     * @return the largest change in meters
     */
    static double drape(double[] segments, Terrain terrain) {
        Map<Long, Double> known = new HashMap<>();   // corners are shared by several segments
        double change = 0;
        for (int i = 0; i < segments.length; i += 3) {
            long key = pointKey(segments[i + 1], segments[i]);
            Double altitude = known.get(key);
            if (altitude == null) {
                double ground = terrain.elevation(segments[i + 1], segments[i]);
                altitude = (Double.isNaN(ground) ? 0 : ground) + LIFT_METERS;
                known.put(key, altitude);
            }
            change = Math.max(change, Math.abs(altitude - segments[i + 2]));
            segments[i + 2] = altitude;
        }
        return change;
    }
}
