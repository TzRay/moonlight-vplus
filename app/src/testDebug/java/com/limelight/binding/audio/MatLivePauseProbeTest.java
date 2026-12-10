package com.limelight.binding.audio;

import org.junit.Test;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class MatLivePauseProbeTest {
    @Test public void explicitRequestOnlyAppliesOnceToAnAdvancingSession() {
        long now = TimeUnit.SECONDS.toNanos(2);
        MatLivePauseProbe.Controller controller = new MatLivePauseProbe.Controller(false);
        assertFalse(controller.arm(now));
        assertEquals(MatClockDrift.Action.KEEP, controller.atBoundary(100, now));
        assertTrue(controller.arm(now + 1));
        assertFalse(controller.arm(now + 2));
        assertEquals(MatClockDrift.Action.INSERT, controller.atBoundary(101, now + 3));
        assertEquals(MatClockDrift.Action.KEEP, controller.atBoundary(102, now + 4));
        assertTrue(controller.arm(now + 5));
        assertEquals(MatClockDrift.Action.KEEP, controller.atBoundary(103, now * 2));
        assertFalse(controller.arm(now * 3));
        assertFalse(new MatLivePauseProbe.Controller(false).arm(now * 3));
    }
}
