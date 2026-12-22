package com.takparcels.plugin.layer;

/** A lat/lng box (WGS84 degrees). Plain math with no Android or ATAK types. */
public final class Extent {

    private static final double METERS_PER_DEGREE = 111320.0;

    public final double north, south, east, west;

    public Extent(double north, double south, double east, double west) {
        this.north = north;
        this.south = south;
        this.east = east;
        this.west = west;
    }

    /**
     * The box to load for a view: the view's corners, but never farther than {@code maxMeters}
     * from its center. The limit matters when the map is tilted, where the far corners can be
     * many kilometers away or in the sky.
     *
     * @param corners {lat, lng} pairs; null marks a corner that is not on the ground
     */
    public static Extent ofView(double lat, double lng, double[][] corners, double maxMeters) {
        double dLat = maxMeters / METERS_PER_DEGREE;
        double dLng = dLat / Math.max(0.01, Math.cos(Math.toRadians(lat)));
        double n = lat, s = lat, e = lng, w = lng;
        for (double[] c : corners) {
            if (c == null) {
                return new Extent(lat + dLat, lat - dLat, lng + dLng, lng - dLng);
            }
            n = Math.max(n, c[0]);
            s = Math.min(s, c[0]);
            e = Math.max(e, c[1]);
            w = Math.min(w, c[1]);
        }
        return new Extent(Math.min(n, lat + dLat), Math.max(s, lat - dLat),
                Math.min(e, lng + dLng), Math.max(w, lng - dLng));
    }

    /** This box grown on every side by {@code fraction} of its size. */
    public Extent pad(double fraction) {
        double dy = (north - south) * fraction, dx = (east - west) * fraction;
        return new Extent(north + dy, south - dy, east + dx, west - dx);
    }

    public boolean contains(Extent o) {
        return o.north <= north && o.south >= south && o.east <= east && o.west >= west;
    }
}
