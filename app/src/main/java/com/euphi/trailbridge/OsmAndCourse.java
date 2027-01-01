package com.euphi.trailbridge;

/**
 * The course ahead (see {@link CourseAhead}) while OsmAnd navigates. OsmAnd's interface does not hand out
 * the line it follows, but TrailBridge has the route if it came from here. So this follows the loaded route
 * alongside and adds its line to OsmAnd's instructions -- only as long as the two agree on the distance
 * that is left: another destination, or a way OsmAnd has worked out anew, would show the wrong line.
 */
final class OsmAndCourse {

    /** The distances left may differ by this much, or this share of them. */
    static final double AGREE_M = 100;
    static final double AGREE_SHARE = 0.02;

    private final RouteNavigator follower;
    private RouteNavigator.Result last;

    OsmAndCourse(GpxRoute route) {
        follower = new RouteNavigator(route);
    }

    void onFix(double lat, double lon, double speedMs, double accuracyM) {
        last = follower.onFix(lat, lon, speedMs, accuracyM, 0);     // payload 0: no elevation profile
    }

    NavState addTo(NavState osmAnd) {
        if (!osmAnd.navigating || last == null || last.offRoute) return osmAnd;
        double differs = Math.abs(osmAnd.remainingDistanceM - last.nav.remainingDistanceM);
        if (differs > Math.max(AGREE_M, AGREE_SHARE * osmAnd.remainingDistanceM)) return osmAnd;
        return osmAnd.withCourse(last.nav.course());
    }
}
