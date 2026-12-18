package com.neon.tvcast;

public final class StreamQualityTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        StreamQuality q = new StreamQuality();
        q.sent(100, 450);
        check(q.update(100, false, false, true, 60) == StreamQuality.KEEP, "one pause");
        q.sent(600, 150);
        q.sent(1000, 100);
        check(q.update(1000, false, false, true, 60) == StreamQuality.CHANGE_RATE
                && q.level == 0 && q.rateLimited, "preserve resolution on network trouble");
        check(q.update(24000, false, false, true, 60) == 0, "avoid early upgrade");
        check(q.update(26000, false, false, true, 60) == StreamQuality.CHANGE_RATE
                && !q.adapted(), "restore original bitrate");
        check(q.update(33000, false, true, true, 60) == StreamQuality.CHANGE_FORMAT
                && q.level == 1, "prefer 720p60");
        q.reconfigured(33000);
        check(q.update(34000, false, true, false, 60) == 0, "cooldown");
        check(q.update(40000, false, true, false, 60) == StreamQuality.CHANGE_FORMAT
                && q.level == 2, "30 fps if still busy");
        q.reconfigured(40000);
        check(q.update(65000, false, false, false, 30) == 0, "failed upgrade backoff");
        check(q.update(90000, false, false, false, 30) == StreamQuality.CHANGE_FORMAT
                && q.level == 1, "step back to 720p60");
        q.reconfigured(90000);
        check(q.update(140000, false, false, false, 60) == StreamQuality.CHANGE_FORMAT
                && q.level == 0, "return to full resolution");

        StreamQuality hd = new StreamQuality();
        hd.update(1, false, true, false, 60);
        check(hd.level == 2, "native 720p goes to 30 directly");
        hd.reconfigured(100);
        hd.update(24000, true, false, false, 30);
        check(hd.update(26000, false, false, false, 30) == 0, "recent sync request");
        hd.update(49000, false, false, false, 30);
        check(!hd.adapted(), "recover native mode");

        StreamQuality occasional = new StreamQuality();
        occasional.update(100, false, true, false, 60);
        occasional.reconfigured(500);
        for (long t = 5000; t <= 25000; t += 5000) {
            occasional.sent(t, 55);
            occasional.update(t, false, false, false, 30);
        }
        check(occasional.update(25500, false, false, false, 30) == StreamQuality.CHANGE_FORMAT
                && !occasional.adapted(), "one small stall per window must not prevent recovery");

        StreamQuality smooth = new StreamQuality(1);
        check(smooth.level == 1 && !smooth.adapted(), "user 720p60 cap");
        smooth.update(500, false, true, false, 60);
        check(smooth.level == 2, "720p60 under load");
        smooth.reconfigured(1000);
        smooth.update(27000, false, false, false, 30);
        smooth.update(58000, false, false, false, 60);
        check(smooth.level == 1 && !smooth.adapted(), "recovery respects user cap");
        StreamQuality economy = new StreamQuality(2);
        economy.update(40000, false, false, false, 30);
        check(economy.level == 2 && !economy.adapted(), "user 720p30 cap");

        StreamQuality fixed = new StreamQuality();
        fixed.sent(500, 140);
        fixed.sent(800, 140);
        fixed.sent(1000, 140);
        check(fixed.update(1000, false, false, true, 60) == StreamQuality.CHANGE_RATE,
                "try changing bitrate before size");
        check(fixed.rateUnsupported(true, 60) == StreamQuality.CHANGE_FORMAT
                && !fixed.rateLimited && fixed.level == 1, "fixed bitrate encoder fallback");
        fixed.reconfigured(1000);
        check(fixed.update(26000, false, false, false, 60) == StreamQuality.CHANGE_FORMAT
                && !fixed.adapted(), "recover from fixed encoder fallback");

        StreamQuality intermittent = new StreamQuality();
        for (long time = 0; time <= 30000; time += 3000) {
            intermittent.sent(time, 180);
            check(intermittent.update(time, false, false, true, 60) == StreamQuality.KEEP,
                    "separated stalls do not accumulate");
        }
        System.out.println("StreamQuality OK: stalls, bitrate, resolution, recovery and backoff");
    }
}
