package com.limelight.binding.audio;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Real player/session with a fake final audio device; no Dolby fixture or hardware. */
public class MatCarrierPlayerTest {
    /** One virtual input tick per 20 ms. The independent HDMI head can consume more or fewer frames. */
    private static final class DriftSink implements MatCarrierPlayer.Sink {
        static final int CAPACITY = 16388;
        final MatClockDrift controller = new MatClockDrift(true);
        final MessageDigest actual = MessageDigest.getInstance("SHA-256");
        final byte[] scratch = new byte[MatCarrierPlayer.CYCLE_BYTES];
        final java.nio.ShortBuffer capture = java.nio.ByteBuffer.wrap(scratch)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        volatile long now = TimeUnit.SECONDS.toNanos(1), submitted, played, inputWritten;
        volatile boolean playing, drain;
        int pauseWrites;

        DriftSink() throws Exception {}
        @Override public void prepare() { controller.configure(CAPACITY, CAPACITY); }
        @Override public long startThresholdFrames() { return CAPACITY; }
        @Override public MatClockDrift clockDrift() { return controller; }
        @Override public void play() { playing = true; }
        @Override public int write(short[] words, int offset, int count) {
            boolean pause = (words[2] & 31) == 3;
            int n = playing ? count : (int)Math.min(count, (CAPACITY - submitted) * 8);
            if (pause) {
                n = Math.min(n, 8 * 512);
                pauseWrites++;
            }
            capture.position(0);
            capture.put(words, offset, n);
            actual.update(scratch, 0, n * 2);
            submitted += n / 8;
            if (!pause && offset + n == words.length) inputWritten++;
            return n;
        }
        @Override public long playedFrames() { return drain ? submitted : played; }
        @Override public void close() {}
        void tick(int consumption) {
            if (playing) played = Math.min(submitted, played + consumption);
            now += TimeUnit.MILLISECONDS.toNanos(20);
        }
    }

    private void exerciseDrift(int driftPerCycle, boolean jitter) throws Exception {
        DriftSink sink = new DriftSink();
        byte[] bytes = carrier(17);
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, true, () -> false, () -> sink.now)) {
            player.start();
            assertTrue(player.awaitReady(1000));
            int count = 2150;
            long originalLevel = 0;
            for (int i = 0; i < count; i++) {
                int delta = i >= 400 && i < 1050 ? driftPerCycle : 0;
                if (jitter && (i == 650 || i == 651)) delta = 3000;
                if (jitter && (i == 715 || i == 716)) delta = -3000;
                sink.tick(MatCarrierPlayer.FRAMES_PER_CYCLE + delta);
                bytes[8] = (byte)i;
                bytes[9] = (byte)(i >> 8);
                assertTrue(player.offerMatCycle(bytes, bytes.length, 1, 2, i, i * 960L));
                // Pace the producer independently of JVM scheduling and of any extra output cycle.
                long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (sink.inputWritten + player.droppedCycles() < i + 1 ||
                        player.writtenCycles() + player.droppedCycles() - player.insertedCycles() < i + 1) {
                    if (System.nanoTime() >= timeout) fail("Writer failed to consume input " + i + ": " + player.error());
                    Thread.yield();
                }
                if (i == 399) originalLevel = sink.submitted - sink.played;
            }
            assertEquals(DriftSink.CAPACITY, player.primedFrames());
            assertEquals(driftPerCycle > 0 ? 1 : 0, player.insertedCycles());
            assertEquals(driftPerCycle < 0 ? 1 : 0, player.droppedCycles());
            assertTrue(Math.abs(sink.submitted - sink.played - originalLevel) < MatCarrierPlayer.FRAMES_PER_CYCLE);
            if (driftPerCycle > 0) assertTrue(sink.pauseWrites > 1);
            sink.drain = true;
            assertTrue(player.endMatStream(count));
            assertTrue(player.awaitCompletion(2000));
            assertTrue(player.drained());
            assertEquals(count, player.receivedCycles());
            assertEquals(count + player.insertedCycles() - player.droppedCycles(), player.writtenCycles());
            assertEquals(sink.submitted * 16, player.submittedBytes());
            assertEquals(MatCarrierPlayer.hex(sink.actual.digest()), player.submittedSha256());
        }
    }

    @Test(timeout = 20000) public void slowSupplyRestoresWatermarkWithOnePauseAndDrains() throws Exception {
        exerciseDrift(8, false);
    }
    @Test(timeout = 20000) public void fastSupplyDropsOneWholeCycleAndDrains() throws Exception {
        exerciseDrift(-8, false);
    }
    @Test(timeout = 20000) public void transientWriteOrArrivalJitterDoesNotCorrect() throws Exception {
        exerciseDrift(0, true);
    }

    @Test public void measuredSlowClockKeepsItsReserveAcrossFourHours() {
        MatClockDrift controller = new MatClockDrift(true);
        controller.configure(DriftSink.CAPACITY, DriftSink.CAPACITY);
        long minimum = DriftSink.CAPACITY;
        for (int cycle = 0; cycle < 4 * 3600 * 50; cycle++) {
            // 12.8 ppm at 192 kHz consumes 0.049152 extra frames per input cycle.
            long consumedByDrift = cycle * 49152L / 1000000;
            long reserve = DriftSink.CAPACITY + controller.insertedCycles * MatCarrierPlayer.FRAMES_PER_CYCLE - consumedByDrift;
            minimum = Math.min(minimum, reserve);
            long now = TimeUnit.MILLISECONDS.toNanos(1000L + cycle * 20L);
            if (cycle % 3 == 0) controller.observe(now, reserve, 0);
            MatClockDrift.Action action = controller.atBoundary(cycle, now);
            if (action == MatClockDrift.Action.INSERT) controller.didInsert(cycle);
            else assertEquals(MatClockDrift.Action.KEEP, action);
        }
        assertEquals(9, controller.insertedCycles);
        assertTrue(minimum > DriftSink.CAPACITY - MatCarrierPlayer.FRAMES_PER_CYCLE - 100);
    }

    @Test public void pauseSequenceHasACompleteBurstEveryFourIecFrames() {
        byte[] pause = MatCarrierPlayer.pauseCarrier(0x4016);
        assertEquals(61440, pause.length);
        assertFalse(MatCarrierPlayer.validCarrier(pause, 0, pause.length));
        for (int i = 0; i < pause.length; i += 16) {
            byte[] expected = {0x72, (byte)0xf8, 0x1f, 0x4e, 3, 0x40, 32, 0,
                    (byte)(i == 0 ? 0xc0 : 0), (byte)(i == 0 ? 3 : 0), 0, 0, 0, 0, 0, 0};
            assertArrayEquals(expected, Arrays.copyOfRange(pause, i, i + 16));
        }
    }

    @Test public void persistentPendingInputRequiresFreshWindowsAndCooldownAfterEachDrop() {
        MatClockDrift control = new MatClockDrift(true);
        MatClockDrift monitor = new MatClockDrift(false);
        control.configure(16388, 16388);
        monitor.configure(16388, 16388);
        long lastDrop = 0;
        int drops = 0;
        for (int tick = 1; tick <= 1600; tick++) {
            long now = TimeUnit.MILLISECONDS.toNanos(tick * 50L);
            // The decoder queues two extra periods from 6 to 58 seconds, then catches up.
            int pending = tick > 120 && tick <= 1160 ? 2 : 0;
            control.observe(now, 20000, pending);
            monitor.observe(now, 20000, pending);
            assertEquals(MatClockDrift.Action.KEEP, monitor.atBoundary(tick, now));
            if (control.atBoundary(tick, now) == MatClockDrift.Action.DROP) {
                if (drops > 0) assertTrue(now - lastDrop >= TimeUnit.SECONDS.toNanos(25));
                assertTrue(tick * 50 >= 15000);
                assertTrue(tick * 50 < 65000);
                lastDrop = now;
                drops++;
            }
        }
        assertEquals(2, drops);
    }
    @Test(timeout = 3000) public void hdmiOpenWaitsForAnActualOutputAndIgnoresDuplicateNotifications() throws Exception {
        MatHdmiDevices.Availability state = new MatHdmiDevices.Availability();
        assertEquals(-1, state.await(-1, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(10)));
        state.update(new int[]{13}, false);
        long first = state.await(-1, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
        assertTrue(first > 0);
        state.update(new int[]{13}, false);
        assertEquals(-1, state.await(first, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(10)));
        state.update(new int[0], true);
        java.util.concurrent.FutureTask<Long> wait = new java.util.concurrent.FutureTask<>(
                () -> state.await(first, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
        new Thread(wait).start();
        assertFalse(wait.isDone());
        state.update(new int[]{13}, false); // Android may reuse the old device ID.
        assertTrue(wait.get(1, TimeUnit.SECONDS) > first);
        assertEquals(-1, state.await(-1, System.nanoTime() - 1));
    }

    @Test(timeout = 3000) public void cancellingHdmiWaitDoesNotOpenAnOutputLater() throws Exception {
        MatHdmiDevices.Availability state = new MatHdmiDevices.Availability();
        java.util.concurrent.FutureTask<Boolean> wait = new java.util.concurrent.FutureTask<>(() -> {
            try {
                state.await(-1, System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
                return false;
            } catch (InterruptedException expected) { return true; }
        });
        Thread thread = new Thread(wait);
        thread.start();
        thread.interrupt();
        assertTrue(wait.get(1, TimeUnit.SECONDS));
    }
    @Test(timeout = 3000) public void attachedDeviceReprobesCapabilitiesWithoutANewId() throws Exception {
        MatHdmiDevices.Availability state = new MatHdmiDevices.Availability();
        state.update(new int[]{17}, false);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        long revision = state.await(-1, deadline);
        assertTrue(revision >= 0);
        long began = System.nanoTime();
        assertEquals(revision, state.await(revision, deadline));
        assertTrue(System.nanoTime() - began >= TimeUnit.MILLISECONDS.toNanos(100));
    }

    private static class Sink implements MatCarrierPlayer.Sink {
        final ByteArrayOutputStream accepted = new ByteArrayOutputStream();
        final CountDownLatch entered = new CountDownLatch(1);
        volatile boolean zero, negative, invalidCount, headBlocked, closed, failStart, prepared, playing;
        volatile long bytes;
        int writes, playCalls;

        @Override public void prepare() throws Exception {
            if (failStart) throw new IllegalStateException("unsupported HDMI route");
            prepared = true;
        }
        @Override public void play() { playCalls++; playing = true; }

        @Override public int write(short[] words, int offset, int count) {
            entered.countDown();
            if (negative) return -6;
            if (invalidCount) return 1;
            if (zero || ++writes % 7 == 0) return 0;
            int n = Math.min(count, 512);
            for (int i = 0; i < n; i++) {
                accepted.write(words[offset + i] & 255);
                accepted.write((words[offset + i] >>> 8) & 255);
            }
            bytes += n * 2L;
            return n;
        }

        @Override public long playedFrames() { return headBlocked || !playing ? 0 : bytes / 16; }
        @Override public void close() { closed = true; }
    }
    /** Models a paused device whose actual buffer can split an authenticated cycle. */
    private static class PrimingSink extends Sink {
        final int capacityFrames;
        final boolean exposeThreshold;
        volatile long bytesAtPlay;
        final CountDownLatch firstCycleWritten = new CountDownLatch(1);
        PrimingSink(int capacityFrames, boolean exposeThreshold) {
            this.capacityFrames = capacityFrames; this.exposeThreshold = exposeThreshold;
        }
        @Override public long startThresholdFrames() { return exposeThreshold ? capacityFrames : 0; }
        @Override public void play() { bytesAtPlay = bytes; super.play(); }
        @Override public int write(short[] words, int offset, int count) {
            int available = playing ? count : (int) ((capacityFrames * 16L - bytes) / 2);
            int n = Math.min(count, available);
            for (int i = 0; i < n; i++) {
                accepted.write(words[offset + i] & 255);
                accepted.write((words[offset + i] >>> 8) & 255);
            }
            bytes += n * 2L;
            if (bytes >= MatCarrierPlayer.CYCLE_BYTES) firstCycleWritten.countDown();
            return n;
        }
    }

    private static byte[] carrier(int seed) {
        byte[] bytes = new byte[MatCarrierPlayer.CYCLE_BYTES];
        for (int i = 8; i < bytes.length; i++) bytes[i] = (byte)(i * 31 + seed);
        bytes[0] = 0x72; bytes[1] = (byte)0xf8; bytes[2] = 0x1f; bytes[3] = 0x4e;
        bytes[4] = 0x16; bytes[6] = 2;
        return bytes;
    }

    private static boolean offer(MatCarrierConsumer consumer, byte[] bytes, long index) {
        return consumer.offerMatCycle(bytes, bytes.length, 1, 2, index, index * 960);
    }

    @Test(timeout = 5000) public void recoveryProgressRequiresCurrentEpochAndAdvancingHead() throws Exception {
        Sink sink = new Sink(); sink.headBlocked = true;
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertEquals(0, session.matPlaybackProgress(1, 2));
            assertTrue(offer(session, carrier(8), 0));
            assertTrue(sink.entered.await(1, TimeUnit.SECONDS));
            assertEquals(0, session.matPlaybackProgress(1, 2));
            sink.headBlocked = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (session.matPlaybackProgress(1, 2) == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, session.matPlaybackProgress(1, 2));
            assertEquals(0, session.matPlaybackProgress(3, 2));
            assertEquals(0, session.matPlaybackProgress(1, 3));
            session.close();
            assertEquals(0, session.matPlaybackProgress(1, 2));
        }
    }

    @Test public void stableRequiresThirtySecondsOfObservedAdvancesAfterEveryGap() {
        MatCarrierPlayer.PlaybackProgress progress = new MatCarrierPlayer.PlaybackProgress();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertEquals(0, progress.report(0));
        for (int i = 0; i <= 30; i++) progress.advanced(i * second);
        assertEquals(3, progress.report(30 * second));
        long resume = 30 * second + TimeUnit.MILLISECONDS.toNanos(1230);
        assertEquals(0, progress.report(resume));
        for (int i = 0; i < 30; i++) {
            progress.advanced(resume + i * second);
            assertEquals(1, progress.report(resume + i * second));
        }
        progress.advanced(resume + 30 * second);
        assertEquals(3, progress.report(resume + 30 * second));
    }

    @Test(timeout = 6000) public void refillAfterIdleHeadDoesNotReportPlaying() throws Exception {
        Sink sink = new Sink() {
            @Override public long playedFrames() {
                return Math.min(super.playedFrames(), MatCarrierPlayer.CYCLE_BYTES / 16);
            }
        };
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertTrue(offer(session, carrier(8), 0));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (session.player().firstPlayedNanos() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, session.matPlaybackProgress(1, 2));
            Thread.sleep(1230);
            assertTrue(offer(session, carrier(9), 1));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (session.player().writtenCycles() < 2 && System.nanoTime() < deadline) Thread.sleep(2);
            assertEquals(2, session.player().writtenCycles());
            assertEquals(0, session.matPlaybackProgress(1, 2));
        }
    }

    @Test(timeout = 5000) public void copiesBorrowedCyclesAndPreservesEveryByteAcrossShortWrites() throws Exception {
        Sink sink = new Sink();
        byte[] input = carrier(7), expected = input.clone();
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertTrue(offer(session, input, 0));
            Arrays.fill(input, (byte)0);
            assertTrue(session.endMatStream(1));
            assertArrayEquals(expected, sink.accepted.toByteArray());
            assertEquals(expected.length, session.player().submittedBytes());
            assertEquals("", session.player().submittedSha256());
            assertEquals(MatCarrierPlayer.State.COMPLETED, session.player().state());
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void rejectsMalformedCycleAndNonSequentialMetadata() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            Sink sink = new Sink();
            try (MatCarrierPlayer player = new MatCarrierPlayer(sink)) {
                player.start();
                assertTrue(player.awaitReady(1000));
                byte[] bytes = carrier(0);
                if (kind == 0) bytes[0] = 0;
                assertFalse(player.offerMatCycle(bytes, kind == 1 ? bytes.length - 1 : bytes.length,
                        1, 2, kind == 2 ? 1 : 0, kind == 3 ? 960 : 0));
                assertEquals(MatCarrierPlayer.State.FAILED, player.state());
            }
            assertTrue(sink.closed);
        }
    }

    @Test(timeout = 5000) public void doesNotMixDifferentSourceEpochs() throws Exception {
        try (MatCarrierPlayer player = new MatCarrierPlayer(new Sink())) {
            player.start();
            byte[] bytes = carrier(0);
            assertTrue(offer(player, bytes, 0));
            assertFalse(player.offerMatCycle(bytes, bytes.length, 3, 2, 1, 960));
            assertEquals(MatCarrierPlayer.State.FAILED, player.state());
        }
    }

    @Test(timeout = 5000) public void coldHdmiPlayCanHoldTheWriterWhileLiveCyclesArrive() throws Exception {
        CountDownLatch starting = new CountDownLatch(1), allowPlay = new CountDownLatch(1);
        CountDownLatch playReturned = new CountDownLatch(1), allowConsumption = new CountDownLatch(1);
        PrimingSink sink = new PrimingSink(MatCarrierPlayer.FRAMES_PER_CYCLE, true) {
            @Override public void play() {
                starting.countDown();
                try {
                    if (!allowPlay.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release HDMI");
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                super.play();
            }
            @Override public int write(short[] words, int offset, int count) {
                if (playing && allowConsumption.getCount() != 0) {
                    playReturned.countDown();
                    return 0;
                }
                return super.write(words, offset, count);
            }
            @Override public long playedFrames() { return allowConsumption.getCount() != 0 ? 0 : super.playedFrames(); }
        };
        try (MatPlaybackSession session = new MatPlaybackSession(sink, true)) {
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            try {
                for (int i = 0; i < 13; i++) {
                    byte[] frame = carrier(i);
                    assertTrue(offer(session.player(), frame, i));
                    expected.write(frame);
                    if (i == 0) assertTrue(starting.await(1, TimeUnit.SECONDS));
                    if (i == 6) {
                        allowPlay.countDown();
                        assertTrue(playReturned.await(1, TimeUnit.SECONDS));
                    }
                }
            } finally { allowPlay.countDown(); allowConsumption.countDown(); }
            assertTrue(session.endMatStream(13));
            assertEquals(1, sink.playCalls);
            assertArrayEquals(expected.toByteArray(), sink.accepted.toByteArray());
        }
    }

    @Test(timeout = 5000) public void playingTrackKeepsItsQueuedCyclesAcrossALongDeviceWrite() throws Exception {
        CountDownLatch stall = new CountDownLatch(1), enteredWrite = new CountDownLatch(1), resume = new CountDownLatch(1);
        PrimingSink sink = new PrimingSink(MatCarrierPlayer.FRAMES_PER_CYCLE, true) {
            @Override public int write(short[] words, int offset, int count) {
                if (stall.getCount() == 0) {
                    enteredWrite.countDown();
                    try {
                        if (!resume.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release write");
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
                return super.write(words, offset, count);
            }
        };
        try (MatPlaybackSession session = new MatPlaybackSession(sink, true)) {
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            try {
                for (int i = 0; i < 16; i++) {
                    byte[] frame = carrier(i);
                    assertTrue(offer(session.player(), frame, i));
                    expected.write(frame);
                    if (i == 0) {
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                        while (session.player().firstPlayedNanos() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                        assertTrue(session.player().firstPlayedNanos() != 0);
                        stall.countDown();
                    }
                    if (i == 1) assertTrue(enteredWrite.await(1, TimeUnit.SECONDS));
                }
            } finally { resume.countDown(); }
            assertTrue(session.endMatStream(16));
            assertEquals(1, sink.playCalls);
            assertArrayEquals(expected.toByteArray(), sink.accepted.toByteArray());
        }
    }

    @Test(timeout = 5000) public void transientFullQueueWaitsForTheSinkWithoutLosingACycle() throws Exception {
        Sink sink = new Sink(); sink.zero = true;
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 1, 1000, 1000)) {
            player.start();
            byte[] bytes = carrier(5);
            assertTrue(offer(player, bytes, 0));
            assertTrue(sink.entered.await(1, TimeUnit.SECONDS));
            assertTrue(offer(player, bytes, 1));
            boolean[] accepted = { false };
            Thread producer = new Thread(() -> accepted[0] = offer(player, bytes, 2));
            producer.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (producer.isAlive() && producer.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
                Thread.yield();
            assertEquals(Thread.State.TIMED_WAITING, producer.getState());
            sink.zero = false;
            producer.join(1000);
            assertFalse(producer.isAlive());
            assertTrue(accepted[0]);
            assertTrue(player.endMatStream(3));
            assertTrue(player.awaitCompletion(1000));
            assertEquals(3, player.writtenCycles());
            assertEquals(3L * MatCarrierPlayer.CYCLE_BYTES, player.submittedBytes());
            byte[] expected = new byte[3 * bytes.length];
            for (int i = 0; i < 3; i++) System.arraycopy(bytes, 0, expected, i * bytes.length, bytes.length);
            assertArrayEquals(expected, sink.accepted.toByteArray());
        }
    }

    @Test(timeout = 5000) public void queueOverflowFailsInsteadOfDroppingACycle() throws Exception {
        Sink sink = new Sink(); sink.zero = true;
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 1, 1000, 1000)) {
            player.start();
            byte[] bytes = carrier(0);
            assertTrue(offer(player, bytes, 0));
            assertTrue(sink.entered.await(1, TimeUnit.SECONDS));
            assertTrue(offer(player, bytes, 1));
            assertFalse(offer(player, bytes, 2));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.FAILED, player.state());
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void writerPublishesFirstFailureWhileProducerWaitsForSpace() throws Exception {
        CountDownLatch failWrite = new CountDownLatch(1);
        Sink sink = new Sink() {
            @Override public int write(short[] bytes, int offset, int count) {
                entered.countDown();
                try { failWrite.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
                throw new IllegalStateException("device removed mid-write");
            }
            @Override public void close() { throw new IllegalStateException("release failed"); }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 1, 1000, 1000)) {
            player.start();
            byte[] bytes = carrier(0);
            assertTrue(offer(player, bytes, 0));
            assertTrue(sink.entered.await(1, TimeUnit.SECONDS));
            assertTrue(offer(player, bytes, 1));
            java.util.concurrent.FutureTask<Boolean> pending = new java.util.concurrent.FutureTask<>(() -> offer(player, bytes, 2));
            Thread producer = new Thread(pending);
            producer.start();
            while (producer.getState() != Thread.State.TIMED_WAITING && !pending.isDone()) Thread.yield();
            failWrite.countDown();
            assertFalse(pending.get(1, TimeUnit.SECONDS));
            assertFalse(player.awaitCompletion(1000));
            assertTrue(player.error(), player.error().contains("device removed mid-write"));
            assertTrue(player.closeError().contains("release failed"));
            assertFalse(player.drained());
        } finally { failWrite.countDown(); }
    }

    @Test(timeout = 5000) public void deviceFailureFocusLossAndStopNotifyOnceWithTheAcceptedIdentity() throws Exception {
        for (int cause = 0; cause < 3; ++cause) {
            java.util.concurrent.atomic.AtomicInteger notifications = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<String>> focus =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final int fault = cause;
            Sink sink = new Sink() {
                @Override public void setFailureListener(java.util.function.Consumer<String> listener) { focus.set(listener); }
                @Override public int write(short[] bytes, int offset, int count) {
                    if (fault == 0) throw new IllegalStateException("ERROR_DEAD_OBJECT");
                    return super.write(bytes, offset, count);
                }
            };
            try (MatCarrierPlayer player = new MatCarrierPlayer(sink)) {
                player.setFailureListener((epoch, domain) -> {
                    assertEquals(1, epoch);
                    assertEquals(2, domain);
                    notifications.incrementAndGet();
                });
                player.start();
                assertTrue(offer(player, carrier(0), 0));
                if (cause == 1) focus.get().accept("MAT audio focus lost");
                else if (cause == 2) player.close();
                if (cause < 2) assertFalse(player.awaitCompletion(1000));
                player.close();
                assertEquals(1, notifications.get());
            }
        }
    }

    @Test(timeout = 5000) public void drainedMediaWithFailedCloseCannotComplete() throws Exception {
        Sink sink = new PrimingSink(1, true) {
            @Override public void close() { throw new IllegalStateException("release failed"); }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink)) {
            player.start();
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(player.endMatStream(1));
            assertFalse(player.awaitCompletion(1000));
            assertTrue(player.drained());
            assertTrue(player.error().contains("release failed"));
            assertEquals(MatCarrierPlayer.State.FAILED, player.state());
        }
    }

    @Test(timeout = 6000) public void lateCancelledConstructorRetainsWriterOwnershipUntilRelease() throws Exception {
        CountDownLatch preparing = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread[] writer = new Thread[1];
        java.util.concurrent.atomic.AtomicBoolean cancel = new java.util.concurrent.atomic.AtomicBoolean();
        Sink old = new Sink() {
            @Override public void prepare(java.util.function.BooleanSupplier cancelled) {
                writer[0] = Thread.currentThread();
                preparing.countDown();
                for (;;) {
                    try { release.await(); break; } catch (InterruptedException ignored) {}
                }
                if (!cancelled.getAsBoolean()) prepared = true; // Late open may only acquire focus while active.
            }
        };
        java.util.concurrent.FutureTask<MatPlaybackSession> setup = new java.util.concurrent.FutureTask<>(
                () -> new MatPlaybackSession(old, false, cancel::get));
        new Thread(setup).start();
        Sink next = new Sink();
        try {
            assertTrue(preparing.await(1, TimeUnit.SECONDS));
            cancel.set(true);
            try { setup.get(3, TimeUnit.SECONDS); fail(); }
            catch (java.util.concurrent.ExecutionException e) {
                assertTrue(e.getCause() instanceof MatCarrierPlayer.CleanupPending);
                assertEquals(1, e.getCause().getSuppressed().length);
            }
            try { new MatPlaybackSession(next); fail(); }
            catch (MatCarrierPlayer.CleanupPending expected) { assertFalse(next.prepared); }
        } finally {
            release.countDown();
            if (writer[0] != null) writer[0].join(1000);
        }
        assertFalse(writer[0].isAlive());
        assertTrue(old.closed);
        assertFalse(old.prepared);
        assertEquals(0, old.playCalls);
    }

    @Test(timeout = 5000) public void idleWriterCanDrainWhileProducerHoldsTheEnqueueMonitor() throws Exception {
        Thread[] outputThread = new Thread[1];
        Sink sink = new Sink() {
            @Override public void prepare() { outputThread[0] = Thread.currentThread(); }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 1, 1000, 1000)) {
            byte[] input = carrier(9);
            // Hold the same monitor as offerMatCycle while the empty queue poll
            // expires. The consumer must remain able to drain a subsequent burst
            // when a producer waits for space with this monitor held.
            synchronized (player) {
                player.start();
                assertTrue(player.awaitReady(1000));
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                while (outputThread[0].getState() != Thread.State.BLOCKED && System.nanoTime() < deadline)
                    Thread.sleep(1);
                assertTrue(offer(player, input, 0));
                assertTrue("Idle consumer blocked behind the producer", offer(player, input, 1));
                assertTrue(player.endMatStream(2));
            }
            assertTrue(player.awaitCompletion(1000));
            assertEquals(2, player.writtenCycles());
            byte[] expected = new byte[2 * input.length];
            System.arraycopy(input, 0, expected, 0, input.length);
            System.arraycopy(input, 0, expected, input.length, input.length);
            assertArrayEquals(expected, sink.accepted.toByteArray());
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void zeroProgressNegativeAndMisalignedWritesFailAndReleaseTheSink() throws Exception {
        for (int kind = 0; kind < 3; kind++) {
            Sink sink = new Sink();
            sink.zero = kind == 0; sink.negative = kind == 1; sink.invalidCount = kind == 2;
            try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 4, 30, 30)) {
                player.start();
                assertTrue(offer(player, carrier(0), 0));
                assertFalse(player.awaitCompletion(1000));
                assertEquals(MatCarrierPlayer.State.FAILED, player.state());
            }
            assertTrue(sink.closed);
        }
    }

    @Test(timeout = 5000) public void endWaitsForTheHardwarePlayheadBeforeClosing() throws Exception {
        Sink sink = new Sink(); sink.headBlocked = true;
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink)) {
            player.start();
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(player.endMatStream(1));
            assertFalse(player.awaitCompletion(50));
            assertFalse(sink.closed);
            sink.headBlocked = false;
            assertTrue(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.COMPLETED, player.state());
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void stuckPlayheadCannotReportSuccessfulEnd() throws Exception {
        Sink sink = new Sink(); sink.headBlocked = true;
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 4, 1000, 30)) {
            player.start();
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(player.endMatStream(1));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.FAILED, player.state());
            assertTrue(player.error().contains("drain"));
        }
    }

    @Test(timeout = 5000) public void cancellationDoesNotSynthesizeSuccessfulEnd() throws Exception {
        Sink sink = new Sink(); sink.zero = true;
        MatCarrierPlayer player = new MatCarrierPlayer(sink);
        player.start();
        try {
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(sink.entered.await(1, TimeUnit.SECONDS));
        } finally { player.close(); }
        assertEquals(MatCarrierPlayer.State.STOPPED, player.state());
        assertFalse(player.awaitCompletion(100));
        assertTrue(sink.closed);
        assertFalse(offer(player, carrier(0), 1));
    }

    @Test(timeout = 5000) public void rejectsEmptyAndMismatchedEndCounts() throws Exception {
        for (long count : new long[]{0, 2}) {
            try (MatCarrierPlayer player = new MatCarrierPlayer(new Sink())) {
                player.start();
                assertTrue(offer(player, carrier(0), 0));
                assertFalse(player.endMatStream(count));
                assertEquals(MatCarrierPlayer.State.FAILED, player.state());
            }
        }
    }

    @Test(timeout = 5000) public void failedSinkStartupDoesNotLeaveAnOutputThread() throws Exception {
        Sink sink = new Sink(); sink.failStart = true;
        try {
            new MatPlaybackSession(sink);
            fail("Unsupported output must fail setup");
        } catch (IllegalStateException expected) {
            assertTrue(expected.toString(), expected.getMessage().contains("unsupported HDMI route"));
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void closePreservesTheCallingThreadsInterrupt() throws Exception {
        MatCarrierPlayer player = new MatCarrierPlayer(new Sink());
        player.start();
        assertTrue(player.awaitReady(1000));
        try {
            Thread.currentThread().interrupt();
            player.close();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            player.close();
        }
    }

    @Test(timeout = 8000) public void slowHdmiInitializationCompletesInsideTheRecoveryWindow() throws Exception {
        Sink sink = new Sink() {
            @Override public void prepare() throws Exception { Thread.sleep(3500); super.prepare(); }
        };
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertTrue(sink.prepared);
            assertEquals(0, session.player().receivedCycles());
            assertFalse(sink.playing);
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void setupIsReadyWithoutWaitingForPayloadOrStartingPlayback() throws Exception {
        PrimingSink sink = new PrimingSink(16388, true);
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertTrue(sink.prepared);
            assertEquals(0, sink.playCalls);
            assertEquals(0, session.player().submittedBytes());
        }
        assertTrue(sink.closed);
    }

    @Test(timeout = 5000) public void primesActualCapacityAndContinuesTheSamePartialCycle() throws Exception {
        for (int capacityFrames : new int[]{7680, 16388, 24000}) {
            PrimingSink sink = new PrimingSink(capacityFrames, true);
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            int cycles = (capacityFrames + MatCarrierPlayer.FRAMES_PER_CYCLE - 1) /
                    MatCarrierPlayer.FRAMES_PER_CYCLE + 1;
            try (MatPlaybackSession session = new MatPlaybackSession(sink, true)) {
                for (int i = 0; i < cycles; i++) {
                    byte[] input = carrier(i);
                    expected.write(input);
                    assertTrue(offer(session, input, i));
                    Arrays.fill(input, (byte) 0); // The JNI input array may be reused immediately.
                }
                assertTrue(session.endMatStream(cycles));
                assertEquals(1, sink.playCalls);
                assertEquals(capacityFrames * 16L, sink.bytesAtPlay);
                assertEquals(capacityFrames, session.player().primedFrames());
                assertArrayEquals(expected.toByteArray(), sink.accepted.toByteArray());
                assertEquals(MatCarrierPlayer.hex(MessageDigest.getInstance("SHA-256").digest(expected.toByteArray())),
                        session.player().submittedSha256());
                assertTrue(session.player().playNanos() >= session.player().firstPayloadNanos());
                assertTrue(session.player().firstPlayedNanos() >= session.player().playNanos());
            }
        }
    }

    @Test(timeout = 5000) public void zeroWriteAtCapacityStartsPlaybackWithoutDroppingTheTail() throws Exception {
        PrimingSink sink = new PrimingSink(7680, false);
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            for (int i = 0; i < 3; i++) assertTrue(offer(session, carrier(i), i));
            assertTrue(session.endMatStream(3));
            assertEquals(1, sink.playCalls);
            assertEquals(7680 * 16L, sink.bytesAtPlay);
            assertEquals(3L * MatCarrierPlayer.CYCLE_BYTES, sink.bytes);
        }
    }

    @Test(timeout = 5000) public void shortEosStartsPlaybackEvenWithoutAShortWrite() throws Exception {
        PrimingSink sink = new PrimingSink(16388, true);
        byte[] input = carrier(4);
        try (MatPlaybackSession session = new MatPlaybackSession(sink)) {
            assertTrue(offer(session, input, 0));
            assertTrue(session.endMatStream(1));
            assertEquals(1, sink.playCalls);
            assertEquals(input.length, sink.bytesAtPlay);
            assertArrayEquals(input, sink.accepted.toByteArray());
        }
    }

    @Test(timeout = 5000) public void insufficientPrimeThatCannotPlayFailsItsBoundedDrain() throws Exception {
        PrimingSink sink = new PrimingSink(16388, true); sink.headBlocked = true;
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, 4, 1000, 30)) {
            player.start();
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(player.endMatStream(1));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(1, sink.playCalls);
            assertTrue(player.error().contains("drain"));
        }
    }

    @Test(timeout = 5000) public void cancellationDuringPreparationAndPrimingDoesNotStartPlayback() throws Exception {
        CountDownLatch preparing = new CountDownLatch(1);
        Sink preparingSink = new Sink() {
            @Override public void prepare() throws InterruptedException {
                preparing.countDown();
                new CountDownLatch(1).await();
            }
        };
        MatCarrierPlayer preparingPlayer = new MatCarrierPlayer(preparingSink);
        preparingPlayer.start();
        assertTrue(preparing.await(1, TimeUnit.SECONDS));
        preparingPlayer.close();
        assertTrue(preparingSink.closed);
        assertEquals(0, preparingSink.playCalls);

        PrimingSink primingSink = new PrimingSink(16388, true);
        try (MatCarrierPlayer player = new MatCarrierPlayer(primingSink)) {
            player.start();
            assertTrue(offer(player, carrier(0), 0));
            assertTrue(primingSink.firstCycleWritten.await(1, TimeUnit.SECONDS));
            player.close();
            assertEquals(MatCarrierPlayer.State.STOPPED, player.state());
        }
        assertTrue(primingSink.closed);
        assertEquals(0, primingSink.playCalls);
    }

    @Test public void closingDiagnosticsTolerateAnUninitializedTrackAndAResetPlaybackHead() {
        MatAudioTrackSink.logClosingProgress(() -> false, () -> fail("uninitialized track queried"));
        MatAudioTrackSink.logClosingProgress(() -> true, () -> {
            throw new IllegalStateException("playhead reset while closing");
        });
    }

    @Test(timeout = 4000) public void supersededPreparationRetiresWithoutAFailureOrAPlayCall() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        Sink output = new Sink() {
            @Override public void prepare() throws Exception {
                cancelled.set(true);
                throw new InterruptedException("prepare retired");
            }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(output, false, cancelled::get)) {
            player.start();
            assertFalse(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.STOPPED, player.state());
            assertEquals("", player.error());
            assertTrue(output.closed);
            assertEquals(0, output.playCalls);
        }
    }

    @Test(timeout = 4000) public void cancellationDuringPrimingStopsBeforeAnotherWrite() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        Sink output = new Sink() {
            @Override public int write(short[] words, int offset, int count) {
                int result = super.write(words, offset, count);
                cancelled.set(true);
                return result;
            }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(output, false, cancelled::get)) {
            player.start();
            assertTrue(player.awaitReady(1000));
            assertTrue(offer(player, carrier(0), 0));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.STOPPED, player.state());
            assertEquals(0, output.playCalls);
            assertTrue(output.bytes > 0 && output.bytes < MatCarrierPlayer.CYCLE_BYTES);
        }
    }

    @Test(timeout = 5000) public void failedPartialSubmissionHashesOnlyTheAcceptedPrefix() throws Exception {
        Sink sink = new Sink() {
            @Override public int write(short[] words, int offset, int count) {
                if (bytes != 0) return -6;
                return super.write(words, offset, count);
            }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink, true)) {
            player.start();
            assertTrue(offer(player, carrier(3), 0));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(1024, player.submittedBytes());
            assertEquals(MatCarrierPlayer.hex(MessageDigest.getInstance("SHA-256").digest(sink.accepted.toByteArray())),
                    player.submittedSha256());
        }
    }

    @Test(timeout = 5000) public void failedPlayAfterPrimingReleasesTheTrackWithoutSuccessfulEos() throws Exception {
        PrimingSink sink = new PrimingSink(MatCarrierPlayer.FRAMES_PER_CYCLE, true) {
            @Override public void play() { throw new IllegalStateException("device refused play"); }
        };
        try (MatCarrierPlayer player = new MatCarrierPlayer(sink)) {
            player.start();
            assertTrue(player.awaitReady(1000));
            assertTrue(offer(player, carrier(0), 0));
            assertFalse(player.awaitCompletion(1000));
            assertEquals(MatCarrierPlayer.State.FAILED, player.state());
            assertTrue(player.error().contains("device refused play"));
            assertTrue(sink.closed);
        }
    }
}
