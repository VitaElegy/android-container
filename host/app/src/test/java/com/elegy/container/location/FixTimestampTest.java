package com.elegy.container.location;

import static org.junit.Assert.*;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class FixTimestampTest {
    @Test public void callbackAndBothUtcFieldsUseTheGpsFixAcrossMidnight() {
        long anchor = 1_704_153_599_000L;
        VirtualLocationEngine engine = new VirtualLocationEngine(new VirtualLocationProfile.Builder("example.guest")
                .enabled(true).anchorWallMs(anchor).anchorElapsedNanos(1_000_000L).build());
        String[] utc = {"235959.23", "235959.24", "235959.99", "000000.00"};
        int i = 0;
        for (int delta : new int[]{239, 240, 999, 1000}) {
            long elapsed = 1_000_000L + 1_000_000L * delta + 999_999L;
            VirtualLocationEngine.Fix tick = engine.fixAt(elapsed);
            var gps = engine.locationForPush("gps", tick, i + 1);
            assertEquals(anchor + delta, gps.getTime());
            assertEquals(gps.getTime(), tick.timeMs);
            assertEquals(elapsed, gps.getElapsedRealtimeNanos());
            int matches = 0;
            for (String line : engine.nmea(tick)) {
                if (line.startsWith("$GPGGA,") || line.startsWith("$GPRMC,")) {
                    assertEquals(utc[i], line.split(",")[1]);
                    matches++;
                }
            }
            assertEquals(2, matches);
            i++;
        }
    }
}
