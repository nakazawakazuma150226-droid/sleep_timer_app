package com.nakazawakazuma.sleeptimer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;

public class SleepDetectionService extends Service implements SensorEventListener {
    static final String ACTION_START = "com.nakazawakazuma.sleeptimer.DETECTION_START";
    static final String ACTION_RESPOND = "com.nakazawakazuma.sleeptimer.DETECTION_RESPOND";
    static final String ACTION_STOP = "com.nakazawakazuma.sleeptimer.DETECTION_STOP";
    static final String ACTION_UPDATE = "com.nakazawakazuma.sleeptimer.DETECTION_UPDATE";
    static final String EXTRA_PAYLOAD = "payload";
    static final String EXTRA_DURATION_MINUTES = "durationMinutes";
    static final String EXTRA_SENSITIVITY = "sensitivity";
    static final String EXTRA_CUE_TYPE = "cueType";
    static final String EXTRA_FALLBACK_ENABLED = "fallbackEnabled";
    static final String EXTRA_ALARM_TONE = "alarmTone";
    static final String EXTRA_ALARM_URI = "alarmUri";

    private static final String CHANNEL_ID = "sleep_timer_detection";
    private static final int NOTIFICATION_ID = 150227;
    private static final long INSURANCE_MS = 30 * 60_000L;
    private static final long WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60_000L;
    private static final long MIN_ALARM_LEAD_MS = 5_000;
    private static final int SAMPLE_RATE = 8000;
    private static final int NOISE_WINDOW_SECONDS = 5;

    private static volatile boolean running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Double> audioHistory = new ArrayDeque<>();
    private final ArrayList<Double> calibrationAudio = new ArrayList<>();
    private final Runnable monitorTick = this::onMonitorTick;

    private SensorManager sensorManager;
    private volatile AudioRecord audioRecord;
    private volatile boolean recording;
    private volatile double audioLevel;
    private double peakMotion;
    private float[] lastAcceleration;
    private PowerManager.WakeLock wakeLock;
    private CuePlayer cuePlayer;
    private SessionStore session;
    private SleepOnsetDetector detector;

    private int durationMinutes;
    private String cueType;
    private String alarmTone;
    private String alarmUri;
    private boolean insuranceEnabled;
    private long detectionStartedAt;
    private double baselineAudio;

    static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        session = new SessionStore(this);
        cuePlayer = new CuePlayer(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_RESPOND.equals(action)) {
            if (detector == null) {
                stopSelf();
            } else {
                detector.onExplicitResponse(SystemClock.elapsedRealtime());
            }
            return START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            // The insurance alarm is already scheduled while detecting, so stopping must cancel it too.
            AlarmScheduler.cancel(this);
            session.clear();
            sendUpdate("stopped", "検知を停止しました", 0, 0);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!ACTION_START.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        durationMinutes = intent.getIntExtra(EXTRA_DURATION_MINUTES, 30);
        int sensitivity = intent.getIntExtra(EXTRA_SENSITIVITY, 3);
        cueType = intent.getStringExtra(EXTRA_CUE_TYPE);
        alarmTone = intent.getStringExtra(EXTRA_ALARM_TONE);
        if (alarmTone == null) alarmTone = "system";
        alarmUri = intent.getStringExtra(EXTRA_ALARM_URI);
        insuranceEnabled = intent.getBooleanExtra(EXTRA_FALLBACK_ENABLED, true);

        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification("睡眠検知中", "合図への反応を端末内だけで確認しています"));
        startDetection(sensitivity);
        // A microphone service cannot be restarted from the background, so the insurance alarm covers a kill.
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopDetection();
        cuePlayer.release();
        super.onDestroy();
    }

    private void startDetection(int sensitivity) {
        stopDetection();
        audioHistory.clear();
        calibrationAudio.clear();
        baselineAudio = 0;
        peakMotion = 0;
        lastAcceleration = null;

        if (!startMotionSensor()) {
            handleDetectionError("動きセンサーを使えないため検知できません");
            return;
        }
        running = true;
        acquireWakeLock();
        startAudioMeter();

        detectionStartedAt = SystemClock.elapsedRealtime();
        detector = new SleepOnsetDetector(detectionStartedAt, sensitivity, insuranceEnabled);

        // Schedule first: this alarm survives even if the system kills detection.
        long now = System.currentTimeMillis();
        long insuranceAlarmAt = 0;
        if (insuranceEnabled) {
            insuranceAlarmAt = now + INSURANCE_MS + durationMinutes * 60_000L;
            AlarmScheduler.schedule(this, insuranceAlarmAt, durationMinutes, alarmTone, alarmUri);
        } else {
            AlarmScheduler.cancel(this);
        }
        session.setDetecting(now, durationMinutes, now + INSURANCE_MS, insuranceAlarmAt);

        handler.post(monitorTick);
    }

    private void stopDetection() {
        running = false;
        detector = null;
        handler.removeCallbacks(monitorTick);
        stopAudioMeter();
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void acquireWakeLock() {
        PowerManager powerManager = getSystemService(PowerManager.class);
        if (powerManager == null) return;
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepTimer:detection");
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
    }

    private boolean startMotionSensor() {
        sensorManager = getSystemService(SensorManager.class);
        if (sensorManager == null) return false;
        Sensor accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        // A tap is a short spike, so the slower default rate would miss it.
        return accelerometer != null
            && sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME);
    }

    /** The microphone only postpones cues while it is noisy, so detection goes on without it. */
    private void startAudioMeter() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;

        int minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuffer <= 0) return;

        int bufferSize = Math.max(minBuffer, SAMPLE_RATE / 2);
        AudioRecord recorder;
        try {
            recorder = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            );
        } catch (RuntimeException e) {
            return;
        }
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            return;
        }

        audioRecord = recorder;
        recording = true;
        new Thread(() -> readAudioLoop(recorder, bufferSize), "SleepAudioMeter").start();
    }

    private void readAudioLoop(AudioRecord recorder, int bufferSize) {
        short[] buffer = new short[bufferSize / 2];
        try {
            recorder.startRecording();
            while (recording && recorder == audioRecord) {
                int read = recorder.read(buffer, 0, buffer.length);
                if (read < 0) {
                    throw new IllegalStateException("AudioRecord read failed: " + read);
                }
                if (read == 0) continue;
                double sumSquares = 0;
                for (int i = 0; i < read; i++) {
                    double sample = buffer[i] / 32768.0;
                    sumSquares += sample * sample;
                    buffer[i] = 0;
                }
                audioLevel = Math.sqrt(sumSquares / read) * 100.0;
            }
        } catch (Exception e) {
            audioLevel = 0;
        }
    }

    private void handleDetectionError(String message) {
        stopDetection();
        AlarmScheduler.cancel(this);
        session.clear();
        sendUpdate("error", message, 0, 0);
        stopSelf();
    }

    private void stopAudioMeter() {
        recording = false;
        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (Exception ignored) {}
            audioRecord.release();
            audioRecord = null;
        }
        audioLevel = 0;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return;
        float[] current = new float[] {event.values[0], event.values[1], event.values[2]};
        if (lastAcceleration == null) {
            lastAcceleration = current;
            return;
        }

        double delta = Math.sqrt(
            Math.pow(current[0] - lastAcceleration[0], 2)
                + Math.pow(current[1] - lastAcceleration[1], 2)
                + Math.pow(current[2] - lastAcceleration[2], 2)
        );
        lastAcceleration = current;
        peakMotion = Math.max(peakMotion, delta);
        if (detector != null) detector.onMotion(SystemClock.elapsedRealtime(), delta);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void onMonitorTick() {
        if (detector == null) return;
        long now = SystemClock.elapsedRealtime();
        updateNoise(now);

        SleepOnsetDetector.Action action = detector.tick(now);
        if (action == SleepOnsetDetector.Action.CUE) cuePlayer.play(cueType);

        if (action == SleepOnsetDetector.Action.ASLEEP) {
            onAsleep(now);
            return;
        }
        if (action == SleepOnsetDetector.Action.GAVE_UP) {
            finishWithInsurance("練習の合図に反応がなかったため、保険のアラームに任せます");
            return;
        }
        if (insuranceEnabled && now - detectionStartedAt >= INSURANCE_MS) {
            finishWithInsurance("30分たったため、保険設定でタイマーを開始しました");
            return;
        }

        sendProgress(now);
        peakMotion = 0;
        handler.postDelayed(monitorTick, 1000);
    }

    private void updateNoise(long now) {
        double level = audioLevel;
        if (detector.phase() == SleepOnsetDetector.Phase.CALIBRATING) {
            calibrationAudio.add(level);
            baselineAudio = median(calibrationAudio);
            return;
        }
        audioHistory.addLast(level);
        while (audioHistory.size() > NOISE_WINDOW_SECONDS) audioHistory.removeFirst();
        if (average(audioHistory) > baselineAudio * 2 + 0.1) detector.onNoise(now);
    }

    private void onAsleep(long now) {
        long wallNow = System.currentTimeMillis();
        long sleepAt = wallNow - (now - detector.onsetAt());
        long alarmAt = Math.max(wallNow + MIN_ALARM_LEAD_MS, sleepAt + durationMinutes * 60_000L);
        AlarmScheduler.schedule(this, alarmAt, durationMinutes, alarmTone, alarmUri);
        finish(sleepAt, alarmAt, "睡眠開始と判定しました");
    }

    /** Leaves the alarm that was scheduled at the start in place. */
    private void finishWithInsurance(String message) {
        long startedAt = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - detectionStartedAt);
        long sleepAt = startedAt + INSURANCE_MS;
        finish(sleepAt, sleepAt + durationMinutes * 60_000L, message);
    }

    private void finish(long sleepAt, long alarmAt, String message) {
        session.setTimer(sleepAt, alarmAt);
        broadcast(String.format(
            Locale.US,
            "{\"phase\":\"asleep\",\"message\":\"%s\",\"sleepAt\":%d,\"alarmAt\":%d}",
            escapeJson(message),
            sleepAt,
            alarmAt
        ));
        stopDetection();
        stopSelf();
    }

    private void sendProgress(long now) {
        switch (detector.phase()) {
            case CALIBRATING:
                sendUpdate("calibrating", "揺れの基準を測っています", 0, detector.secondsUntilNextStep(now));
                break;
            case PRACTICE:
                sendUpdate(
                    "practice",
                    detector.waitingForResponse()
                        ? "練習の合図です。スマホをトントンと2回"
                        : "反応を確認できませんでした。もう一度合図を出します",
                    0,
                    detector.secondsUntilNextStep(now)
                );
                break;
            default:
                String message = detector.waitingForResponse()
                    ? "合図を出しました。起きていればトントン"
                    : detector.misses() > 0
                        ? "反応なし " + detector.misses() + "/" + detector.requiredMisses()
                        : "起きています";
                sendUpdate(
                    "detecting",
                    message,
                    detector.misses() / (double) detector.requiredMisses(),
                    detector.secondsUntilNextStep(now)
                );
        }
    }

    private void sendUpdate(String phase, String message, double progress, int remainingSeconds) {
        broadcast(String.format(
            Locale.US,
            "{\"phase\":\"%s\",\"message\":\"%s\",\"audio\":%.3f,\"motion\":%.3f,\"progress\":%.3f,\"remainingSeconds\":%d}",
            phase,
            escapeJson(message),
            audioLevel,
            peakMotion,
            progress,
            remainingSeconds
        ));
    }

    private void broadcast(String payload) {
        sendBroadcast(new Intent(ACTION_UPDATE)
            .setPackage(getPackageName())
            .putExtra(EXTRA_PAYLOAD, payload));
    }

    private Notification buildNotification(String title, String text) {
        PendingIntent openApp = PendingIntent.getActivity(
            this,
            3,
            new Intent(this, MainActivity.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        PendingIntent stop = PendingIntent.getService(
            this,
            4,
            new Intent(this, SleepDetectionService.class).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID);
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(Notification.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build();
    }

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID,
            "睡眠検知",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("睡眠検知中であることを明示します。録音・保存・送信は行いません。");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private static double average(ArrayDeque<Double> values) {
        if (values.isEmpty()) return 0;
        double sum = 0;
        for (double value : values) sum += value;
        return sum / values.size();
    }

    private static double median(ArrayList<Double> values) {
        if (values.isEmpty()) return 0;
        ArrayList<Double> copy = new ArrayList<>(values);
        Collections.sort(copy);
        return copy.get(copy.size() / 2);
    }

    private static String escapeJson(String value) {
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r");
    }
}
