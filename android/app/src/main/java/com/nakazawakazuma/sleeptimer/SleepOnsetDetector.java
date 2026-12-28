package com.nakazawakazuma.sleeptimer;

import java.util.ArrayList;
import java.util.Collections;

/**
 * Decides when the user has fallen asleep from missed responses to gentle cues.
 * Pure Java: every method takes the current time, so it can be tested without a device.
 * See docs/reaction-check-design.md.
 */
final class SleepOnsetDetector {
    enum Action { NONE, CUE, ASLEEP, GAVE_UP }

    enum Phase { CALIBRATING, PRACTICE, WATCHING, DONE }

    static final long CALIBRATION_MS = 20_000;
    static final long PRACTICE_INTERVAL_MS = 12_000;
    static final int MAX_PRACTICE_CUES = 4;
    static final long CUE_GUARD_MS = 450;
    static final long RESPONSE_WINDOW_MS = 6_000;
    static final long CONFIRM_INTERVAL_MS = 20_000;
    static final long NOISE_HOLD_MS = 10_000;
    static final long MAX_NOISE_DEFER_MS = 120_000;
    static final double MIN_RESPONSE_MOTION = 0.35;
    static final double MAX_RESPONSE_MOTION = 1.5;

    private static final long NEVER = -1;

    private final long startedAt;
    private final long cueIntervalMs;
    private final int requiredMisses;
    private final int maxPracticeCues;
    private final ArrayList<Double> calibrationMotion = new ArrayList<>();

    private Phase phase = Phase.CALIBRATING;
    private double responseMotion = MAX_RESPONSE_MOTION;
    private long nextCueAt;
    private long pendingCueAt = NEVER;
    private long firstMissAt = NEVER;
    private long lastNoiseAt = NEVER;
    private int misses;
    private int practiceCues;

    SleepOnsetDetector(long now, int sensitivity, boolean limitPractice) {
        int level = Math.max(1, Math.min(5, sensitivity));
        startedAt = now;
        cueIntervalMs = (105 - level * 15) * 1000L;
        requiredMisses = level <= 2 ? 3 : 2;
        maxPracticeCues = limitPractice ? MAX_PRACTICE_CUES : Integer.MAX_VALUE;
    }

    /** Call about once a second. The caller must play a cue right away when this returns CUE. */
    Action tick(long now) {
        if (phase == Phase.DONE) return Action.NONE;

        if (phase == Phase.CALIBRATING) {
            if (now - startedAt < CALIBRATION_MS) return Action.NONE;
            responseMotion = responseMotionFrom(calibrationMotion);
            phase = Phase.PRACTICE;
            nextCueAt = now;
        }

        if (pendingCueAt != NEVER) {
            if (now - pendingCueAt <= RESPONSE_WINDOW_MS) return Action.NONE;
            Action missed = onMissed();
            if (missed != Action.NONE) return missed;
        }

        if (now < nextCueAt || deferForNoise(now)) return Action.NONE;

        pendingCueAt = now;
        if (phase == Phase.PRACTICE) practiceCues++;
        return Action.CUE;
    }

    /** @param delta change in acceleration since the previous sample, in m/s^2 */
    void onMotion(long now, double delta) {
        if (phase == Phase.CALIBRATING) {
            calibrationMotion.add(delta);
            return;
        }
        if (delta < responseMotion) return;
        // The cue's own vibration also shakes the phone.
        if (pendingCueAt != NEVER && now - pendingCueAt < CUE_GUARD_MS) return;
        // Practice must prove that the user noticed a cue, so unrelated motion does not count.
        if (phase == Phase.PRACTICE && pendingCueAt == NEVER) return;
        markAwake(now);
    }

    /** The user pressed the on-screen button. */
    void onExplicitResponse(long now) {
        if (phase == Phase.CALIBRATING || phase == Phase.DONE) return;
        markAwake(now);
    }

    void onNoise(long now) {
        lastNoiseAt = now;
    }

    /** Time of the first missed cue. Valid after ASLEEP. */
    long onsetAt() {
        return firstMissAt;
    }

    Phase phase() {
        return phase;
    }

    int misses() {
        return misses;
    }

    int requiredMisses() {
        return requiredMisses;
    }

    boolean waitingForResponse() {
        return pendingCueAt != NEVER;
    }

    int secondsUntilNextStep(long now) {
        long target = phase == Phase.CALIBRATING
            ? startedAt + CALIBRATION_MS
            : pendingCueAt != NEVER ? pendingCueAt + RESPONSE_WINDOW_MS : nextCueAt;
        return (int) Math.max(0, (target - now + 999) / 1000);
    }

    private Action onMissed() {
        long cueAt = pendingCueAt;
        pendingCueAt = NEVER;

        if (phase == Phase.PRACTICE) {
            if (practiceCues >= maxPracticeCues) {
                phase = Phase.DONE;
                return Action.GAVE_UP;
            }
            nextCueAt = cueAt + PRACTICE_INTERVAL_MS;
            return Action.NONE;
        }

        if (misses == 0) firstMissAt = cueAt;
        misses++;
        if (misses >= requiredMisses) {
            phase = Phase.DONE;
            return Action.ASLEEP;
        }
        nextCueAt = cueAt + CONFIRM_INTERVAL_MS;
        return Action.NONE;
    }

    private void markAwake(long now) {
        if (phase == Phase.DONE) return;
        phase = Phase.WATCHING;
        pendingCueAt = NEVER;
        firstMissAt = NEVER;
        misses = 0;
        nextCueAt = now + cueIntervalMs;
    }

    private boolean deferForNoise(long now) {
        return phase == Phase.WATCHING
            && lastNoiseAt != NEVER
            && now - lastNoiseAt < NOISE_HOLD_MS
            && now - nextCueAt < MAX_NOISE_DEFER_MS;
    }

    private static double responseMotionFrom(ArrayList<Double> samples) {
        if (samples.isEmpty()) return MIN_RESPONSE_MOTION;
        ArrayList<Double> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        double p95 = sorted.get((int) ((sorted.size() - 1) * 0.95));
        return Math.max(MIN_RESPONSE_MOTION, Math.min(MAX_RESPONSE_MOTION, p95 * 3));
    }
}
