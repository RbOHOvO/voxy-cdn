package dev.vox.lss.common.cdn;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Per-key SingleFlight request coalescer with bounded waiters and race-free reference-counted
 * cancellation: joins and last-waiter cancellations are serialized atomically inside
 * {@link ConcurrentHashMap#compute} so a newly arriving waiter can NEVER join a flight
 * that is being cancelled.
 */
public final class SingleFlightCoalescer<K, V> {
    public static final class CoalescerOverloadedException extends IllegalStateException {
        CoalescerOverloadedException(Object key) { super("SingleFlight waiter cap exceeded for key: " + key); }
    }

    private static final class Flight<V> {
        final CompletableFuture<V> shared = new CompletableFuture<>();
        int waiters = 0;
        boolean closed = false;
        volatile CompletableFuture<V> upstream;
    }

    private final ConcurrentHashMap<K, Flight<V>> inFlight = new ConcurrentHashMap<>();
    private final int maxWaitersPerKey;
    private final AtomicInteger coalescedHits = new AtomicInteger();

    public SingleFlightCoalescer(int maxWaitersPerKey) {
        this.maxWaitersPerKey = Math.max(1, maxWaitersPerKey);
    }

    public CompletableFuture<V> execute(K key, Supplier<CompletableFuture<V>> loader) {
        final boolean[] isOwner = new boolean[1];
        final boolean[] rejected = new boolean[1];

        Flight<V> flight = inFlight.compute(key, (k, existing) -> {
            if (existing != null && !existing.closed) {
                if (existing.waiters >= maxWaitersPerKey) {
                    rejected[0] = true;
                    return existing;
                }
                existing.waiters++;
                coalescedHits.incrementAndGet();
                return existing;
            }
            Flight<V> created = new Flight<>();
            created.waiters = 1;
            isOwner[0] = true;
            return created;
        });

        if (rejected[0]) {
            CompletableFuture<V> fail = new CompletableFuture<>();
            fail.completeExceptionally(new CoalescerOverloadedException(key));
            return fail;
        }

        if (isOwner[0]) {
            CompletableFuture<V> upstream;
            try {
                upstream = loader.get();
            } catch (Throwable t) {
                finishFlight(key, flight, null, t);
                return CompletableFuture.failedFuture(t);
            }
            flight.upstream = upstream;
            if (flight.closed) {
                upstream.cancel(true);
            } else {
                upstream.whenComplete((val, err) -> finishFlight(key, flight, val, err));
            }
        }

        CompletableFuture<V> callerFuture = new CompletableFuture<>();
        flight.shared.whenComplete((val, err) -> {
            if (err != null) {
                callerFuture.completeExceptionally(err);
            } else {
                callerFuture.complete(val);
            }
        });
        callerFuture.whenComplete((v, err) -> {
            if (callerFuture.isCancelled()) {
                boolean[] shouldCancel = new boolean[1];
                inFlight.computeIfPresent(key, (k, cur) -> {
                    if (cur != flight) return cur;
                    cur.waiters--;
                    if (cur.waiters <= 0 && !cur.closed) {
                        cur.closed = true;
                        shouldCancel[0] = true;
                        return null; // atomically remove before cancelling!
                    }
                    return cur;
                });
                if (shouldCancel[0]) {
                    flight.shared.cancel(true);
                    CompletableFuture<V> up = flight.upstream;
                    if (up != null) up.cancel(true);
                }
            }
        });
        return callerFuture;
    }

    private void finishFlight(K key, Flight<V> flight, V val, Throwable err) {
        inFlight.computeIfPresent(key, (k, cur) -> {
            if (cur == flight) {
                cur.closed = true;
                return null;
            }
            return cur;
        });
        if (err != null) {
            flight.shared.completeExceptionally(err);
        } else {
            flight.shared.complete(val);
        }
    }

    public int coalescedHits() { return coalescedHits.get(); }
}
