package com.euphi.trailbridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OsmAndStarterTest {

    /** OsmAnd whose map shows, and which takes commands, from a given time on. Time only passes in sleep(). */
    private static final class Fake implements OsmAndStarter.OsmAnd, OsmAndStarter.Clock {
        long now = 5_000;
        final long visibleFrom;
        final long visibleUntil;
        final long readyFrom;
        int commands = 0;
        boolean sentWhileHidden = false;

        Fake(long visibleFrom, long visibleUntil, long readyFrom) {
            this.visibleFrom = now + visibleFrom;
            this.visibleUntil = visibleUntil == Long.MAX_VALUE ? visibleUntil : now + visibleUntil;
            this.readyFrom = readyFrom == Long.MAX_VALUE ? readyFrom : now + readyFrom;
        }

        @Override
        public boolean isMapVisible() {
            return now >= visibleFrom && now < visibleUntil;
        }

        @Override
        public boolean navigate() {
            commands++;
            if (!isMapVisible()) sentWhileHidden = true;
            return now >= readyFrom;
        }

        @Override
        public long nowMs() {
            return now;
        }

        @Override
        public void sleep(long ms) {
            now += ms;
        }
    }

    private static final long NEVER = Long.MAX_VALUE;

    @Test
    public void startsAtOnceWhenTheMapIsAlreadyInFront() throws Exception {
        Fake f = new Fake(0, NEVER, 0);
        assertEquals(OsmAndStarter.Result.STARTED, OsmAndStarter.start(f, f));
        assertEquals(1, f.commands);
        assertEquals(5_000, f.now);
    }

    @Test
    public void waitsForTheMapAndSendsTheCommandOnlyOnce() throws Exception {
        Fake f = new Fake(4_000, NEVER, 0);
        assertEquals(OsmAndStarter.Result.STARTED, OsmAndStarter.start(f, f));
        assertEquals(1, f.commands);
        assertTrue(f.now - 5_000 < 4_000 + 2 * OsmAndStarter.POLL_MS);
    }

    @Test
    public void triesAgainWhileOsmAndIsStillLoading() throws Exception {
        Fake f = new Fake(1_000, NEVER, 6_000);
        assertEquals(OsmAndStarter.Result.STARTED, OsmAndStarter.start(f, f));
        assertTrue(f.commands > 1);
    }

    @Test
    public void neverStartsBehindAnotherApp() throws Exception {
        Fake f = new Fake(NEVER - 5_000, NEVER, 0);
        assertEquals(OsmAndStarter.Result.NOT_VISIBLE, OsmAndStarter.start(f, f));
        assertEquals(0, f.commands);
        assertTrue(f.now - 5_000 >= OsmAndStarter.TIMEOUT_MS);
    }

    @Test
    public void stopsSendingWhenTheRiderLeavesOsmAndAgain() throws Exception {
        Fake f = new Fake(1_000, 3_000, 10_000);
        assertEquals(OsmAndStarter.Result.REFUSED, OsmAndStarter.start(f, f));
        assertTrue(f.commands <= 3);
        assertEquals(false, f.sentWhileHidden);
    }

    @Test
    public void givesUpWhenOsmAndRefuses() throws Exception {
        Fake f = new Fake(0, NEVER, NEVER);
        assertEquals(OsmAndStarter.Result.REFUSED, OsmAndStarter.start(f, f));
        assertTrue(f.commands <= OsmAndStarter.TIMEOUT_MS / OsmAndStarter.RETRY_MS);
    }
}
