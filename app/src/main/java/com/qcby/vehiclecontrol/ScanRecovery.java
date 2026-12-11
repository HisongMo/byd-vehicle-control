package com.qcby.vehiclecontrol;

final class ScanRecovery {
    static final long SIGNAL_TIMEOUT_MILLIS = 12_000;
    private static final long RESTART_AFTER_MILLIS = 1_000;
    private long startedAt = -1;
    private long seenAt = -1;

    void reset() {
        startedAt = -1;
        seenAt = -1;
    }

    void started(long now) {
        startedAt = now;
    }

    void seen(long now) {
        seenAt = now;
    }

    boolean missing(long now) {
        return seenAt < 0 || now - seenAt >= SIGNAL_TIMEOUT_MILLIS;
    }

    boolean restartDue(long now) {
        return startedAt >= 0 && now - Math.max(startedAt, seenAt) >= RESTART_AFTER_MILLIS;
    }
}
