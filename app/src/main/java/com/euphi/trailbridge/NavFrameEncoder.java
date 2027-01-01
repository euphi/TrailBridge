package com.euphi.trailbridge;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Encodes a NavState into the wire format defined in PROTOCOL.md. Keep the
 * two in sync -- this class IS the protocol, the .md file just explains it.
 */
public final class NavFrameEncoder {

    public static final int PROTOCOL_VERSION = 1;

    public static final int MSG_HELLO = 0x00;
    public static final int MSG_NAV_UPDATE = 0x01;
    public static final int MSG_NAV_NONE = 0x02;

    public static final int TAG_MANEUVER = 0x01;
    public static final int TAG_MANEUVER_DISTANCE_M = 0x02;
    public static final int TAG_ROUNDABOUT_EXIT = 0x03;
    public static final int TAG_STREET_NAME = 0x04;
    public static final int TAG_NEXT_MANEUVER = 0x05;
    public static final int TAG_NEXT_MANEUVER_DISTANCE_M = 0x06;
    public static final int TAG_NEXT_STREET_NAME = 0x07;
    public static final int TAG_REMAINING_DISTANCE_M = 0x08;
    public static final int TAG_REMAINING_TIME_S = 0x09;
    public static final int TAG_LANES = 0x0A;
    public static final int TAG_NEXT_LANES = 0x0B;
    public static final int TAG_LANE_DISTANCE_M = 0x0C;
    public static final int TAG_NEXT_LANE_DISTANCE_M = 0x0D;
    public static final int TAG_OVERVIEW_REVISION = 0x0E;
    public static final int TAG_COURSE = 0x0F;

    /** Comfortably under the 253 usable bytes of a 256-byte ATT_MTU, and
     *  still short if MTU negotiation hasn't finished when we first send. */
    private static final int MAX_STRING_BYTES = 48;

    private NavFrameEncoder() {
    }

    public static byte[] hello() {
        return new byte[]{PROTOCOL_VERSION, MSG_HELLO};
    }

    /** @param maxPayload largest frame the connection takes; the course is left out if it does not fit */
    public static byte[] encode(NavState s, int maxPayload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(PROTOCOL_VERSION);

        if (!s.navigating) {
            out.write(MSG_NAV_NONE);
            return out.toByteArray();
        }
        out.write(MSG_NAV_UPDATE);

        writeU8(out, TAG_MANEUVER, s.maneuver);
        writeU32(out, TAG_MANEUVER_DISTANCE_M, s.maneuverDistanceM);
        if (s.maneuver == Maneuver.ROUNDABOUT && s.roundaboutExit > 0) {
            writeU8(out, TAG_ROUNDABOUT_EXIT, s.roundaboutExit);
        }
        writeString(out, TAG_STREET_NAME, s.streetName);
        if (!s.lanes.isEmpty()) {
            writeLanes(out, TAG_LANES, s.lanes);
            writeU32(out, TAG_LANE_DISTANCE_M, s.laneDistanceM);
        }

        if (s.nextManeuver != Maneuver.NONE) {
            writeU8(out, TAG_NEXT_MANEUVER, s.nextManeuver);
            writeU32(out, TAG_NEXT_MANEUVER_DISTANCE_M, s.nextManeuverDistanceM);
            writeString(out, TAG_NEXT_STREET_NAME, s.nextStreetName);
            if (!s.nextLanes.isEmpty()) {
                writeLanes(out, TAG_NEXT_LANES, s.nextLanes);
                writeU32(out, TAG_NEXT_LANE_DISTANCE_M, s.nextLaneDistanceM);
            }
        }

        writeU32(out, TAG_REMAINING_DISTANCE_M, s.remainingDistanceM);
        writeU32(out, TAG_REMAINING_TIME_S, s.remainingTimeS);
        if (s.overviewRevision != 0) {
            writeU8(out, TAG_OVERVIEW_REVISION, s.overviewRevision);
        }
        byte[] course = s.course();
        if (course.length > 0 && out.size() + 2 + course.length <= maxPayload) {
            out.write(TAG_COURSE);
            out.write(course.length);
            out.write(course, 0, course.length);
        }

        return out.toByteArray();
    }

    private static void writeU8(ByteArrayOutputStream out, int tag, int value) {
        out.write(tag);
        out.write(1);
        out.write(value & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int tag, int value) {
        out.write(tag);
        out.write(4);
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    /** The string as UTF-8, cut to at most maxBytes. */
    static byte[] utf8(String value, int maxBytes) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            // Don't cut a multi-byte UTF-8 sequence in half: back up until we
            // land on a byte that isn't a continuation byte (10xxxxxx).
            int cut = maxBytes;
            while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
                cut--;
            }
            bytes = Arrays.copyOf(bytes, cut);
        }
        return bytes;
    }

    private static void writeString(ByteArrayOutputStream out, int tag, String value) {
        byte[] bytes = utf8(value, MAX_STRING_BYTES);
        out.write(tag);
        out.write(bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    /** 4 bytes per lane: primary/secondary/tertiary Maneuver code + ACTIVE flag, see PROTOCOL.md. */
    private static void writeLanes(ByteArrayOutputStream out, int tag, List<Lane> lanes) {
        out.write(tag);
        out.write(lanes.size() * 4);
        for (Lane l : lanes) {
            out.write(l.primary & 0xFF);
            out.write(l.secondary & 0xFF);
            out.write(l.tertiary & 0xFF);
            out.write(l.active ? 1 : 0);
        }
    }
}
