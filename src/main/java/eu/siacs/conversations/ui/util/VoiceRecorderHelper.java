package eu.siacs.conversations.ui.util;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.FileObserver;
import android.util.Log;

import com.google.common.base.Stopwatch;

import java.io.File;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.persistance.FileBackend;

/**
 * Encapsulates the start/stop/cancel lifecycle of a voice-message {@link MediaRecorder}
 * session. Extracted from the former dedicated RecordingActivity so it can be driven
 * directly from a press-and-hold gesture inside the conversation input bar.
 */
public class VoiceRecorderHelper {

    private final Context context;
    private MediaRecorder recorder;
    private Stopwatch stopwatch;
    private File outputFile;
    private FileObserver fileObserver;
    private CountDownLatch outputFileWrittenLatch;

    public VoiceRecorderHelper(final Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean isRecording() {
        return recorder != null;
    }

    /**
     * Returns the current input amplitude (0-32767, per {@link MediaRecorder#getMaxAmplitude()})
     * or 0 if not currently recording. Used to drive a live volume-reactive UI indicator.
     */
    public int getMaxAmplitude() {
        final var recorder = this.recorder;
        if (recorder == null) {
            return 0;
        }
        try {
            return recorder.getMaxAmplitude();
        } catch (final IllegalStateException e) {
            return 0;
        }
    }

    /** Starts recording to a fresh temp file. Returns false if the recorder could not start. */
    public boolean start() {
        if (recorder != null) {
            return true;
        }
        recorder = new MediaRecorder();
        stopwatch = Stopwatch.createUnstarted();
        outputFileWrittenLatch = new CountDownLatch(1);
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
        } catch (final RuntimeException e) {
            Log.e(Config.LOGTAG, "could not set audio source", e);
            recorder = null;
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            recorder.setPrivacySensitive(true);
        }
        final int outputFormat;
        if (Config.USE_OPUS_VOICE_MESSAGES && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputFormat = MediaRecorder.OutputFormat.OGG;
            recorder.setOutputFormat(outputFormat);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS);
            recorder.setAudioEncodingBitRate(32_000);
        } else {
            outputFormat = MediaRecorder.OutputFormat.MPEG_4;
            recorder.setOutputFormat(outputFormat);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.HE_AAC);
            recorder.setAudioSamplingRate(24_000);
            recorder.setAudioEncodingBitRate(28_000);
        }
        setupOutputFile(outputFormat);
        recorder.setOutputFile(outputFile.getAbsolutePath());
        try {
            recorder.prepare();
            recorder.start();
            stopwatch.start();
            Log.d(Config.LOGTAG, "started recording to " + outputFile.getAbsolutePath());
            return true;
        } catch (final Exception e) {
            Log.e(Config.LOGTAG, "prepare() failed ", e);
            recorder = null;
            return false;
        }
    }

    public long elapsedMillis() {
        return stopwatch == null ? 0 : stopwatch.elapsed(TimeUnit.MILLISECONDS);
    }

    /**
     * Stops the recorder. When {@code keep} is false the recorded file is discarded and no
     * file reference is returned. When {@code keep} is true this blocks briefly (up to 2s)
     * for the file to be flushed to disk before returning it.
     */
    public File stop(final boolean keep) {
        final var recorder = this.recorder;
        if (recorder == null) {
            return null;
        }
        try {
            recorder.stop();
            recorder.release();
            if (stopwatch != null && stopwatch.isRunning()) {
                stopwatch.stop();
            }
        } catch (final Exception e) {
            Log.d(Config.LOGTAG, "could not stop recording", e);
            this.recorder = null;
            if (!keep && outputFile != null) {
                outputFile.delete();
            }
            if (fileObserver != null) {
                fileObserver.stopWatching();
            }
            return null;
        }
        this.recorder = null;
        final var file = outputFile;
        if (!keep) {
            if (file != null && file.delete()) {
                Log.d(Config.LOGTAG, "deleted canceled recording");
            }
            if (fileObserver != null) {
                fileObserver.stopWatching();
            }
            return null;
        }
        try {
            if (!outputFileWrittenLatch.await(2, TimeUnit.SECONDS)) {
                Log.d(Config.LOGTAG, "time out waiting for output file to be written");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (fileObserver != null) {
                fileObserver.stopWatching();
            }
        }
        return file;
    }

    private void setupOutputFile(final int outputFormat) {
        outputFile = new FileBackend.Cache(context).recording(outputFormat);
        final File parentDirectory = outputFile.getParentFile();
        if (Objects.requireNonNull(parentDirectory).mkdirs()) {
            Log.d(Config.LOGTAG, "created " + parentDirectory.getAbsolutePath());
        }
        setupFileObserver(parentDirectory);
    }

    private void setupFileObserver(final File directory) {
        fileObserver =
                new FileObserver(directory.getAbsolutePath()) {
                    @Override
                    public void onEvent(final int event, final String s) {
                        if (s != null
                                && outputFile != null
                                && s.equals(outputFile.getName())
                                && event == FileObserver.CLOSE_WRITE) {
                            outputFileWrittenLatch.countDown();
                        }
                    }
                };
        fileObserver.startWatching();
    }
}
