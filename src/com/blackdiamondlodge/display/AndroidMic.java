package com.blackdiamondlodge.display;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;

import java.io.IOException;

/** Talk-back's microphone: 16 kHz s16le mono, voice-communication source, AEC/NS/AGC when present. */
final class AndroidMic implements TalkSession.Mic {
    private final AudioRecord rec;

    private AndroidMic(AudioRecord rec) { this.rec = rec; }

    /** A {@link TalkSession.MicOpener}. */
    static TalkSession.Mic open() throws IOException {
        int min = AudioRecord.getMinBufferSize(TalkSession.RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, TalkSession.RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(min, TalkSession.FRAME_BYTES * 8));
        AndroidMic m = new AndroidMic(r);
        if (r.getState() != AudioRecord.STATE_INITIALIZED) { m.close(); throw new IOException("mic unavailable"); }
        int sid = r.getAudioSessionId();
        if (AcousticEchoCanceler.isAvailable()) enable(AcousticEchoCanceler.create(sid));
        if (NoiseSuppressor.isAvailable()) enable(NoiseSuppressor.create(sid));
        if (AutomaticGainControl.isAvailable()) enable(AutomaticGainControl.create(sid));
        r.startRecording();
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { m.close(); throw new IOException("mic busy"); }
        return m;
    }

    private static void enable(android.media.audiofx.AudioEffect fx) {
        if (fx != null) try { fx.setEnabled(true); } catch (Exception ignored) { }
    }

    @Override
    public int read(byte[] b, int off, int len) { return rec.read(b, off, len); }

    @Override
    public void close() {
        try { rec.stop(); } catch (Exception ignored) { }
        rec.release();
    }
}
