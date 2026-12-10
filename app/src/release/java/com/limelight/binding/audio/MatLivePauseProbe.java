package com.limelight.binding.audio;

final class MatLivePauseProbe {
    static MatClockDrift createController(boolean enabled) {
        return new MatClockDrift(enabled);
    }
}
