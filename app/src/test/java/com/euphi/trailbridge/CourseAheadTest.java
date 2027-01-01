package com.euphi.trailbridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

public class CourseAheadTest {

    /** {right, ahead} per point, as the firmware reads it. */
    static int[][] decode(byte[] b) {
        assertEquals(0, b.length % 2);
        int[][] out = new int[b.length / 2][];
        for (int i = 0; i < out.length; i++) out[i] = new int[]{b[2 * i], (b[2 * i + 1] & 0xFF) - 50};
        return out;
    }

    private static int[][] at(GpxRoute r, double alongM) {
        double[] p = r.at(alongM);
        return decode(CourseAhead.encode(r, alongM, p[0], p[1], CourseAhead.directionDeg(r, alongM)));
    }

    private static void assertPoint(int right, int ahead, int[] p) {
        assertEquals(right, p[0], 1);
        assertEquals(ahead, p[1], 1);
    }

    @Test
    public void straightAheadIsTwoPointsWhateverTheCompassSays() {
        for (double[] to : new double[][]{{0, 1000}, {1000, 0}, {-700, -700}, {500, -800}}) {
            int[][] c = at(Routes.polyline(new double[][]{{0, 0}, to}, null), 300);
            assertEquals(2, c.length);
            assertPoint(0, 0, c[0]);
            assertPoint(0, 200, c[1]);
        }
    }

    @Test
    public void rightIsRight() {
        GpxRoute r = Routes.polyline(new double[][]{{0, 0}, {500, 0}, {500, -500}}, null);     // east, then south
        int[][] c = at(r, 400);
        assertEquals(3, c.length);
        assertPoint(0, 100, c[1]);
        assertPoint(100, 100, c[2]);
    }

    @Test
    public void aGentleBendIsKept() {
        // 25 degrees to the left within 80 m: no instruction, but it has to be seen
        double a = Math.toRadians(25);
        GpxRoute r = Routes.polyline(new double[][]{{0, 0}, {0, 100}, {-7, 140}, {-7 - 300 * Math.sin(a), 140 + 300 * Math.cos(a)}}, null);
        int[][] c = at(r, 60);
        assertTrue(c[c.length - 1][0] < -50);
        assertTrue(c.length >= 3 && c.length <= 5);
    }

    @Test
    public void theLineEndsAtTheEdgeOfItsRange() {
        int[][] c = at(Routes.polyline(new double[][]{{0, 0}, {0, 200}, {600, 200}}, null), 180);     // 20 m, then right
        assertPoint(127, 20, c[c.length - 1]);
        c = at(Routes.polyline(new double[][]{{0, 0}, {0, 200}, {4, 200}, {4, -300}}, null), 180);    // hairpin
        assertPoint(4, -50, c[c.length - 1]);
    }

    @Test
    public void aWildRouteStillFits() {
        double[][] zigzag = new double[101][];
        for (int i = 0; i < zigzag.length; i++) zigzag[i] = new double[]{i % 2 == 0 ? 0 : 10, i * 3};
        byte[] b = CourseAhead.encode(Routes.polyline(zigzag, null), 0, Routes.lat(0), Routes.lon(0), 0);
        assertTrue(b.length >= 4 && b.length <= 2 * CourseAhead.MAX_POINTS);
    }

    @Test
    public void nothingAtTheDestinationOrFarAway() {
        GpxRoute r = Routes.polyline(new double[][]{{0, 0}, {0, 1000}}, null);
        assertEquals(0, CourseAhead.encode(r, 999, Routes.lat(999), Routes.lon(0), 0).length);
        assertEquals(0, CourseAhead.encode(r, 500, Routes.lat(500), Routes.lon(400), 0).length);
    }

    @Test
    public void offTheRouteItShowsWhereTheRouteIs() {
        // the route goes north, the rider north-east: the route is to the left, going away to the left
        RouteNavigator n = new RouteNavigator(Routes.navRoute(new double[][]{{0, 0}, {0, 2000}}, null));
        RouteNavigator.Result r = null;
        for (int i = 0; i <= 12; i++) r = n.onFix(Routes.lat(500 + i * 5), Routes.lon(i * 5), 7, 4, 253);
        assertTrue(r.offRoute);
        int[][] c = decode(r.nav.course());
        assertPoint(-42, -42, c[0]);                                // 60 m west of the rider, who looks north-east
        assertEquals(-127, c[c.length - 1][0], 1);
        // straight away from it there is nothing in range
        n = new RouteNavigator(Routes.navRoute(new double[][]{{0, 0}, {0, 2000}}, null));
        for (int e = 0; e <= 84; e += 7) r = n.onFix(Routes.lat(500), Routes.lon(e), 7, 4, 253);
        assertEquals(0, r.nav.course().length);
    }

    @Test
    public void goesOutAsTheLastTagIfItFits() {
        NavState s = new NavState(true, Maneuver.STRAIGHT, 5, 0, "", Collections.<Lane>emptyList(), 0,
                Maneuver.NONE, 0, "", Collections.<Lane>emptyList(), 0, 10, 3);
        byte[] plain = NavFrameEncoder.encode(s, 253);
        byte[] line = {0, 50, -12, (byte) 250};
        byte[] with = NavFrameEncoder.encode(s.withCourse(line).withOverviewRevision(7).withOverviewRevision(0), 253);
        byte[] want = java.util.Arrays.copyOf(plain, plain.length + 6);
        System.arraycopy(new byte[]{0x0F, 4, 0, 50, -12, (byte) 250}, 0, want, plain.length, 6);
        assertArrayEquals(want, with);
        assertArrayEquals(plain, NavFrameEncoder.encode(s.withCourse(line), plain.length + 5));
    }

    @Test
    public void osmAndGetsTheLineWhileItFollowsTheSameRoute() {
        GpxRoute r = Routes.navRoute(new double[][]{{0, 0}, {0, 3000}}, null);
        OsmAndCourse c = new OsmAndCourse(r);
        assertEquals(0, c.addTo(osmAnd(2500)).course().length);                     // no position yet
        c.onFix(Routes.lat(500), Routes.lon(2), 5, 4);
        assertTrue(c.addTo(osmAnd(2540)).course().length > 0);
        assertEquals(0, c.addTo(osmAnd(2900)).course().length);                     // another way, or destination
        assertEquals(NavState.NONE, c.addTo(NavState.NONE));
        c.onFix(Routes.lat(500), Routes.lon(200), 5, 4);
        assertEquals(0, c.addTo(osmAnd(2500)).course().length);                     // off the route
    }

    private static NavState osmAnd(int remainingM) {
        return new NavState(true, Maneuver.TURN_LEFT, 120, 0, "", Collections.<Lane>emptyList(), 0,
                Maneuver.NONE, 0, "", Collections.<Lane>emptyList(), 0, remainingM, 600);
    }
}
