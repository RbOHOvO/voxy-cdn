package dev.vox.lss.common.cdn;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Lightweight, monotonic-clock token bucket rate limiter retained for optional Velocity Bridge
 * global origin-pull bandwidth capping ({@code <= 0} means unlimited zero-overhead fast path).
 *
 * <p>Supports bounded single-object debt overdraft: when a legitimate large {@code .v22r} Base
 * exceeds {@code burstBytes}, it is admitted as long as {@code availableTokens > 0} (not currently
 * in debt), driving {@code availableTokens} negative until repaid at {@code bytesPerSecond}.
 */
public final class TokenBucketRateLimiter {
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final LongSupplier nanoClock;
    private volatile long bytesPerSecond;
    private long burstBytes;
    private double availableTokens;
    private long lastRefillNanos;
    private final LongAdder totalConsumedBytes = new LongAdder();

    public TokenBucketRateLimiter(long bytesPerSecond) {
        this(bytesPerSecond, defaultBurst(bytesPerSecond), System::nanoTime);
    }

    public TokenBucketRateLimiter(long bytesPerSecond, long burstBytes, LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.lastRefillNanos = nanoClock.getAsLong();
        reconfigure(bytesPerSecond, burstBytes);
    }

    public synchronized void reconfigure(long newBytesPerSecond, long newBurstBytes) {
        refillLocked(nanoClock.getAsLong());
        long clampedBps = Math.max(0L, newBytesPerSecond);
        this.burstBytes = clampedBps == 0L ? 0L : Math.max(Math.max(4096L, newBurstBytes), clampedBps / 4L);
        if (this.bytesPerSecond == 0L || this.availableTokens > this.burstBytes) {
            this.availableTokens = this.burstBytes;
        }
        this.bytesPerSecond = clampedBps;
    }

    public synchronized void reconfigure(long newBytesPerSecond) {
        reconfigure(newBytesPerSecond, defaultBurst(newBytesPerSecond));
    }

    public long bytesPerSecond() {
        return bytesPerSecond;
    }

    public long burstBytes() {
        return burstBytes;
    }

    public long totalConsumedBytes() {
        return totalConsumedBytes.sum();
    }

    /**
     * Attempts non-blocking token consumption. Objects larger than {@code burstBytes} are allowed
     * to overdraft once whenever {@code availableTokens > 0}, preventing permanent HTTP 503 on
     * large {@code .v22r} Bases under low configured {@code bytesPerSecond}; subsequent requests
     * are rejected until refilled tokens pay off the negative debt.
     */
    public boolean tryAcquire(int bytes) {
        if (bytes <= 0 || bytesPerSecond <= 0L) {
            if (bytes > 0) totalConsumedBytes.add(bytes);
            return true;
        }
        synchronized (this) {
            if (bytesPerSecond <= 0L) {
                totalConsumedBytes.add(bytes);
                return true;
            }
            refillLocked(nanoClock.getAsLong());
            if (availableTokens >= bytes || (bytes > burstBytes && availableTokens > 0.0)) {
                availableTokens -= bytes;
                totalConsumedBytes.add(bytes);
                return true;
            }
            return false;
        }
    }

    private void refillLocked(long nowNanos) {
        long elapsed = nowNanos - lastRefillNanos;
        if (elapsed <= 0L) return;
        lastRefillNanos = nowNanos;
        if (bytesPerSecond <= 0L) return;
        availableTokens = Math.min(burstBytes, availableTokens + (elapsed / NANOS_PER_SECOND) * bytesPerSecond);
    }

    private static long defaultBurst(long bps) {
        return bps <= 0L ? 0L : Math.max(64L * 1024L, bps / 2L);
    }
}
