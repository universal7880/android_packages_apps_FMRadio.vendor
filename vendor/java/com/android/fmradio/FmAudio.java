// SPDX-License-Identifier: Apache-2.0

package com.android.fmradio;

import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioRouting;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;

import java.io.IOException;

final class FmAudio {
    static final String STATION_AUTHORITY = "org.lineageos.fmradio.vendor";
    static final boolean REQUIRES_RECORD_AUDIO_PERMISSION = false;
    static final boolean MIX_WITH_MEDIA = true;
    static final boolean RECORDING_SUPPORTED = false;
    private static final String TAG = "FmVendorAudio";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int PCM_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int BUFFER_BYTES = 4096;

    private final FmService service;
    private final AudioManager audioManager;
    private Playback playback;
    private boolean speaker;
    private boolean bluetooth;

    static final int OUTPUT_HEADPHONES = 0;
    static final int OUTPUT_SPEAKER = 1;
    static final int OUTPUT_BLUETOOTH = 2;

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] devices) {
            refreshOutput();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) {
            refreshOutput();
        }
    };

    FmAudio(FmService service, AudioManager audioManager) {
        this.service = service;
        this.audioManager = audioManager;
    }

    static boolean hasBuiltInAntenna() {
        return false;
    }

    synchronized void init(boolean speaker) {
        this.speaker = speaker;
        audioManager.registerAudioDeviceCallback(deviceCallback, null);
    }

    synchronized void setSpeaker(boolean speaker) {
        this.speaker = speaker;
        bluetooth = false;
        refreshOutput();
    }

    synchronized boolean isSpeaker() {
        return speaker;
    }

    synchronized boolean hasBluetoothOutput() {
        return findBluetoothOutput() != null;
    }

    synchronized int getOutputRoute() {
        if (playback != null && playback.track != null) {
            AudioDeviceInfo device = playback.track.getRoutedDevice();
            if (device != null) {
                switch (device.getType()) {
                    case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                        return OUTPUT_SPEAKER;
                    case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                    case AudioDeviceInfo.TYPE_BLE_HEADSET:
                    case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                    case AudioDeviceInfo.TYPE_HEARING_AID:
                        return OUTPUT_BLUETOOTH;
                    case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                        return OUTPUT_HEADPHONES;
                }
            }
        }
        if (bluetooth && hasBluetoothOutput()) return OUTPUT_BLUETOOTH;
        return speaker ? OUTPUT_SPEAKER : OUTPUT_HEADPHONES;
    }

    synchronized boolean setBluetoothOutput() {
        if (!hasBluetoothOutput()) return false;
        speaker = false;
        bluetooth = true;
        refreshOutput();
        return true;
    }

    private synchronized void refreshOutput() {
        // Modern Android manages media routing through MediaRouter2.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (playback != null && playback.track != null) {
                playback.track.setPreferredDevice(null);
            }
            return;
        }
        if (bluetooth && !hasBluetoothOutput()) {
            bluetooth = false;
        }
        if (playback != null && playback.track != null) {
            AudioDeviceInfo device = preferredOutput();
            boolean success = playback.track.setPreferredDevice(device);
            Log.d(TAG, "Preferred output: "
                    + (device == null ? "default" : device.getType())
                    + ", accepted=" + success);
        }
    }

    void forceHeadset() {
        setSpeaker(false);
    }

    synchronized boolean isCaptureStopped() {
        return playback == null;
    }

    void setPreStop(boolean enabled) {}

    AudioFormat recordingFormat() {
        throw new UnsupportedOperationException("FM recording is unavailable");
    }

    void onRecordingStarted() {}

    void onRecordingStopped() {}

    void release() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback);
        setEnabled(false);
    }

    synchronized void setEnabled(boolean enabled) {
        if (enabled && service.canRenderAudio()) {
            if (playback == null) {
                playback = new Playback();
                playback.start();
            }
        } else if (playback != null) {
            playback.stopped = true;
            if (playback.track != null) playback.track.setVolume(0);
            playback = null;
        }
    }

    private AudioDeviceInfo findBluetoothOutput() {
        for (AudioDeviceInfo device :
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_BLE_HEADSET:
                case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                case AudioDeviceInfo.TYPE_HEARING_AID:
                    return device;
            }
        }
        return null;
    }

    private AudioDeviceInfo preferredOutput() {
        if (bluetooth) {
            AudioDeviceInfo device = findBluetoothOutput();
            if (device != null) return device;
        }

        for (AudioDeviceInfo device :
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (speaker && type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                return device;
            }
            if (!speaker && (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES)) {
                return device;
            }
        }
        return null;
    }

    private static native int openAudio();

    private final class Playback extends Thread {
        private volatile boolean stopped;
        private AudioTrack track;

        Playback() {
            super("FM playback");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            AudioTrack output = null;
            try {
                final int fd;
                synchronized (FmAudio.this) {
                    if (stopped) return;
                    fd = openAudio();
                }
                if (fd < 0) throw new IOException("Cannot open FM capture stream");

                try (ParcelFileDescriptor.AutoCloseInputStream pcm = new ParcelFileDescriptor.AutoCloseInputStream(
                        ParcelFileDescriptor.adoptFd(fd))) {
                    AudioFormat format = new AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNELS)
                            .setEncoding(PCM_FORMAT)
                            .build();
                    AudioAttributes attributes = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    int minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNELS, PCM_FORMAT);
                    output = new AudioTrack.Builder()
                            .setAudioAttributes(attributes)
                            .setAudioFormat(format)
                            .setBufferSizeInBytes(Math.max(minimum, BUFFER_BYTES * 4))
                            .build();
                    synchronized (FmAudio.this) {
                        if (stopped) return;
                        track = output;
                        output.addOnRoutingChangedListener(
                                (AudioRouting.OnRoutingChangedListener) routing -> {
                                    AudioDeviceInfo device = routing.getRoutedDevice();
                                    Log.d(TAG, "Actual output: "
                                            + (device == null ? "none" : device.getType()));
                                    service.onFmOutputChanged();
                                }, null);
                        if (Build.VERSION.SDK_INT
                                < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            output.setPreferredDevice(preferredOutput());
                        } else {
                            output.setPreferredDevice(null);
                        }
                        output.play();
                    }
                    byte[] buffer = new byte[BUFFER_BYTES];
                    while (!stopped) {
                        int bytes = pcm.readNBytes(buffer, 0, buffer.length);
                        if (stopped) break;
                        if (bytes != buffer.length) {
                            Log.w(TAG, "FM capture ended: short read " + bytes);
                            break;
                        }
                        int offset = 0;
                        int retries = 0;
                        while (!stopped && offset < bytes) {
                            int written = output.write(buffer, offset, bytes - offset);
                            if (written > 0) {
                                offset += written;
                                retries = 0;
                            } else if (written == 0 && retries++ < 10) {
                                android.os.SystemClock.sleep(10);
                            } else {
                                throw new IOException("AudioTrack write failed: " + written);
                            }
                        }
                    }
                }
            } catch (IOException | IllegalStateException | IllegalArgumentException error) {
                if (!stopped) Log.w(TAG, "FM capture ended", error);
            } finally {
                synchronized (FmAudio.this) {
                    track = null;
                    if (output != null) output.release();
                    if (playback == this) {
                        playback = null;
                        service.onFmAudioEnded();
                    }
                }
            }
        }
    }
}
