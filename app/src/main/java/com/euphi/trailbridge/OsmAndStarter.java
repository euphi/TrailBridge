package com.euphi.trailbridge;

/**
 * Starts a navigation in OsmAnd at a moment when OsmAnd can really take it over: with its map on the
 * screen. OsmAnd starts its location service only while it is in the foreground (Android does not let an
 * app start one from the background). Told to navigate behind TrailBridge, it does navigate, but gets
 * positions only as long as its map is looked at: with the display off it reports "GPS signal lost" every
 * 18 s (ride of 2027-01-01). Once started in front, the service keeps running with the display off.
 * Before its map has been opened, OsmAnd refuses the command altogether.
 *
 * So the activity brings OsmAnd to the front, and this waits for the map before it sends the command.
 * No Android classes in here, so that it can be tested on the JVM.
 */
final class OsmAndStarter {

    /** From the tap to giving up; a cold start of OsmAnd with large maps takes several seconds. */
    static final long TIMEOUT_MS = 20_000L;
    /** How often to look for the map. */
    static final long POLL_MS = 300L;
    /** After a refusal (OsmAnd still loading, or the plugin is not enabled there). */
    static final long RETRY_MS = 1_000L;

    enum Result {
        STARTED,
        /** The map never showed: OsmAnd did not come to the front, or a menu covers the map. */
        NOT_VISIBLE,
        /** The map was there, but OsmAnd did not take the route. */
        REFUSED
    }

    interface OsmAnd {
        boolean isMapVisible();

        /** @return whether OsmAnd took the command */
        boolean navigate();
    }

    interface Clock {
        long nowMs();

        void sleep(long ms) throws InterruptedException;
    }

    private OsmAndStarter() {
    }

    /** Blocks until OsmAnd has started or {@link #TIMEOUT_MS} is over. */
    static Result start(OsmAnd osmAnd, Clock clock) throws InterruptedException {
        long until = clock.nowMs() + TIMEOUT_MS;
        boolean seen = false;
        do {
            boolean visible = osmAnd.isMapVisible();
            if (visible) {
                seen = true;
                if (osmAnd.navigate()) return Result.STARTED;
            }
            clock.sleep(visible ? RETRY_MS : POLL_MS);
        } while (clock.nowMs() < until);
        return seen ? Result.REFUSED : Result.NOT_VISIBLE;
    }
}
