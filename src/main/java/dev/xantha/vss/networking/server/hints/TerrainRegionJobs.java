package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/** Server-thread ownership. Only the cancellation flag and immutable geometry escape to workers. */
final class TerrainRegionJobs {
    record Key(Object world, int x, int z, int step, int axis) {
        boolean valid() {
            int span = step * axis;
            return (axis == 8 || axis == 16) && step >= 4 && step <= (axis == 8 ? 128 : 64) && Integer.bitCount(step) == 1
                    && span >= 64 && x % span == 0 && z % span == 0
                    && Math.abs((long)x) + span < 30_000_000 && Math.abs((long)z) + span < 30_000_000;
        }
    }
    record Handle(UUID player, long id) {}
    static final class Job {
        final Key key;
        volatile boolean cancelled;
        CompletableFuture<TerrainRegionS2CPayload> future;
        TerrainRegionS2CPayload result;
        int subscribers;
        UUID owner;
        boolean admitted;
        Job(Key key) { this.key = key; }
    }
    static final class Subscription {
        final Handle handle;
        final PlayerRequestState state;
        Job job;
        final long created, deadline;
        boolean acknowledged;
        Subscription(Handle handle, PlayerRequestState state, Job job, long now) {
            this.handle = handle; this.state = state; this.job = job;
            created = now; deadline = now + 1_000_000_000L;
        }
        TerrainRegionS2CPayload reply() {
            if (job == null || job.cancelled) return TerrainRegionS2CPayload.ack(handle.id, false);
            if (job.result != null) return job.result.withId(handle.id);
            return acknowledged || !job.admitted ? null : TerrainRegionS2CPayload.ack(handle.id, true);
        }
    }
    private final Map<Key, Job> jobs = new LinkedHashMap<>();
    private final Map<Key, TerrainRegionS2CPayload> cache = new LinkedHashMap<>(128, .75f, true);
    private final Map<Handle, Subscription> subscriptions = new LinkedHashMap<>();
    private final List<Job> running = new ArrayList<>();
    private final Map<UUID, Integer> arrivals = new HashMap<>();
    private int tick;
    private volatile TerrainRegionNoise noise;
    private UUID lastOwner;
    long skipped, rejected, started;

    // Only overworld regions are supported. Rotate both packet and point caches together.
    void bind(Object world, long seed, Object random, Object generator) {
        if (matches(world, seed, random, generator)) return;
        if (noise != null) reset();
        noise = new TerrainRegionNoise(world, seed, random, generator);
    }
    boolean matches(Object world, long seed, Object random, Object generator) {
        return noise != null && noise.matches(world, seed, random, generator);
    }
    // Older clients can request batches without ever submitting a region.
    // Capture the epoch on the server thread before dispatching the worker.
    TerrainRegionNoise batchNoise(Object world, long seed, Object random, Object generator) {
        if (generator == null) return null;
        bind(world, seed, random, generator);
        return noise;
    }
    TerrainRegionNoise noise() { return noise; }

    long joins, hits, cancelled, completed, delivered, failed;
    private int noRealSlotTicks;
    long deniedAfterAck, deniedGeometry, deniedOverload, deniedTimeout;
    long deniedBudget, deniedBacklog, deniedConnection;
    long accepted, blockedBudget, blockedWindow, blockedChannel, blockedSlots, blockedRealTicks;
    long cancelWaiting, cancelAdmitted, cancelAcked, cancelRunning, cancelReady, cancelRejected;

    String diagnostics() {
        return " regionControl=S23 regionAccepted=" + accepted + " regionControlBudgetBlocked=" + blockedBudget
                + " regionControlWindowBlocked=" + blockedWindow + " regionControlChannelBlocked=" + blockedChannel
                + " regionControlSlotBlocked=" + blockedSlots + " regionResultRealBlockedTicks=" + blockedRealTicks
                + " regionDeniedBudget=" + deniedBudget + " regionDeniedBacklog=" + deniedBacklog
                + " regionDeniedAfterAck=" + deniedAfterAck + " regionDeniedGeometry=" + deniedGeometry
                + " regionDeniedOverload=" + deniedOverload + " regionDeniedTimeout=" + deniedTimeout
                + " regionDeniedConnection=" + deniedConnection
                + " regionCancelWaiting=" + cancelWaiting + " regionCancelAdmitted=" + cancelAdmitted
                + " regionCancelAcked=" + cancelAcked + " regionCancelRunning=" + cancelRunning
                + " regionCancelReady=" + cancelReady + " regionCancelRejected=" + cancelRejected;
    }
    // A transient burst can drain. Do not launch on the strength of an ACK alone, though:
    // wait for a pass with real headroom and withdraw after two consecutive misses.
    void afterReal(boolean opportunity, Predicate<Subscription> fits) {
        noRealSlotTicks = opportunity ? 0 : Math.min(2, noRealSlotTicks + 1);
        if (subscriptions.isEmpty()) return;
        if (!opportunity) realBacklog();
        for (var sub : subscriptions.values()) {
            if (sub.job == null || sub.job.cancelled) continue;
            if (noRealSlotTicks >= 2) {
                deniedBacklog++;
                reject(sub);
            } else if (sub.acknowledged && sub.job.future == null && !fits.test(sub)) {
                deniedBudget++;
                reject(sub);
            }
        }
    }

    void checkDelivery(Predicate<Subscription> funded, Predicate<Subscription> connected) {
        for (var sub : subscriptions.values()) {
            if (sub.job == null || sub.job.cancelled) continue;
            if (noRealSlotTicks >= 2) deniedBacklog++;
            else if (!funded.test(sub)) deniedBudget++;
            else if (!connected.test(sub)) deniedConnection++;
            else continue;
            reject(sub);
        }
    }

    void realBacklog() {
        for (var sub : subscriptions.values()) {
            if (sub.job != null && sub.job.result != null) { blockedRealTicks++; return; }
        }
    }
    boolean empty() { return subscriptions.isEmpty(); }
    int active() { return running.size(); }
    void offer(Handle handle, PlayerRequestState state, Key key, int nowTick, long now) {
        if (tick != nowTick) { arrivals.clear(); tick = nowTick; }
        if (subscriptions.size() >= 144 || subscriptions.containsKey(handle)) return;
        int arrivalsThisTick = arrivals.merge(handle.player, 1, Integer::sum);
        if (arrivalsThisTick > 4) return;
        int count = 0;
        for (Handle h : subscriptions.keySet()) if (h.player.equals(handle.player) && ++count >= 6) return;
        // Keep a small bounded rejection margin, never turn excess arrivals into worker jobs.
        if (arrivalsThisTick > 2 || count >= 4 || subscriptions.size() >= 128) key = null;
        Job job = null;
        if (key != null && key.valid()) {
            job = jobs.get(key);
            if (job == null) {
                job = new Job(key);
                job.result = cache.get(key);
                if (job.result != null) hits++;
                jobs.put(key, job);
            } else joins++;
            job.subscribers++;
        }
        subscriptions.put(handle, new Subscription(handle, state, job, now));
    }
    private void release(Subscription sub) {
        Job job = sub.job;
        if (job != null && --job.subscribers == 0) {
            jobs.remove(job.key, job);
            if (job.result == null && !job.cancelled) {
                if (job.future == null) skipped++;
                job.cancelled = true;
                cancelled++;
            }
        }
    }
    void reject(Subscription sub) {
        if (sub.job != null && sub.acknowledged) deniedAfterAck++;
        release(sub);
        sub.job = null;
    }
    void cancel(Handle handle, PlayerRequestState state) {
        var sub = subscriptions.get(handle);
        if (sub == null || sub.state != state) return;
        // Count explicit withdrawals per ticket, independently of shared worker cancellation.
        var job = sub.job;
        if (job == null || job.cancelled) cancelRejected++;
        else if (job.result != null) cancelReady++;
        else if (!sub.acknowledged) {
            if (job.admitted) cancelAdmitted++;
            else cancelWaiting++;
        } else if (job.future == null) cancelAcked++;
        else cancelRunning++;
        release(subscriptions.remove(handle));
    }
    void removeIf(Predicate<Subscription> remove) {
        subscriptions.values().removeIf(sub -> {
            if (!remove.test(sub)) return false;
            release(sub);
            return true;
        });
    }
    void reset() {
        removeIf(s -> true);
        noRealSlotTicks = 0;
        arrivals.clear(); cache.clear(); noise = null; lastOwner = null;
    }
    void harvest() {
        running.removeIf(job -> {
            if (!job.future.isDone()) return false;
            if (!job.cancelled) {
                if (!job.future.isCompletedExceptionally()) job.result = job.future.getNow(null);
                if (job.result == null) { job.cancelled = true; jobs.remove(job.key, job); failed++; }
                else {
                    completed++;
                    cache.put(job.key, job.result);
                    if (cache.size() > 256) cache.remove(cache.keySet().iterator().next());
                }
            }
            return true;
        });
    }
    // A ticket has only 350 ms before the client sees ACCEPTED. Leave room for both network legs.
    void expireWaiting(long now, boolean overloaded) {
        for (var sub : subscriptions.values()) {
            var job = sub.job;
            if (job == null || job.result != null || job.future != null) continue;
            if (overloaded || now - sub.created >= (sub.acknowledged ? 300_000_000L : 150_000_000L)) {
                if (overloaded) deniedOverload++; else deniedTimeout++;
                reject(sub);
            }
        }
    }

    // First send an ACK through the bounded control window. Only a surviving subscriber whose
    // ACK actually went out may start work on a subsequent scheduling pass.
    void start(int capacity, java.util.function.Function<Subscription, CompletableFuture<TerrainRegionS2CPayload>> submit) {
        if (capacity <= running.size() || subscriptions.isEmpty()) return;
        var owners = new HashMap<UUID, Integer>();
        for (Job job : running) owners.merge(job.owner, 1, Integer::sum);
        int free = capacity - running.size();
        // With one slot, prefer a different player even if the last owner has older queued work.
        UUID defer = capacity == 1 ? lastOwner : null;
        for (int round = 0; round < 2; round++) {
            for (var sub : subscriptions.values()) {
                var job = sub.job;
                if (noRealSlotTicks != 0 || !sub.acknowledged || job == null || job.cancelled || job.result != null || job.future != null) continue;
                UUID owner = sub.handle.player;
                if (priority(owners, owner, defer) != round) continue;
                try {
                    job.future = submit.apply(sub);
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    job.cancelled = true;
                    jobs.remove(job.key, job);
                    failed++;
                    continue;
                }
                lastOwner = job.owner = owner;
                running.add(job);
                started++;
                owners.merge(owner, 1, Integer::sum);
                if (--free == 0) return;
            }
        }
        // Admit one per player before granting a second. Unsent ACKs never pin a worker.
        for (int round = 0; round < 2; round++) {
            for (var sub : subscriptions.values()) {
                var job = sub.job;
                if (job == null || job.cancelled || job.future != null || job.result != null || job.admitted) continue;
                UUID owner = sub.handle.player;
                if (priority(owners, owner, defer) != round) continue;
                job.admitted = true;
                owners.merge(owner, 1, Integer::sum);
                if (--free == 0) return;
            }
        }
    }
    private static int priority(Map<UUID, Integer> owners, UUID owner, UUID defer) {
        return owner.equals(defer) ? 1 : owners.getOrDefault(owner, 0);
    }

    // One scan per tick: a blocked player must not consume a slot or stall other players.
    void flushControls(int slots, java.util.function.BiPredicate<Subscription, TerrainRegionS2CPayload> send) {
        for (var it = subscriptions.values().iterator(); it.hasNext();) {
            var sub = it.next();
            if (sub.job != null && sub.job.result != null) continue;
            var reply = sub.reply();
            if (reply == null) continue;
            if (slots <= 0) { blockedSlots++; continue; }
            if (!send.test(sub, reply)) continue;
            slots--;
            if (reply.status() == TerrainRegionS2CPayload.ACCEPTED) {
                sub.acknowledged = true;
                accepted++;
            } else {
                rejected++;
                it.remove(); release(sub);
            }
        }
    }

    boolean flushResult(java.util.function.BiPredicate<Subscription, TerrainRegionS2CPayload> send) {
        for (var it = subscriptions.values().iterator(); it.hasNext();) {
            var sub = it.next();
            if (sub.job == null || sub.job.result == null || !send.test(sub, sub.reply())) continue;
            delivered++;
            it.remove(); release(sub);
            return true;
        }
        return false;
    }

    boolean flush(java.util.function.BiPredicate<Subscription, TerrainRegionS2CPayload> send) {
        return flush(false, send);
    }
    boolean flush(boolean rejectOnly, java.util.function.BiPredicate<Subscription, TerrainRegionS2CPayload> send) {
        long before = accepted + rejected;
        flushControls(1, (sub, packet) -> (!rejectOnly || packet.status() == TerrainRegionS2CPayload.REJECTED)
                && send.test(sub, packet));
        return accepted + rejected != before || (!rejectOnly && flushResult(send));
    }
}
