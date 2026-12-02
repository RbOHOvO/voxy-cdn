package dev.vox.lss.mctg.client;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * Distance-ranked parked-work table backed by an augmented AVL tree ({@link TimedRanks})
 * for O(log N) nearest-eligible lookup under engine-readiness generations and retry deadlines,
 * plus dual Chebyshev axis indexes ({@code byX}, {@code byZ}) for O(K log N) out-of-range pruning
 * and lazy O(N log N) batch rerank on player movement.
 */
final class RankedWorkTable<K, V extends RankedWorkTable.ParkedWork> {

    interface ParkedWork {
        boolean waitingForEngine();
        long fallbackWakeAtMs();
        long parkedAtReadyGen();
        long readyAtMs();
    }

    @FunctionalInterface
    interface DistanceFunction {
        long distanceSq(long x, long z);
    }

    record Ranked<K, V extends ParkedWork>(
            K key, V value, long distSq, long order) implements Comparable<Ranked<K, V>> {
        @Override
        public int compareTo(Ranked<K, V> other) {
            int cmp = Long.compare(distSq, other.distSq);
            return cmp != 0 ? cmp : Long.compare(order, other.order);
        }
    }

    // Augmented AVL tree ordered by (distance, insertion order), caching earliest wake and retry
    // deadlines per subtree so readiness-generation edges wake backlogs in O(log N) without moving nodes.
    private static final class TimedRanks<K, V extends ParkedWork> {
        private Ranked<K, V> entry;
        private int height;
        private TimedRanks<K, V> left, right;
        private long newestGeneration, minWake, minRetry, minWakeAndRetry, minRetryBeforeNewest;
        private boolean hasOlderGeneration;

        TimedRanks(Ranked<K, V> entry) {
            this.entry = entry;
            update();
        }

        private void update() {
            height = 1 + Math.max(height(left), height(right));
            newestGeneration = entry.value.parkedAtReadyGen();
            hasOlderGeneration = false;
            minRetryBeforeNewest = Long.MAX_VALUE;
            minWake = entry.value.fallbackWakeAtMs();
            minRetry = entry.value.readyAtMs();
            minWakeAndRetry = Math.max(minWake, minRetry);
            if (left != null) include(left);
            if (right != null) include(right);
        }

        private void include(TimedRanks<K, V> child) {
            if (child.newestGeneration > newestGeneration) {
                minRetryBeforeNewest = Math.min(minRetry, child.minRetryBeforeNewest);
                newestGeneration = child.newestGeneration;
                hasOlderGeneration = true;
            } else if (child.newestGeneration < newestGeneration) {
                minRetryBeforeNewest = Math.min(minRetryBeforeNewest, child.minRetry);
                hasOlderGeneration = true;
            } else {
                minRetryBeforeNewest = Math.min(minRetryBeforeNewest, child.minRetryBeforeNewest);
                hasOlderGeneration |= child.hasOlderGeneration;
            }
            minWakeAndRetry = Math.min(minWakeAndRetry, child.minWakeAndRetry);
            minWake = Math.min(minWake, child.minWake);
            minRetry = Math.min(minRetry, child.minRetry);
        }

        private static <K, V extends ParkedWork> TimedRanks<K, V> rotate(TimedRanks<K, V> root, boolean left) {
            TimedRanks<K, V> next = left ? root.right : root.left;
            if (left) {
                root.right = next.left;
                next.left = root;
            } else {
                root.left = next.right;
                next.right = root;
            }
            root.update();
            next.update();
            return next;
        }

        private static int height(TimedRanks<?, ?> node) {
            return node == null ? 0 : node.height;
        }

        private TimedRanks<K, V> balance() {
            update();
            if (height(left) > height(right) + 1) {
                if (height(left.right) > height(left.left)) left = rotate(left, true);
                return rotate(this, false);
            }
            if (height(right) > height(left) + 1) {
                if (height(right.left) > height(right.right)) right = rotate(right, false);
                return rotate(this, true);
            }
            return this;
        }

        static <K, V extends ParkedWork> TimedRanks<K, V> insert(TimedRanks<K, V> root, Ranked<K, V> entry) {
            if (root == null) return new TimedRanks<>(entry);
            if (entry.compareTo(root.entry) < 0) root.left = insert(root.left, entry);
            else root.right = insert(root.right, entry);
            return root.balance();
        }

        static <K, V extends ParkedWork> TimedRanks<K, V> buildBalanced(Ranked<K, V>[] sorted, int lo, int hi) {
            if (lo > hi) return null;
            int mid = (lo + hi) >>> 1;
            TimedRanks<K, V> node = new TimedRanks<>(sorted[mid]);
            node.left = buildBalanced(sorted, lo, mid - 1);
            node.right = buildBalanced(sorted, mid + 1, hi);
            node.update();
            return node;
        }

        static <K, V extends ParkedWork> TimedRanks<K, V> remove(TimedRanks<K, V> root, Ranked<K, V> entry) {
            int cmp = entry.compareTo(root.entry);
            if (cmp < 0) {
                root.left = remove(root.left, entry);
            } else if (cmp > 0) {
                root.right = remove(root.right, entry);
            } else {
                if (root.left == null) return root.right;
                if (root.right == null) return root.left;
                var successor = root.right;
                while (successor.left != null) successor = successor.left;
                root.entry = successor.entry;
                root.right = remove(root.right, successor.entry);
            }
            return root.balance();
        }

        Ranked<K, V> nearest(long generation, long now, long retryLimit) {
            boolean wait = entry.value.waitingForEngine();
            if (minRetry > retryLimit) return null;
            if (wait && newestGeneration == generation) {
                long earliest = retryLimit == Long.MAX_VALUE ? minWake : minWakeAndRetry;
                if (earliest > now && !(hasOlderGeneration && minRetryBeforeNewest <= retryLimit)) return null;
            }
            Ranked<K, V> candidate = left == null ? null : left.nearest(generation, now, retryLimit);
            if (candidate != null) return candidate;
            if (entry.value.readyAtMs() <= retryLimit && (!wait
                    || entry.value.parkedAtReadyGen() < generation || entry.value.fallbackWakeAtMs() <= now)) {
                return entry;
            }
            return right == null ? null : right.nearest(generation, now, retryLimit);
        }
    }

    private static <K, V extends ParkedWork> Ranked<K, V> nearer(Ranked<K, V> a, Ranked<K, V> b) {
        if (a == null) return b;
        return b == null || a.compareTo(b) <= 0 ? a : b;
    }

    private final LinkedHashMap<K, Ranked<K, V>> entries = new LinkedHashMap<>();
    private final TreeSet<Ranked<K, V>> timed = new TreeSet<>();
    private final TreeSet<Ranked<K, V>> immediate = new TreeSet<>();
    private final TreeSet<K> byX, byZ;
    private final ToLongFunction<K> xCoord, zCoord;
    private final DistanceFunction distanceFn;
    private TimedRanks<K, V> parked, retries;
    private long nextOrder;
    private int waiterCount;
    private boolean rankDirty;
    private int checkedX, checkedZ, checkedLimit = -1;

    RankedWorkTable(
            ToLongFunction<K> xCoord,
            ToLongFunction<K> zCoord,
            Function<K, String> dimension,
            DistanceFunction distanceFn) {
        this.xCoord = xCoord;
        this.zCoord = zCoord;
        this.distanceFn = distanceFn;
        this.byX = new TreeSet<>(Comparator.comparingLong(xCoord).thenComparingLong(zCoord).thenComparing(dimension));
        this.byZ = new TreeSet<>(Comparator.comparingLong(zCoord).thenComparingLong(xCoord).thenComparing(dimension));
    }

    V get(K key) {
        var e = entries.get(key);
        return e == null ? null : e.value;
    }

    boolean containsKey(K key) { return entries.containsKey(key); }
    boolean isEmpty() { return entries.isEmpty(); }
    int size() { return entries.size(); }
    boolean hasWaiters() { return waiterCount > 0; }
    K oldestKey() { return entries.firstEntry().getKey(); }

    Ranked<K, V> farthest() {
        ensureRanked();
        if (immediate.isEmpty()) return timed.last();
        if (timed.isEmpty()) return immediate.last();
        var a = immediate.last();
        var b = timed.last();
        return a.compareTo(b) >= 0 ? a : b;
    }

    V put(K key, V value) {
        var old = entries.get(key);
        if (old == null) {
            checkedLimit = -1;
            byX.add(key);
            byZ.add(key);
        } else {
            if (old.value.waitingForEngine()) {
                waiterCount = Math.max(0, waiterCount - 1);
            }
            if (!rankDirty) {
                removeRank(old);
            }
        }
        if (value.waitingForEngine()) {
            waiterCount++;
        }
        long x = xCoord.applyAsLong(key), z = zCoord.applyAsLong(key);
        var e = new Ranked<>(key, value, distanceFn.distanceSq(x, z), old == null ? ++nextOrder : old.order);
        entries.put(key, e);
        if (!rankDirty) {
            addRank(e);
        }
        return old == null ? null : old.value;
    }

    V remove(K key) {
        var e = entries.remove(key);
        if (e == null) return null;
        byX.remove(key);
        byZ.remove(key);
        if (e.value.waitingForEngine()) {
            waiterCount = Math.max(0, waiterCount - 1);
        }
        if (!rankDirty) {
            removeRank(e);
        }
        return e.value;
    }

    private void addRank(Ranked<K, V> e) {
        if (e.value.waitingForEngine()) parked = TimedRanks.insert(parked, e);
        else if (e.value.readyAtMs() != 0L) retries = TimedRanks.insert(retries, e);
        else {
            immediate.add(e);
            return;
        }
        timed.add(e);
    }

    private void removeRank(Ranked<K, V> e) {
        if (e.value.waitingForEngine()) parked = TimedRanks.remove(parked, e);
        else if (e.value.readyAtMs() != 0L) retries = TimedRanks.remove(retries, e);
        else {
            immediate.remove(e);
            return;
        }
        timed.remove(e);
    }

    Ranked<K, V> nearest(long engineReadyGeneration, boolean sinkReady, long now, long retryLimit) {
        ensureRanked();
        var best = immediate.isEmpty() || retryLimit < 0L ? null : immediate.first();
        if (retries != null) best = nearer(best, retries.nearest(engineReadyGeneration, now, retryLimit));
        if (parked != null && sinkReady) {
            best = nearer(best, parked.nearest(engineReadyGeneration, now, retryLimit));
        }
        return best;
    }

    void discardOutside(boolean hasPlayerPos, int playerCx, int playerCz, int limit, Consumer<K> discard) {
        if (isEmpty() || !hasPlayerPos || limit == Integer.MAX_VALUE) return;
        if (checkedLimit >= 0 && checkedX == playerCx && checkedZ == playerCz && limit >= checkedLimit) return;
        discardOutsideAxis(byX, xCoord, playerCx, limit, discard);
        discardOutsideAxis(byZ, zCoord, playerCz, limit, discard);
        checkedX = playerCx;
        checkedZ = playerCz;
        checkedLimit = limit;
    }

    private void discardOutsideAxis(
            TreeSet<K> axis, ToLongFunction<K> coord, int center, int limit, Consumer<K> discard) {
        while (!axis.isEmpty() && coord.applyAsLong(axis.first()) < (long) center - limit) {
            discard.accept(axis.first());
        }
        while (!axis.isEmpty() && coord.applyAsLong(axis.last()) > (long) center + limit) {
            discard.accept(axis.last());
        }
    }

    void rerank() {
        if (entries.isEmpty()) {
            rankDirty = false;
            clearRanks();
            return;
        }
        rankDirty = true;
        clearRanks();
    }

    @SuppressWarnings("unchecked")
    private void ensureRanked() {
        if (!rankDirty) return;
        rankDirty = false;
        clearRanks();
        int n = entries.size();
        if (n == 0) return;
        Ranked<K, V>[] all = (Ranked<K, V>[]) new Ranked<?, ?>[n];
        int idx = 0;
        for (var mapEntry : entries.entrySet()) {
            K key = mapEntry.getKey();
            Ranked<K, V> old = mapEntry.getValue();
            long distSq = distanceFn.distanceSq(xCoord.applyAsLong(key), zCoord.applyAsLong(key));
            Ranked<K, V> updated = new Ranked<>(key, old.value, distSq, old.order);
            mapEntry.setValue(updated);
            all[idx++] = updated;
        }
        Arrays.sort(all, 0, n);
        int parkedLen = 0;
        int retryLen = 0;
        Ranked<K, V>[] parkedArr = null;
        Ranked<K, V>[] retryArr = null;
        for (int i = 0; i < n; i++) {
            Ranked<K, V> e = all[i];
            if (e.value.waitingForEngine()) {
                if (parkedArr == null) parkedArr = (Ranked<K, V>[]) new Ranked<?, ?>[n - i];
                parkedArr[parkedLen++] = e;
                timed.add(e);
            } else if (e.value.readyAtMs() != 0L) {
                if (retryArr == null) retryArr = (Ranked<K, V>[]) new Ranked<?, ?>[n - i];
                retryArr[retryLen++] = e;
                timed.add(e);
            } else {
                immediate.add(e);
            }
        }
        if (parkedLen > 0) {
            parked = TimedRanks.buildBalanced(parkedArr, 0, parkedLen - 1);
        }
        if (retryLen > 0) {
            retries = TimedRanks.buildBalanced(retryArr, 0, retryLen - 1);
        }
    }

    private void clearRanks() {
        timed.clear();
        immediate.clear();
        parked = null;
        retries = null;
    }

    void clear() {
        entries.clear();
        byX.clear();
        byZ.clear();
        clearRanks();
        nextOrder = 0;
        waiterCount = 0;
        rankDirty = false;
        checkedLimit = -1;
    }
}
