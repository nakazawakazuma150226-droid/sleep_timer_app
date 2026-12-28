package com.nakazawakazuma.sleeptimer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Plays the gentle cue that an awake user answers. Must finish within SleepOnsetDetector.CUE_GUARD_MS. */
final class CuePlayer {
    static final String TYPE_VIBRATION = "vibration";
    static final String TYPE_TONE = "tone";

    private static final int TONE_SAMPLE_RATE = 44_100;
    private static final int TONE_MS = 250;
    private static final int FADE_MS = 60;
    private static final double TONE_HZ = 523.25;
    private static final double TONE_AMPLITUDE = 0.15;

    private final Vibrator vibrator;
    private AudioTrack tone;

    CuePlayer(Context context) {
        vibrator = context.getApplicationContext().getSystemService(Vibrator.class);
    }

    void play(String type) {
        if (TYPE_TONE.equals(type) || vibrator == null || !vibrator.hasVibrator()) {
            playTone();
        } else {
            vibrate();
        }
    }

    void release() {
        if (tone != null) {
            tone.release();
            tone = null;
        }
    }

    private void vibrate() {
        int amplitude = vibrator.hasAmplitudeControl() ? 120 : VibrationEffect.DEFAULT_AMPLITUDE;
        // Alarm usage keeps the cue working with the screen off and in Do Not Disturb.
        vibrator.vibrate(
            VibrationEffect.createOneShot(150, amplitude),
            new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        );
    }

    private void playTone() {
        release();
        short[] samples = toneSamples();
        try {
            // Media usage follows the media volume and goes to earphones when they are connected.
            tone = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(TONE_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.length * 2)
                .build();
            tone.write(samples, 0, samples.length);
            tone.play();
        } catch (RuntimeException e) {
            release();
        }
    }

    private static short[] toneSamples() {
        int count = TONE_SAMPLE_RATE * TONE_MS / 1000;
        int fade = TONE_SAMPLE_RATE * FADE_MS / 1000;
        short[] samples = new short[count];
        for (int i = 0; i < count; i++) {
            double envelope = Math.min(1.0, Math.min(i, count - 1 - i) / (double) fade);
            double wave = Math.sin(2 * Math.PI * TONE_HZ * i / TONE_SAMPLE_RATE);
            samples[i] = (short) (wave * envelope * TONE_AMPLITUDE * Short.MAX_VALUE);
        }
        return samples;
    }
}
