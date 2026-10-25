package com.mcpocket.poc;

/** Monotonic idle window; active work renews it. */
final class AgentUnlockLease {
    static final long IDLE_MS = 900_000L;
    private long deadline;
    private boolean granted;

    synchronized void grant(long now) {
        granted = true;
        deadline = now + IDLE_MS;
    }

    synchronized boolean active(long now) { return granted && remaining(now) > 0L; }
    synchronized long remaining(long now) {
        return granted ? Math.max(0L, deadline - now) : 0L;
    }
    synchronized void clear() { granted = false; deadline = 0L; }
}
