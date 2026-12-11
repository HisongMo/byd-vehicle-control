package com.qcby.vehiclecontrol;

final class ProximityLogic {
    enum Crossing { NEAR, FAR }

    private final int near;
    private final int far;
    private final long cooldownMillis;
    private final boolean autoUnlock;
    private final boolean autoLock;
    private Crossing stable;
    private Crossing previous;
    private Crossing candidate;
    private int samples;
    private long since;
    private long nextCommand;

    ProximityLogic(int near, int far, int cooldownSeconds, boolean autoUnlock, boolean autoLock) {
        this.near = near;
        this.far = far;
        cooldownMillis = 1000L * cooldownSeconds;
        this.autoUnlock = autoUnlock;
        this.autoLock = autoLock;
    }

    Crossing observe(int rssi, long time) {
        Crossing zone = rssi >= near ? Crossing.NEAR : rssi <= far ? Crossing.FAR : null;
        if (zone == null || zone == stable) {
            resetCandidate();
            return null;
        }
        if (zone != candidate) {
            candidate = zone;
            samples = 1;
            since = time;
            return null;
        }
        samples++;
        boolean enabled = zone == Crossing.NEAR ? autoUnlock : autoLock;
        if (samples < 3 || time - since < 800 || (enabled && time < nextCommand)) return null;
        previous = stable;
        stable = zone;
        resetCandidate();
        if (previous == null && zone == Crossing.FAR) return null;
        if (!enabled) return null;
        nextCommand = time + cooldownMillis;
        return zone;
    }

    void retryBeforeCommand(Crossing event, long time) {
        if (stable != event) return;
        stable = previous;
        resetCandidate();
        nextCommand = time + 5_000;
    }

    long cooldownSeconds(long time) {
        return Math.max(0, (nextCommand - time + 999) / 1000);
    }

    boolean handled(Crossing zone) {
        return stable == zone;
    }

    void signalLost() {
        stable = null;
        previous = null;
        resetCandidate();
    }

    void resetCandidate() {
        candidate = null;
        samples = 0;
    }
}
