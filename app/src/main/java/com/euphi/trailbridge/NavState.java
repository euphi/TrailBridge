package com.euphi.trailbridge;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Everything we forward to the BikeComputer for one navigation snapshot.
 *
 * Built from OsmAnd's AppInfoParams.getTurnInfo() bundle (see OsmAndLink) plus
 * the top-level leftDistance/leftTime fields. Kept as a plain, comparable
 * value object so callers can cheaply decide "did anything worth sending
 * actually change" before triggering a BLE indicate (Meilenstein 2).
 */
public final class NavState {

    public final boolean navigating;

    public final int maneuver;              // Maneuver.* constant
    public final int maneuverDistanceM;      // distance to that maneuver, metres
    public final int roundaboutExit;         // only meaningful if maneuver == ROUNDABOUT
    public final String streetName;          // street/road for that maneuver
    public final List<Lane> lanes;           // lane guidance for that maneuver, left to right (often empty)
    public final int laneDistanceM;          // distance to where `lanes` applies -- NOT necessarily maneuverDistanceM, see PROTOCOL.md

    public final int nextManeuver;           // the maneuver after this one
    public final int nextManeuverDistanceM;  // distance from THAT maneuver to the one after
    public final String nextStreetName;
    public final List<Lane> nextLanes;       // lane guidance for nextManeuver
    public final int nextLaneDistanceM;      // distance to where `nextLanes` applies

    public final int remainingDistanceM;     // to destination
    public final int remainingTimeS;         // to destination

    /** Revision of the route overview these distances belong to, 0 = there is none (PROTOCOL.md "Streckenübersicht-Service"). */
    public final int overviewRevision;

    /** The line of the route just ahead as it goes out, empty = none (CourseAhead, PROTOCOL.md tag COURSE). */
    private final byte[] course;

    public static final NavState NONE = new NavState(
            false, Maneuver.NONE, 0, 0, "", Collections.emptyList(), 0,
            Maneuver.NONE, 0, "", Collections.emptyList(), 0, 0, 0);

    public NavState(boolean navigating, int maneuver, int maneuverDistanceM, int roundaboutExit,
                     String streetName, List<Lane> lanes, int laneDistanceM,
                     int nextManeuver, int nextManeuverDistanceM,
                     String nextStreetName, List<Lane> nextLanes, int nextLaneDistanceM,
                     int remainingDistanceM, int remainingTimeS) {
        this(navigating, maneuver, maneuverDistanceM, roundaboutExit, streetName, lanes, laneDistanceM,
                nextManeuver, nextManeuverDistanceM, nextStreetName, nextLanes, nextLaneDistanceM,
                remainingDistanceM, remainingTimeS, 0, CourseAhead.NONE);
    }

    private NavState(boolean navigating, int maneuver, int maneuverDistanceM, int roundaboutExit,
                     String streetName, List<Lane> lanes, int laneDistanceM,
                     int nextManeuver, int nextManeuverDistanceM,
                     String nextStreetName, List<Lane> nextLanes, int nextLaneDistanceM,
                     int remainingDistanceM, int remainingTimeS, int overviewRevision, byte[] course) {
        this.navigating = navigating;
        this.maneuver = maneuver;
        this.maneuverDistanceM = maneuverDistanceM;
        this.roundaboutExit = roundaboutExit;
        this.streetName = streetName == null ? "" : streetName;
        this.lanes = lanes == null ? Collections.emptyList() : lanes;
        this.laneDistanceM = laneDistanceM;
        this.nextManeuver = nextManeuver;
        this.nextManeuverDistanceM = nextManeuverDistanceM;
        this.nextStreetName = nextStreetName == null ? "" : nextStreetName;
        this.nextLanes = nextLanes == null ? Collections.emptyList() : nextLanes;
        this.nextLaneDistanceM = nextLaneDistanceM;
        this.remainingDistanceM = remainingDistanceM;
        this.remainingTimeS = remainingTimeS;
        this.overviewRevision = overviewRevision;
        this.course = course;
    }

    /** The same snapshot, marked as belonging to this revision of the route overview. */
    public NavState withOverviewRevision(int revision) {
        return new NavState(navigating, maneuver, maneuverDistanceM, roundaboutExit, streetName, lanes,
                laneDistanceM, nextManeuver, nextManeuverDistanceM, nextStreetName, nextLanes,
                nextLaneDistanceM, remainingDistanceM, remainingTimeS, revision, course);
    }

    /** The same snapshot with the line of the route ahead. */
    public NavState withCourse(byte[] line) {
        return new NavState(navigating, maneuver, maneuverDistanceM, roundaboutExit, streetName, lanes,
                laneDistanceM, nextManeuver, nextManeuverDistanceM, nextStreetName, nextLanes,
                nextLaneDistanceM, remainingDistanceM, remainingTimeS, overviewRevision, line.clone());
    }

    /** Two bytes per point, empty if there is no line. */
    public byte[] course() {
        return course.clone();
    }

    /**
     * True if this differs from other in a way the BikeComputer display would
     * actually need to react to. Distance ticking down by a metre or ETA
     * ticking down by a second is deliberately NOT "changed" here -- that's
     * what the heartbeat resend is for (Meilenstein 2); this is for deciding
     * when to send an out-of-band update immediately.
     */
    public boolean differsMeaningfullyFrom(NavState other) {
        if (other == null) return true;
        return navigating != other.navigating
                || maneuver != other.maneuver
                || roundaboutExit != other.roundaboutExit
                || !streetName.equals(other.streetName)
                || nextManeuver != other.nextManeuver
                || !nextStreetName.equals(other.nextStreetName)
                // a jump of >15m in one poll tick means a route recalculation,
                // not just us getting closer -- worth an immediate resend.
                || Math.abs(maneuverDistanceM - other.maneuverDistanceM) > 15;
    }

    @Override
    public String toString() {
        if (!navigating) return "NavState{no active route}";
        String s = "NavState{" + Maneuver.name(maneuver) + " in " + maneuverDistanceM + "m";
        if (maneuver == Maneuver.ROUNDABOUT) {
            s += " (exit " + roundaboutExit + ")";
        }
        s += " on \"" + streetName + "\"";
        if (!lanes.isEmpty()) {
            s += ", lanes " + lanes + " in " + laneDistanceM + "m";
        }
        s += ", then " + Maneuver.name(nextManeuver)
                + " in " + nextManeuverDistanceM + "m on \"" + nextStreetName + "\"";
        if (!nextLanes.isEmpty()) {
            s += ", lanes " + nextLanes + " in " + nextLaneDistanceM + "m";
        }
        s += ", " + remainingDistanceM + "m / " + remainingTimeS + "s to destination}";
        return s;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof NavState)) return false;
        NavState n = (NavState) o;
        return navigating == n.navigating && maneuver == n.maneuver
                && maneuverDistanceM == n.maneuverDistanceM && roundaboutExit == n.roundaboutExit
                && streetName.equals(n.streetName) && lanes.equals(n.lanes)
                && laneDistanceM == n.laneDistanceM
                && nextManeuver == n.nextManeuver
                && nextManeuverDistanceM == n.nextManeuverDistanceM
                && nextStreetName.equals(n.nextStreetName) && nextLanes.equals(n.nextLanes)
                && nextLaneDistanceM == n.nextLaneDistanceM
                && remainingDistanceM == n.remainingDistanceM && remainingTimeS == n.remainingTimeS
                && overviewRevision == n.overviewRevision && Arrays.equals(course, n.course);
    }

    @Override
    public int hashCode() {
        return Objects.hash(navigating, maneuver, maneuverDistanceM, roundaboutExit, streetName,
                lanes, laneDistanceM, nextManeuver, nextManeuverDistanceM, nextStreetName, nextLanes,
                nextLaneDistanceM, remainingDistanceM, remainingTimeS, overviewRevision, Arrays.hashCode(course));
    }
}
