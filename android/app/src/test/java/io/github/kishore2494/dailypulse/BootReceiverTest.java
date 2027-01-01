package io.github.kishore2494.dailypulse;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Calendar;
import java.util.TimeZone;

public class BootReceiverTest {
    static long at(String zone, int y, int mo, int d, int h, int mi) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone(zone));
        c.clear(); c.set(y, mo - 1, d, h, mi);
        return c.getTimeInMillis();
    }

    @Test public void sevenInTheMorningStaysSevenInTheMorning() {
        String[] z = { "Asia/Kolkata", "Europe/London", "America/Los_Angeles", "Pacific/Kiritimati", "Asia/Kathmandu", "America/New_York" };
        for (String a : z) for (String b : z) for (int mo = 1; mo <= 12; mo++) for (int h : new int[] { 0, 7, 12, 23 })
            assertEquals(a + " to " + b + " month " + mo + " hour " + h, at(b, 2026, mo, 15, h, 30),
                BootReceiver.moved(at(a, 2026, mo, 15, h, 30), TimeZone.getTimeZone(a), TimeZone.getTimeZone(b)));
        // the day the clock changes in New York (8 March 2026, 02:00), seen from Kolkata
        assertEquals(at("America/New_York", 2026, 3, 8, 7, 0), BootReceiver.moved(at("Asia/Kolkata", 2026, 3, 8, 7, 0), TimeZone.getTimeZone("Asia/Kolkata"), TimeZone.getTimeZone("America/New_York")));
    }
}
