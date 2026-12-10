package com.limelight.binding.audio;

import java.util.concurrent.TimeUnit;

/** Writer-thread controller. All water levels use 192 kHz carrier frames. */
class MatClockDrift {
    enum Action { KEEP, INSERT, DROP }
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(5);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(25);
    private static final long MAX_SAMPLE_GAP = TimeUnit.MILLISECONDS.toNanos(250);
    private static final int CYCLE = MatCarrierPlayer.FRAMES_PER_CYCLE;

    private final boolean enabled;
    private long usable, margin, target, filtered;
    private long lastSample, windowStart, trackSum, totalSum, nextCorrection;
    private int samples, consecutive;
    private Action candidate = Action.KEEP;
    volatile long insertedCycles, droppedCycles;

    MatClockDrift(boolean enabled) { this.enabled = enabled; }

    void configure(long capacity, long startThreshold) {
        usable = Math.min(capacity, startThreshold);
        margin = Math.max(CYCLE / 2, Math.min(CYCLE, usable / 4));
    }

    void observe(long now, long trackFrames, int pendingCycles) {
        if (usable <= 0) return;
        if (lastSample != 0 && now - lastSample > MAX_SAMPLE_GAP) {
            samples = consecutive = 0;
            candidate = Action.KEEP;
        }
        lastSample = now;
        if (samples == 0) {
            windowStart = now;
            trackSum = totalSum = 0;
        }
        trackSum += trackFrames;
        totalSum += trackFrames + (long) pendingCycles * CYCLE;
        samples++;
        if (now - windowStart < WINDOW) return;
        filtered = totalSum / samples;
        final long trackMean = trackSum / samples;
        samples = 0;
        if (target == 0) {
            // Direct playheads may include downstream HDMI latency. Learn that offset
            // after play starts, without retaining any extra input at startup.
            target = Math.max(usable * 3 / 4, trackMean);
            return;
        }
        if (now < nextCorrection) return;
        long error = filtered - target;
        Action direction = Action.KEEP;
        if (error <= -margin || (candidate == Action.INSERT && error < -margin / 2)) direction = Action.INSERT;
        if (error >= margin || (candidate == Action.DROP && error > margin / 2)) direction = Action.DROP;
        consecutive = direction == Action.KEEP ? 0 : (direction == candidate ? Math.min(2, consecutive + 1) : 1);
        candidate = direction;
    }

    // Called only between entire input cycles, after priming and before EOS.
    Action atBoundary(long inputIndex, long now) {
        if (!enabled || consecutive < 2 || now - lastSample > MAX_SAMPLE_GAP) return Action.KEEP;
        Action result = candidate;
        consecutive = samples = 0;
        candidate = Action.KEEP;
        nextCorrection = now + COOLDOWN;
        return result;
    }

    void didInsert(long inputIndex) {
        insertedCycles++;
    }

    String diagnostics(long now) {
        return "; insertedCycles=" + insertedCycles + "; droppedCycles=" + droppedCycles +
                "; driftEnabled=" + enabled + "; filteredFrames=" + filtered + "; targetFrames=" + target +
                "; marginFrames=" + margin + "; driftCandidate=" + candidate + "; driftWindows=" + consecutive +
                "; cooldownMs=" + TimeUnit.NANOSECONDS.toMillis(Math.max(0, nextCorrection - now));
    }
}
