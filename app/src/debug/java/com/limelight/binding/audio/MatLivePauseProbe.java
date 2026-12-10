package com.limelight.binding.audio;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.limelight.LimeLog;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shell-only, one explicit Pause in an already playing native MAT stream. */
public final class MatLivePauseProbe extends BroadcastReceiver {
    private static volatile Controller live;

    static MatClockDrift createController(boolean enabled) {
        Controller controller = new Controller(enabled);
        live = controller;
        return controller;
    }

    static final class Controller extends MatClockDrift {
        private static final long FRESH = TimeUnit.SECONDS.toNanos(1);
        private final AtomicBoolean armed = new AtomicBoolean();
        private volatile long lastBoundary;
        private long probeIndex = -1;

        Controller(boolean enabled) { super(enabled); }

        boolean arm(long now) {
            long boundary = lastBoundary;
            return boundary != 0 && now - boundary < FRESH && armed.compareAndSet(false, true);
        }

        @Override Action atBoundary(long index, long now) {
            long previous = lastBoundary;
            lastBoundary = now;
            if (armed.getAndSet(false) && now - previous < FRESH) {
                probeIndex = index;
                return Action.INSERT;
            }
            return super.atBoundary(index, now);
        }

        @Override void didInsert(long index) {
            super.didInsert(index);
            if (probeIndex == index) {
                LimeLog.info("MAT_LIVE_PAUSE_WRITTEN inputIndex=" + index + " insertedCycles=" + insertedCycles);
                probeIndex = -1;
            }
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        Controller controller = live;
        boolean armed = controller != null && controller.arm(System.nanoTime());
        setResultData(armed ? "armed" : "no active boundary or request already armed");
    }
}
