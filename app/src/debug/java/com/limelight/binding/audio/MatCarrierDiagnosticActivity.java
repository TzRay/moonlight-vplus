package com.limelight.binding.audio;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import com.limelight.LimeLog;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

/** ADB-only, debug-only playback of an explicitly selected recorded carrier.
 * Uses the production sink/player; never participates in live source selection.
 */
public final class MatCarrierDiagnosticActivity extends Activity {
    private Thread playback;
    private TextView status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status = new TextView(this);
        status.setTextSize(22);
        status.setPadding(48, 48, 48, 48);
        setContentView(status);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            update("MAT sample playback requires Android 7.0 (API 24) or later.");
            return;
        }
        String sample = getIntent().getStringExtra("sample");
        String sha256 = getIntent().getStringExtra("sha256");
        int skip = getIntent().getIntExtra("skip_cycles", 0);
        int seconds = getIntent().getIntExtra("replay_seconds", 0);
        boolean pauseProbe = getIntent().getBooleanExtra("pause_probe", false);
        update("MAT sample comparison\n" + sample + "\nPreparing playback…");
        playback = new Thread(() -> play(sample, sha256, skip, seconds, pauseProbe), "mat-sample-diagnostic");
        playback.start();
    }

    private void update(String value) {
        runOnUiThread(() -> status.setText(value));
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private void play(String sample, String expected, int skip, int seconds, boolean pauseProbe) {
        JSONObject result = new JSONObject();
        MatPlaybackSession session = null;
        try {
            if (sample == null || !sample.matches("[A-Za-z0-9_-]+\\.iec") ||
                    expected == null || !expected.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Explicit sample basename and SHA256 required");
            File file = new File(new File(getFilesDir(), "mat-diagnostic"), sample);
            if (seconds < 0 || seconds > 1800) throw new IllegalArgumentException("Invalid replay duration");
            if (pauseProbe && seconds < 12) throw new IllegalArgumentException("Pause probe needs at least 12 seconds");
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                MatCarrierSample recording = new MatCarrierSample(input, expected, skip);
                int count = seconds == 0 ? recording.cycles : seconds * 50;
                MessageDigest replayDigest = MessageDigest.getInstance("SHA-256");
                result.put("sample", sample).put("sourceSha256", recording.sourceSha256).put("skipCycles", skip)
                        .put("selectedSha256", recording.selectedSha256).put("cycles", count)
                        .put("pauseProbe", pauseProbe).put("receiverAtmosVerified", false)
                        .put("startedAtMs", System.currentTimeMillis());
                LimeLog.info("MAT_DIAGNOSTIC_BEGIN " + result);
                update("MAT sample comparison\n" + sample + "\nSkip cycles: " + skip +
                        "\nPlaying " + (count * .02) + " seconds\nReceiver Atmos recognition is not measured here.");
                MatClockDrift probe = new MatClockDrift(false) {
                    @Override Action atBoundary(long index, long now) {
                        if (!pauseProbe || !probeAt(index)) return Action.KEEP;
                        LimeLog.info("MAT_PAUSE_PROBE inputIndex=" + index);
                        update("MAT Pause Burst at " + (index / 50.0) + " s");
                        return Action.INSERT;
                    }
                };
                session = new MatPlaybackSession(new MatAudioTrackSink(this, probe), true);
                long nextCycle = System.nanoTime();
                for (int index = 0; index < count; index++) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Diagnostic cancelled");
                    if (seconds > 0) {
                        TimeUnit.NANOSECONDS.sleep(nextCycle - System.nanoTime());
                        nextCycle += TimeUnit.MILLISECONDS.toNanos(20);
                    }
                    recording.readReplayCycle(index);
                    byte[] cycle = recording.cycle;
                    if (seconds > 0) {
                        if (pauseProbe && probeAt(index)) {
                            int pc = (cycle[4] & 255) | ((cycle[5] & 255) << 8);
                            replayDigest.update(MatCarrierPlayer.pauseCarrier(pc));
                        }
                        replayDigest.update(cycle);
                    }
                    if (!session.offerMatCycle(cycle, cycle.length, 1, 1, index, index * 960L))
                        throw new IllegalStateException(session.player().error());
                }
                if (!session.endMatStream(count)) throw new IllegalStateException(session.player().error());
                MatCarrierPlayer player = session.player();
                result.put("submittedSha256", player.submittedSha256()).put("writtenCycles", player.writtenCycles())
                        .put("submittedBytes", player.submittedBytes()).put("state", player.state().name())
                        .put("maxCopyUs", player.maxCopyUs()).put("maxEnqueueUs", player.maxEnqueueUs());
                String expectedSubmission = seconds == 0 ? recording.selectedSha256 : MatCarrierPlayer.hex(replayDigest.digest());
                if (!expectedSubmission.equals(player.submittedSha256()))
                    throw new IllegalStateException("Submitted bytes differ from selected sample");
                result.put("result", pauseProbe ? "PLAYED_WITH_VERIFIED_PAUSES" : "PLAYED_BYTE_EXACT");
            }
        } catch (Exception e) {
            try { result.put("result", "FAILED").put("error", e.toString()); }
            catch (Exception ignored) { }
        } finally {
            if (session != null) {
                MatCarrierPlayer player = session.player();
                try {
                    result.put("acceptedCycles", player.receivedCycles()).put("peakQueue", player.peakQueue())
                            .put("insertedCycles", player.insertedCycles()).put("droppedCycles", player.droppedCycles())
                            .put("writtenCycles", player.writtenCycles()).put("submittedBytes", player.submittedBytes())
                            .put("primedFrames", player.primedFrames()).put("maxEnqueueUs", player.maxEnqueueUs());
                } catch (Exception ignored) { }
                try { session.close(); }
                catch (Exception e) {
                    try { result.put("result", "FAILED").put("closeError", e.toString()); }
                    catch (Exception ignored) { }
                }
            }
        }
        try {
            result.put("finishedAtMs", System.currentTimeMillis());
            File directory = new File(getFilesDir(), "mat-diagnostic");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Result directory unavailable");
            try (FileOutputStream output = new FileOutputStream(new File(directory, "result.json"))) {
                output.write((result.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) { LimeLog.warning("MAT diagnostic result write: " + e); }
        LimeLog.info("MAT_DIAGNOSTIC_END " + result);
        update("MAT sample comparison\n" + result + "\n\nThis checks playback submission, not receiver Atmos recognition.");
    }

    // Debug receiver compatibility test; offset the markers from the 3-second sample loop boundary.
    private static boolean probeAt(long index) { return index >= 525 && (index - 525) % 500 == 0; }

    @Override public void onDestroy() {
        if (playback != null) playback.interrupt();
        super.onDestroy();
    }
}
