package com.vokit.workspace;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * Captures phone media playback into raw PCM through an internal AudioPolicy
 * loopback. The phone's media stream is muted while the desktop owns playback,
 * and restored when audio capture stops.
 */
final class WorkspaceAudio {
    static final int SAMPLE_RATE = 48000;
    static final int CHANNELS = 2;
    static final int CHUNK_BYTES = 1024 * CHANNELS * 2;
    private static final String TAG = "VokitWorkspaceAudio";
    private static final File VOLUME_SAVE = new File("/data/local/tmp/vokit-workspace-volume");

    interface Sink {
        void onAudio(byte[] pcm);
    }

    private final Sink sink;
    private volatile boolean running;
    private Thread thread;
    private AudioRecord recorder;
    private Object audioPolicy;
    private AudioManager audioManager;
    private int previousVolume = -1;

    WorkspaceAudio(Sink sink) {
        this.sink = sink;
    }

    synchronized void start() throws Exception {
        if (running) {
            return;
        }
        Exception playbackError = null;
        try {
            recorder = createPlaybackRecorder();
            recorder.startRecording();
        } catch (Throwable error) {
            playbackError = error instanceof Exception ? (Exception) error : new RuntimeException(error);
            System.err.println(TAG + ": playback capture unavailable: " + error);
            releaseRecorder();
            unregisterPolicy();
            recorder = null;
        }
        if (recorder == null) {
            try {
                recorder = createRemoteSubmixRecorder();
                recorder.startRecording();
            } catch (Throwable error) {
                releaseRecorder();
                if (playbackError != null) {
                    throw playbackError;
                }
                throw error instanceof Exception ? (Exception) error : new RuntimeException(error);
            }
        }
        try {
            audioManager = (AudioManager) FakeContext.get().getSystemService(Context.AUDIO_SERVICE);
            previousVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            saveVolume(previousVolume);
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
        } catch (Throwable error) {
            System.err.println(TAG + ": mute failed: " + error);
        }
        running = true;
        thread = new Thread(this::readLoop, "vokit-ws-audio");
        thread.setDaemon(true);
        thread.start();
    }

    private AudioRecord createPlaybackRecorder() throws Exception {
        Class<?> mixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> mixingRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object ruleBuilder = mixingRuleBuilderClass.getConstructor().newInstance();
        int mixRolePlayers = mixingRuleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
        mixingRuleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, mixRolePlayers);

        int[] usages = new int[]{
                AudioAttributes.USAGE_ALARM,
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                AudioAttributes.USAGE_ASSISTANT,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_NOTIFICATION,
                AudioAttributes.USAGE_NOTIFICATION_EVENT,
                AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                AudioAttributes.USAGE_UNKNOWN,
                AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
        };
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                mixingRuleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", boolean.class).invoke(ruleBuilder, true);
            } catch (Throwable ignored) {
            }
        }
        int matchUsage = mixingRuleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
        Method addMixRule = mixingRuleBuilderClass.getMethod("addMixRule", int.class, Object.class);
        for (int usage : usages) {
            AudioAttributes attributes = new AudioAttributes.Builder().setUsage(usage).build();
            addMixRule.invoke(ruleBuilder, matchUsage, attributes);
        }
        Object mixingRule = mixingRuleBuilderClass.getMethod("build").invoke(ruleBuilder);

        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mixBuilder = mixBuilderClass.getConstructor(mixingRuleClass).newInstance(mixingRule);
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        int routeFlags = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, routeFlags);
        Object audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Constructor<?> policyBuilderCtor = policyBuilderClass.getConstructor(Context.class);
        Object policyBuilder = policyBuilderCtor.newInstance(FakeContext.get());
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix);
        Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);
        Method register = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
        register.setAccessible(true);
        int result = (Integer) register.invoke(null, policy);
        if (result != 0) {
            throw new IllegalStateException("registerAudioPolicy returned " + result);
        }
        audioPolicy = policy;
        Method createSink = policyClass.getMethod("createAudioRecordSink", mixClass);
        AudioRecord created = (AudioRecord) createSink.invoke(policy, audioMix);
        if (created == null) {
            throw new IllegalStateException("no playback AudioRecord");
        }
        return created;
    }

    private AudioRecord createRemoteSubmixRecorder() {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        AudioRecord.Builder builder = new AudioRecord.Builder();
        builder.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX);
        builder.setAudioFormat(format);
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min > 0) {
            builder.setBufferSizeInBytes(8 * min);
        }
        return builder.build();
    }

    private void readLoop() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(CHUNK_BYTES);
        while (running) {
            try {
                buffer.clear();
                int read = recorder.read(buffer, CHUNK_BYTES);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    buffer.position(0);
                    buffer.limit(read);
                    byte[] data = new byte[read];
                    buffer.get(data);
                    sink.onAudio(data);
                }
            } catch (Throwable error) {
                if (running) {
                    System.err.println(TAG + ": read failed: " + error);
                }
                break;
            }
        }
    }

    synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(800);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        releaseRecorder();
        unregisterPolicy();
        if (audioManager != null && previousVolume >= 0) {
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0);
            } catch (Throwable ignored) {
            }
            VOLUME_SAVE.delete();
        }
        audioManager = null;
        previousVolume = -1;
    }

    private static void saveVolume(int volume) {
        try (FileOutputStream out = new FileOutputStream(VOLUME_SAVE)) {
            out.write(Integer.toString(volume).getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    static void recoverVolume() {
        if (!VOLUME_SAVE.exists()) {
            return;
        }
        try (FileInputStream in = new FileInputStream(VOLUME_SAVE)) {
            byte[] data = new byte[16];
            int count = in.read(data);
            if (count > 0) {
                int volume = Integer.parseInt(new String(data, 0, count, "UTF-8").trim());
                AudioManager manager = (AudioManager) FakeContext.get().getSystemService(Context.AUDIO_SERVICE);
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0);
            }
        } catch (Throwable ignored) {
        } finally {
            VOLUME_SAVE.delete();
        }
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (Throwable ignored) {
            }
            try {
                recorder.release();
            } catch (Throwable ignored) {
            }
            recorder = null;
        }
    }

    private void unregisterPolicy() {
        if (audioPolicy != null) {
            try {
                Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                Method unregister = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                unregister.setAccessible(true);
                unregister.invoke(null, audioPolicy);
            } catch (Throwable error) {
                System.err.println(TAG + ": unregister failed: " + error);
            }
            audioPolicy = null;
        }
    }
}
