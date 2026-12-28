package com.nakazawakazuma.sleeptimer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.nakazawakazuma.sleeptimer.SleepOnsetDetector.Action;
import com.nakazawakazuma.sleeptimer.SleepOnsetDetector.Phase;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class SleepOnsetDetectorTest {
    private static final double TAP = 2.0;

    /** Runs a detector second by second; the user answers cues until asleepAt. */
    private static final class Nap {
        final SleepOnsetDetector detector;
        final List<Long> cues = new ArrayList<>();
        long now;
        long endedAt = -1;
        Action end = Action.NONE;

        Nap(int sensitivity, boolean limitPractice) {
            detector = new SleepOnsetDetector(0, sensitivity, limitPractice);
        }

        Nap run(long untilMs, long asleepAt) {
            while (now < untilMs && end == Action.NONE) {
                now += 1000;
                detector.onMotion(now, 0.02);
                Action action = detector.tick(now);
                if (action == Action.CUE) {
                    cues.add(now);
                    detector.onMotion(now + 100, 5.0); // the cue's own vibration
                    if (now < asleepAt) detector.onMotion(now + 900, TAP);
                } else if (action != Action.NONE) {
                    end = action;
                    endedAt = now;
                }
            }
            return this;
        }
    }

    @Test
    public void personWhoKeepsRespondingIsNeverAsleep() {
        for (int sensitivity = 1; sensitivity <= 5; sensitivity++) {
            Nap nap = new Nap(sensitivity, true).run(3 * 3_600_000L, Long.MAX_VALUE);
            assertEquals(Action.NONE, nap.end);
        }
    }

    @Test
    public void onsetIsTheFirstMissedCue() {
        long asleepAt = 10 * 60_000;
        for (int sensitivity = 1; sensitivity <= 5; sensitivity++) {
            Nap nap = new Nap(sensitivity, true).run(3_600_000, asleepAt);
            assertEquals(Action.ASLEEP, nap.end);
            long firstMissed = nap.cues.stream().filter(t -> t >= asleepAt).findFirst().get();
            assertEquals(firstMissed, nap.detector.onsetAt());
            long interval = (105 - sensitivity * 15) * 1000L;
            assertTrue(nap.detector.onsetAt() - asleepAt <= interval + 2000);
        }
    }

    @Test
    public void higherSensitivityDetectsSooner() {
        long previous = Long.MAX_VALUE;
        for (int sensitivity = 1; sensitivity <= 5; sensitivity++) {
            // Asleep right after the practice cue, so only the settings differ.
            Nap nap = new Nap(sensitivity, true).run(3_600_000, 21_000);
            assertEquals(Action.ASLEEP, nap.end);
            assertTrue(nap.endedAt < previous);
            previous = nap.endedAt;
        }
    }

    @Test
    public void unansweredPracticeIsNotSleep() {
        Nap nap = new Nap(5, true).run(3_600_000, 0);
        assertEquals(Action.GAVE_UP, nap.end);
        assertEquals(SleepOnsetDetector.MAX_PRACTICE_CUES, nap.cues.size());
    }

    @Test
    public void practiceContinuesWhenThereIsNoInsurance() {
        Nap nap = new Nap(5, false).run(600_000, 0);
        assertEquals(Action.NONE, nap.end);
        assertEquals(Phase.PRACTICE, nap.detector.phase());
        assertTrue(nap.cues.size() > SleepOnsetDetector.MAX_PRACTICE_CUES);
    }

    @Test
    public void movingAfterOneMissStartsOver() {
        Nap nap = new Nap(3, true).run(60_000, 60_000);
        while (nap.detector.misses() == 0) nap.run(nap.now + 1000, 60_000);
        nap.detector.onMotion(nap.now + 1, TAP);
        assertEquals(0, nap.detector.misses());
        assertEquals(Action.NONE, nap.end);
    }

    @Test
    public void screenButtonCountsAsResponse() {
        SleepOnsetDetector detector = new SleepOnsetDetector(0, 3, true);
        assertEquals(Action.CUE, detector.tick(20_000));
        detector.onExplicitResponse(22_000);
        assertEquals(Phase.WATCHING, detector.phase());
    }

    @Test
    public void constantNoiseOnlyDelaysACueForTwoMinutes() {
        SleepOnsetDetector detector = new SleepOnsetDetector(0, 3, true);
        detector.tick(20_000);
        detector.onExplicitResponse(21_000);
        long cueAt = -1;
        for (long now = 22_000; now < 600_000 && cueAt < 0; now += 1000) {
            detector.onNoise(now);
            if (detector.tick(now) == Action.CUE) cueAt = now;
        }
        assertEquals(21_000 + 60_000 + SleepOnsetDetector.MAX_NOISE_DEFER_MS, cueAt);
    }

    @Test
    public void restlessCalibrationStillAcceptsAFirmTap() {
        SleepOnsetDetector detector = new SleepOnsetDetector(0, 3, true);
        for (int i = 0; i < 100; i++) detector.onMotion(i * 100, 4.0);
        assertEquals(Action.CUE, detector.tick(20_000));
        detector.onMotion(21_000, TAP);
        assertEquals(Phase.WATCHING, detector.phase());
    }
}
