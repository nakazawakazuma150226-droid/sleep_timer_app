package com.nakazawakazuma.sleeptimer;

import android.content.Context;
import android.content.SharedPreferences;

/** Keeps the current nap on disk so the screen can catch up after being in the background. */
final class SessionStore {
    private static final String PREFS = "sleep_timer_session";
    private static final String PHASE_IDLE = "idle";
    private static final String PHASE_DETECTING = "detecting";
    private static final String PHASE_TIMER = "timer";
    private static final String PHASE_RINGING = "ringing";
    private static final long LATE_ALARM_GRACE_MS = 60_000;

    private final SharedPreferences prefs;

    SessionStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** @param alarmAt the insurance alarm, or 0 when insurance is off */
    void setDetecting(long startedAt, int durationMinutes, long insuranceSleepAt, long alarmAt) {
        prefs.edit()
            .putString("phase", PHASE_DETECTING)
            .putLong("detectStartedAt", startedAt)
            .putInt("durationMinutes", durationMinutes)
            .putLong("sleepAt", insuranceSleepAt)
            .putLong("alarmAt", alarmAt)
            .apply();
    }

    void setTimer(long sleepAt, long alarmAt) {
        prefs.edit()
            .putString("phase", PHASE_TIMER)
            .putLong("sleepAt", sleepAt)
            .putLong("alarmAt", alarmAt)
            .apply();
    }

    void setRinging() {
        prefs.edit().putString("phase", PHASE_RINGING).apply();
    }

    void clear() {
        prefs.edit().clear().apply();
    }

    void clearIfRinging() {
        if (PHASE_RINGING.equals(prefs.getString("phase", PHASE_IDLE))) clear();
    }

    String toJson() {
        return "{\"phase\":\"" + effectivePhase() + "\""
            + ",\"detectStartedAt\":" + prefs.getLong("detectStartedAt", 0)
            + ",\"sleepAt\":" + prefs.getLong("sleepAt", 0)
            + ",\"alarmAt\":" + prefs.getLong("alarmAt", 0)
            + ",\"durationMinutes\":" + prefs.getInt("durationMinutes", 0)
            + "}";
    }

    private String effectivePhase() {
        String phase = prefs.getString("phase", PHASE_IDLE);
        boolean alarmAhead = prefs.getLong("alarmAt", 0) + LATE_ALARM_GRACE_MS > System.currentTimeMillis();
        if (PHASE_DETECTING.equals(phase) && !SleepDetectionService.isRunning()) {
            // Detection was killed. The insurance alarm, if any, is still scheduled.
            return alarmAhead ? PHASE_TIMER : PHASE_IDLE;
        }
        if (PHASE_TIMER.equals(phase) && !alarmAhead) return PHASE_IDLE;
        if (PHASE_RINGING.equals(phase) && !AlarmRingService.isRunning()) return PHASE_IDLE;
        return phase;
    }
}
