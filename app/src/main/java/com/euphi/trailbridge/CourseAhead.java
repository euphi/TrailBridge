package com.euphi.trailbridge;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The course of the route just ahead, for the BikeComputer to draw (PROTOCOL.md tag COURSE, 0x0F): the
 * next {@link #LENGTH_M} as a polyline seen from the rider, up = ahead. It shows what no instruction
 * says, where the route leaves what looks like "straight on": a gentle bend with a path branching off,
 * a new track that is missing on the map.
 *
 * Plain geometry, no Android dependencies.
 */
final class CourseAhead {

    /** That much of the route, measured along it. */
    static final double LENGTH_M = 200;
    /** The range of a point: metres to the side, metres behind and ahead (one byte each). */
    static final int SIDE_M = 127;
    static final int BEHIND_M = 50;
    static final int AHEAD_M = 255 - BEHIND_M;
    static final int MAX_POINTS = 30;
    /** What may be lost by leaving out points; more if MAX_POINTS would not do. */
    private static final double TOLERANCE_M = 1.5;

    static final byte[] NONE = new byte[0];

    private CourseAhead() {
    }

    /** Direction of the route at a distance along it, compass degrees. */
    static double directionDeg(GpxRoute route, double alongM) {
        double[] a = route.at(Math.max(0, Math.min(alongM - 5, route.totalM - 15)));
        double[] b = route.at(Math.min(route.totalM, Math.max(alongM + 10, 15)));
        return Geo.bearingDeg(Geo.eastM(a[0], a[1], b[0], b[1]), Geo.northM(a[0], b[0]));
    }

    /**
     * @param alongM     where on the route the line begins
     * @param lat,lon    the rider; the line begins exactly there when that is the point at alongM
     * @param headingDeg which way is up
     * @return two bytes per point, {@link #NONE} if nothing of the route is in range
     */
    static byte[] encode(GpxRoute route, double alongM, double lat, double lon, double headingDeg) {
        List<double[]> line = new ArrayList<>();
        double endM = Math.min(route.totalM, alongM + LENGTH_M);
        if (endM - alongM < 2) return NONE;
        double h = Math.toRadians(headingDeg);
        add(line, route.at(alongM), lat, lon, h);
        for (int i = 0; i < route.pointCount(); i++) {
            if (route.cum[i] > alongM && route.cum[i] < endM) {
                add(line, new double[]{route.lat[i], route.lon[i]}, lat, lon, h);
            }
        }
        add(line, route.at(endM), lat, lon, h);

        line = clip(line);
        if (line.size() < 2) return NONE;
        List<double[]> thin = line;
        for (double tol = TOLERANCE_M; ; tol *= 1.5) {
            thin = simplify(line, tol);
            if (thin.size() <= MAX_POINTS) break;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (double[] p : thin) {
            out.write((int) Math.round(p[0]));                  // int8
            out.write((int) Math.round(p[1]) + BEHIND_M);       // uint8
        }
        return out.toByteArray();
    }

    /** {right, ahead} in metres. */
    private static void add(List<double[]> line, double[] p, double lat, double lon, double h) {
        double e = Geo.eastM(lat, lon, p[0], p[1]);
        double n = Geo.northM(lat, p[0]);
        line.add(new double[]{e * Math.cos(h) - n * Math.sin(h), e * Math.sin(h) + n * Math.cos(h)});
    }

    /** The line from its first point in range (off the route it may begin outside) up to where it leaves it. */
    private static List<double[]> clip(List<double[]> line) {
        List<double[]> out = new ArrayList<>();
        for (double[] p : line) {
            if (Math.abs(p[0]) <= SIDE_M && p[1] >= -BEHIND_M && p[1] <= AHEAD_M) {
                out.add(p);
                continue;
            }
            if (out.isEmpty()) continue;
            double[] a = out.get(out.size() - 1);
            double t = Math.min(part(a[0], p[0], -SIDE_M, SIDE_M), part(a[1], p[1], -BEHIND_M, AHEAD_M));
            out.add(new double[]{a[0] + t * (p[0] - a[0]), a[1] + t * (p[1] - a[1])});
            break;
        }
        return out;
    }

    /** How much of the way from a (in range) to b stays within lo..hi. */
    private static double part(double a, double b, double lo, double hi) {
        if (b > hi) return (hi - a) / (b - a);
        if (b < lo) return (lo - a) / (b - a);
        return 1;
    }

    /** Douglas-Peucker. */
    private static List<double[]> simplify(List<double[]> line, double tol) {
        boolean[] keep = new boolean[line.size()];
        keep[0] = keep[line.size() - 1] = true;
        mark(line, 0, line.size() - 1, tol, keep);
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < keep.length; i++) if (keep[i]) out.add(line.get(i));
        return out;
    }

    private static void mark(List<double[]> line, int from, int to, double tol, boolean[] keep) {
        double[] a = line.get(from);
        double[] b = line.get(to);
        double dx = b[0] - a[0];
        double dy = b[1] - a[1];
        double len2 = dx * dx + dy * dy;
        int far = -1;
        double worst = tol;
        for (int i = from + 1; i < to; i++) {
            double[] p = line.get(i);
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2));
            double d = Math.hypot(p[0] - a[0] - t * dx, p[1] - a[1] - t * dy);
            if (d > worst) {
                worst = d;
                far = i;
            }
        }
        if (far < 0) return;
        keep[far] = true;
        mark(line, from, far, tol, keep);
        mark(line, far, to, tol, keep);
    }
}
