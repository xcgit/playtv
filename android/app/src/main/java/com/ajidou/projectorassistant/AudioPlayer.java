package com.ajidou.projectorassistant;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

/** Dedicated audio playback thread. Reads PCM from the native ring buffer and
 *  feeds AudioTrack with a large enough buffer to absorb render-thread jitter.
 *  Audio is fully decoupled from rendering: this removes the "嘚嘚" underrun
 *  stutter AND stops blocking audio writes from slowing down the video loop. */
public class AudioPlayer {
    private static final String TAG = "AudioPlayer";
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running = false;
    private final short[] buf = new short[4800]; // ~50ms @ 48kHz stereo

    public void start() {
        if (thread != null) return;
        try {
            int rate = MgbaCore.nativeSampleRate();
            int min = AudioTrack.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            // ~150ms buffer absorbs render-thread jitter; the previous ~21ms
            // buffer underran constantly on slow projector CPUs -> "嘚嘚" sound.
            int bufSize = Math.max(min, rate * 2 * 2 * 15 / 100);
            track = new AudioTrack(AudioManager.STREAM_MUSIC, rate,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                    bufSize, AudioTrack.MODE_STREAM);
            track.play();
            running = true;
            thread = new Thread(this::loop, "emu-audio");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        } catch (Exception e) {
            Log.e(TAG, "audio start failed", e);
            track = null;
            running = false;
        }
    }

    private void loop() {
        while (running) {
            try {
                int n = MgbaCore.nativeReadAudio(buf);
                if (n > 0 && track != null) {
                    track.write(buf, 0, n); // blocking write throttles naturally
                } else {
                    Thread.sleep(3);
                }
            } catch (Exception e) {
                Log.w(TAG, "audio loop error", e);
            }
        }
    }

    public void stop() {
        running = false;
        if (thread != null) {
            try { thread.join(500); } catch (InterruptedException ignore) {}
            thread = null;
        }
        if (track != null) {
            try { track.stop(); track.release(); } catch (Exception ignored) {}
            track = null;
        }
        MgbaCore.nativeClearAudio();
    }
}
