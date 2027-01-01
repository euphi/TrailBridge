package com.euphi.trailbridge;

import java.util.ArrayDeque;

/**
 * Notices early that the rider is leaving the route: further away than {@link #EARLY_M} and the distance
 * still growing. Distance alone would not do for so short a limit -- on a path running 30 m beside the
 * route the turn hints must stay -- and the direction of travel compared with the route's does not
 * either: where a road bends gently away from the path taken, the two differ by 10 to 20 degrees for a
 * long time (ride of 2027-01-01, km 33: with a limit of 30 degrees the warning would have come later
 * than with the plain 50 m).
 *
 * Measured per metre travelled, not per second, so speed, pauses and the rate of the fixes do not matter.
 */
final class RouteDrift {

    /** From this distance on leaving the route is believed (with a good fix). */
    static final double EARLY_M = 25;
    /** The growth is looked at over this distance travelled. */
    static final double WINDOW_M = 30;
    /** Metres further from the route per metre travelled: about 12 degrees between the two. */
    static final double GROWTH = 0.2;
    /** So many fixes in a row have to say so: one alone may be a stray one. */
    private static final int FIXES = 2;

    /** {lat, lon, metres travelled, distance to the route}; the first is WINDOW_M or more back. */
    private final ArrayDeque<double[]> trail = new ArrayDeque<>();
    private int growing = 0;
    private double leftAtM = Double.NEGATIVE_INFINITY;

    void reset() {
        trail.clear();
        growing = 0;
        leftAtM = Double.NEGATIVE_INFINITY;
    }

    /** Which way the rider has been going over the last 15 m or more, compass degrees; NaN if not known (yet). */
    double travelDeg() {
        double[] now = trail.peekLast();
        if (now == null) return Double.NaN;
        java.util.Iterator<double[]> it = trail.descendingIterator();
        while (it.hasNext()) {
            double[] p = it.next();
            double e = Geo.eastM(p[0], p[1], now[0], now[1]);
            double n = Geo.northM(p[0], now[0]);
            if (e * e + n * n >= 15 * 15) return Geo.bearingDeg(e, n);
        }
        return Double.NaN;
    }

    /**
     * @param offM      distance of this fix to the route
     * @param accuracyM accuracy of the fix as Android gives it, negative if unknown; a poor one raises the limit
     * @return whether the rider is leaving the route. Ends when the route is near again, or once the
     *         distance has not grown for {@link #WINDOW_M} (beside the route, or on the way back)
     */
    boolean leaving(double lat, double lon, double offM, double accuracyM) {
        double[] last = trail.peekLast();
        double travelledM = last == null ? 0 : last[2] + Geo.distanceM(last[0], last[1], lat, lon);
        trail.addLast(new double[]{lat, lon, travelledM, offM});
        double[] back = null;
        while (trail.size() > 1 && travelledM - trail.peekFirst()[2] >= WINDOW_M) back = trail.pollFirst();
        if (back != null) trail.addFirst(back);

        double limitM = Math.max(EARLY_M, 2 * accuracyM);
        boolean grows = back != null && offM > limitM && offM - back[3] >= GROWTH * (travelledM - back[2]);
        growing = grows ? growing + 1 : 0;
        if (growing >= FIXES) leftAtM = travelledM;
        return offM > limitM && travelledM - leftAtM < WINDOW_M;
    }
}
