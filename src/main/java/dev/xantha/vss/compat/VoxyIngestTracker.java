package dev.xantha.vss.compat;

import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.ArrayList;
import java.util.Objects;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** Once-only completion of VSS submissions, keyed by the actual native task. */
public final class VoxyIngestTracker {
    private static final Object LOCK = new Object();
    private static final IdentityHashMap<Object, Ticket> TASKS = new IdentityHashMap<>();
    /** A job that slips into a closing queue is never done or reported. One older than this no longer counts as waiting. */
    private static final long DROPPED_JOB_AGE_NANOS = 30_000_000_000L;
    private static final IdentityHashMap<Object, Publication> PUBLICATIONS = new IdentityHashMap<>();
    private static final IdentityHashMap<Ticket, Boolean> ACTIVE_TICKETS = new IdentityHashMap<>();
    private static final IdentityHashMap<Object, Integer> SECTIONS = new IdentityHashMap<>();
    private static final ConcurrentHashMap<Long, Integer> COLUMNS = new ConcurrentHashMap<>();
    private static final IdentityHashMap<Object, Map<Long, Integer>> ENGINE_COLUMNS = new IdentityHashMap<>();
    private static final Map<Long, Integer> UNSCOPED_COLUMNS = new HashMap<>();
    private static final ThreadLocal<RawScope> RAW = new ThreadLocal<>();
    private static final ThreadLocal<WorkerScope> WORKER = new ThreadLocal<>();
    /** Columns that lost an accepted section in Voxy's full or closed queue and have not been delivered again, with the number of the last loss. */
    private static final ConcurrentHashMap<Long, Long> EVICTED = new ConcurrentHashMap<>();
    /** The same for dimensions the client is not in, until {@link #takeColumnsLostElsewhere}. */
    private static final Set<LostColumn> LOST_ELSEWHERE = ConcurrentHashMap.newKeySet();
    static volatile LongSupplier nanoClock = System::nanoTime;
    private static volatile long generation;
    private static long authorityGeneration, evictions;
    private static Scope scope = new Scope();

    private VoxyIngestTracker() { }

    public static final class Ticket {
        private final Object section;
        private final Object engine;
        private final Consumer<Boolean> completion;
        private final long column, generation;
        private final Scope scope;
        private Object task;
        private boolean bound, done;

        private Ticket(Object engine, Object section, long column, Consumer<Boolean> completion) {
            this.engine = engine;
            this.section = section;
            this.column = column;
            this.completion = completion;
            this.generation = VoxyIngestTracker.generation;
            this.scope = VoxyIngestTracker.scope;
        }
    }

    /** One stay in a dimension, which is null until the first {@link #enterDimension} of a world. Guarded by LOCK. */
    private static final class Scope { ResourceKey<Level> dimension; }
    private record LostColumn(ResourceKey<Level> dimension, long column) { }

    private static final class RawScope {
        final Ticket ticket;
        /** The section reached the queue, which has not published a job for it. */
        boolean offered;
        RawScope(Ticket ticket) { this.ticket = ticket; }
    }
    private record Publication(long generation, long nanos) { }

    private static final class WorkerScope {
        final WorkerScope previous;
        Object task;
        long generation = -1;
        boolean committed;
        boolean done;
        WorkerScope(WorkerScope previous) { this.previous = previous; }
    }

    public static Ticket begin(Object section, int x, int z) {
        return begin(null, section, x, z, null);
    }

    static Ticket begin(Object engine, Object section, int x, int z, Consumer<Boolean> completion) {
        Ticket ticket;
        synchronized (LOCK) {
            ticket = new Ticket(engine, section, column(x, z), completion);
            ACTIVE_TICKETS.put(ticket, Boolean.TRUE);
            SECTIONS.merge(section, 1, Integer::sum);
            COLUMNS.merge(ticket.column, 1, Integer::sum);
            if (engine != null) ENGINE_COLUMNS.computeIfAbsent(engine, ignored -> new HashMap<>())
                    .merge(ticket.column, 1, Integer::sum);
            else UNSCOPED_COLUMNS.merge(ticket.column, 1, Integer::sum);
        }
        StrictLodVisibility.workChanged();
        return ticket;
    }

    public static void complete(Ticket ticket) {
        complete(ticket, true);
    }

    private static void complete(Ticket ticket, boolean successful) {
        if (ticket == null) return;
        boolean settled;
        synchronized (LOCK) {
            if (ticket.done) return;
            ticket.done = true;
            ACTIVE_TICKETS.remove(ticket);
            if (ticket.task != null && TASKS.get(ticket.task) == ticket) TASKS.remove(ticket.task);
            ticket.task = null;
            // A late old-world callback cannot consume a new-world registration.
            if (ticket.generation != generation) return;
            SECTIONS.computeIfPresent(ticket.section, (key, n) -> n == 1 ? null : n - 1);
            settled = COLUMNS.computeIfPresent(ticket.column, (key, n) -> n == 1 ? null : n - 1) == null;
            if (ticket.engine != null) {
                Map<Long, Integer> columns = ENGINE_COLUMNS.get(ticket.engine);
                settled = columns != null
                        && columns.computeIfPresent(ticket.column, (key, n) -> n == 1 ? null : n - 1) == null;
                if (columns != null && columns.isEmpty()) ENGINE_COLUMNS.remove(ticket.engine);
            } else settled = UNSCOPED_COLUMNS.computeIfPresent(ticket.column,
                    (key, n) -> n == 1 ? null : n - 1) == null;
        }
        StrictLodVisibility.workChanged();
        try {
            if (ticket.completion != null) ticket.completion.accept(successful);
        } finally {
            if (settled) {
                int x = dev.xantha.vss.common.PositionUtil.unpackX(ticket.column);
                int z = dev.xantha.vss.common.PositionUtil.unpackZ(ticket.column);
                if (ticket.engine == null) VoxyPredictionBridge.realColumnSettled(x, z);
                else VoxyPredictionBridge.realColumnSettled(ticket.engine, x, z);
            }
        }
    }

    static boolean runRawIngest(Object section, int x, int z,
                                VoxyIngestControl.ThrowingBooleanSupplier action) throws Throwable {
        return runRawIngest(null, section, x, z, null, action);
    }

    static boolean runRawIngest(Object engine, Object section, int x, int z, Consumer<Boolean> completion,
                                VoxyIngestControl.ThrowingBooleanSupplier action) throws Throwable {
        RawScope previous = RAW.get();
        Ticket ticket = begin(engine, section, x, z, completion);
        RawScope current = new RawScope(ticket);
        RAW.set(current);
        boolean accepted = false;
        try {
            accepted = action.getAsBoolean();
            return accepted;
        } finally {
            if (previous == null) RAW.remove(); else RAW.set(previous);
            // Includes TRUE-without-job cap drops and all pre-publication exits.
            if (!accepted || !ticket.bound) {
                // A refusal reaches the caller; a section dropped by a queue that reports it as accepted does not.
                if (accepted && current.offered) synchronized (LOCK) { lost(ticket); }
                complete(ticket, false);
            }
        }
    }

    /** Injected at the start of a verified queue method that returns TRUE for the sections it has no room for. */
    public static void offered() {
        RawScope scope = RAW.get();
        if (scope != null) scope.offered = true;
    }

    /** Injected before publication, so even an immediately running worker finds its ticket. */
    public static void submitted(Object task, Object section) {
        published(task);
        RawScope scope = RAW.get();
        if (scope != null) scope.offered = false;
        if (scope == null || scope.ticket.section != section) return;
        Ticket ticket = scope.ticket;
        synchronized (LOCK) {
            if (ticket.done || ticket.bound || ticket.generation != generation) return;
            ticket.task = task;
            ticket.bound = true;
            TASKS.put(task, ticket);
        }
    }

    /** Only injected at a verified rawIngest0 publication; the native task may contain a copy. */
    public static void submittedSnapshot(Object task) {
        RawScope scope = RAW.get();
        if (scope == null) published(task);
        else submitted(task, scope.ticket.section);
    }

    /** Ordered queues call replace before put. A miss must not consume the raw scope. */
    public static void replacedSnapshot(Object previous, Object next) {
        if (previous == null) return;
        submittedSnapshot(next);
        replaced(previous);
    }

    /** Settle only the native task actually superseded by a later snapshot. */
    public static void replaced(Object task) { settleRemoved(task, true); }

    /** A queue eviction or shutdown dropped an accepted section without a replacement. */
    public static void discarded(Object task) { settleRemoved(task, false); }

    private static void settleRemoved(Object task, boolean replaced) {
        Ticket ticket;
        synchronized (LOCK) {
            ticket = TASKS.get(task);
            PUBLICATIONS.remove(task);
            if (!replaced && ticket != null) lost(ticket);
        }
        complete(ticket, false);
    }

    /** Notes the column of a section that was accepted and will not be stored. Guarded by LOCK. */
    private static void lost(Ticket ticket) {
        if (ticket.done) return;
        if (Objects.equals(ticket.scope.dimension, scope.dimension)) EVICTED.put(ticket.column, ++evictions);
        else LOST_ELSEWHERE.add(new LostColumn(ticket.scope.dimension, ticket.column));
    }

    /** Whether any column still lacks evicted sections. Takes no lock, so a client tick may ask every time. */
    public static boolean hasEvictedColumns() { return !EVICTED.isEmpty(); }

    /** Called under Voxy's world lock. Read in transfer order, without taking LOCK. */
    static boolean hasUnstoredColumns() {
        return !COLUMNS.isEmpty() || !EVICTED.isEmpty() || !LOST_ELSEWHERE.isEmpty();
    }

    /**
     * The packed positions of the evicted columns, or none while Voxy still has ingest jobs, its own included: a column
     * sent into a full queue would only be evicted again. Client side, any thread.
     */
    public static long[] evictedColumnsOnceIdle() {
        synchronized (LOCK) {
            long now = nanoClock.getAsLong();
            for (Publication job : PUBLICATIONS.values()) if (now - job.nanos < DROPPED_JOB_AGE_NANOS) return new long[0];
            return EVICTED.keySet().stream().mapToLong(Long::longValue).toArray();
        }
    }

    /**
     * Names the last eviction of this column for {@link #forgetEvictedColumn(long, long)}, or zero if it lacks nothing. Any
     * thread, no lock.
     */
    public static long lastEviction(long packed) { return EVICTED.getOrDefault(packed, 0L); }

    /**
     * The column has been delivered again.
     *
     * @param before {@link #lastEviction} from before that delivery reached Voxy. A later eviction took sections of the
     *               delivery itself and stays noted.
     */
    public static void forgetEvictedColumn(long packed, long before) { EVICTED.remove(packed, before); }

    /** Nobody wants the column any more, or it is asked for as a missing one. An unknown column does nothing. */
    public static void forgetEvictedColumn(long packed) { EVICTED.remove(packed); }

    /**
     * Tells which dimension the client is in. The columns that lost sections in another one leave the methods above for
     * {@link #takeColumnsLostElsewhere}, also when an eviction there happens later. The same dimension again does nothing.
     * Client side, never null.
     */
    public static void enterDimension(ResourceKey<Level> dimension) {
        synchronized (LOCK) {
            if (scope.dimension == null) scope.dimension = dimension;
            if (scope.dimension.equals(dimension)) return;
            for (long column : EVICTED.keySet()) LOST_ELSEWHERE.add(new LostColumn(scope.dimension, column));
            EVICTED.clear();
            scope = new Scope();
            scope.dimension = dimension;
        }
    }

    /** Before disconnect, forget any receipt that still lacks a confirmed write. Do not call the cache under LOCK. */
    public static void visitUnstoredColumns(ResourceKey<Level> fallback, BiConsumer<ResourceKey<Level>, Long> visitor) {
        Set<LostColumn> missing;
        synchronized (LOCK) {
            missing = new java.util.HashSet<>(LOST_ELSEWHERE);
            for (long column : EVICTED.keySet()) missing.add(new LostColumn(scope.dimension, column));
            for (Ticket ticket : ACTIVE_TICKETS.keySet())
                missing.add(new LostColumn(ticket.scope.dimension, ticket.column));
        }
        for (LostColumn column : missing) {
            var dimension = column.dimension != null ? column.dimension : fallback;
            if (dimension != null) visitor.accept(dimension, column.column);
        }
    }

    /**
     * Hands over, once each, the packed positions of columns that lost sections in a dimension the client is not in. Client
     * side, any thread; the taker is called without a lock.
     */
    public static void takeColumnsLostElsewhere(BiConsumer<ResourceKey<Level>, Long> taker) {
        // Keep the loss visible to a concurrent storage close until the receipt has been removed.
        for (LostColumn lost : LOST_ELSEWHERE) {
            taker.accept(lost.dimension, lost.column);
            LOST_ELSEWHERE.remove(lost);
        }
    }

    /** Native local and VSS submissions share the same world-session lifetime. */
    public static void published(Object task) {
        if (task != null) synchronized (LOCK) {
            PUBLICATIONS.put(task, new Publication(authorityGeneration, nanoClock.getAsLong()));
        }
    }

    public static Object enterWorker() {
        WorkerScope scope = new WorkerScope(WORKER.get());
        WORKER.set(scope);
        return scope;
    }

    public static void workerTask(Object task) {
        WorkerScope scope = WORKER.get();
        if (scope != null) {
            scope.task = task;
            Publication job;
            synchronized (LOCK) { job = PUBLICATIONS.get(task); }
            scope.generation = job == null ? -1L : job.generation;
        }
    }

    private record Position(java.lang.reflect.Field x, java.lang.reflect.Field y, java.lang.reflect.Field z) { }
    private static final ClassValue<Position> POSITIONS = new ClassValue<>() {
        @Override protected Position computeValue(Class<?> type) {
            try { return new Position(type.getField("x"),type.getField("y"),type.getField("z")); }
            catch (ReflectiveOperationException failure) { throw new IllegalStateException("Unsupported Voxy voxel position",failure); }
        }
    };

    /** Injected only after WorldUpdater.insertUpdate returns successfully. */
    public static void committed(Object engine,Object voxels) {
        WorkerScope scope=WORKER.get();
        if(scope==null)return;
        int x,y,z,saves;
        boolean changed;
        synchronized(LOCK) {
            if(scope.generation!=authorityGeneration)return;
            scope.committed=true;
            try {
                Position position=POSITIONS.get(voxels.getClass());
                x=position.x.getInt(voxels);y=position.y.getInt(voxels);z=position.z.getInt(voxels);
            } catch(IllegalAccessException failure) { throw new IllegalStateException("Cannot read committed Voxy position",failure); }
            changed=VoxyRealCoverage.of(engine).mark(x,y,z);
            saves=VoxyRealIngestAccess.committed(engine,x,y,z);
        }
        // Coverage changes only on the first write. A later edit can still change the range hit.
        VoxyPredictionBridge.rangeSectionWritten(engine, x, y, z);
        if(changed)VoxyPredictionBridge.realSectionCommitted(engine,x,y,z);
        VoxyRealIngestAccess.save(engine,x,y,z,saves);
    }

    public static void workerDone() { finishWorker(WORKER.get()); }

    public static void finishWorker(Object token) {
        finishWorker(token, true);
    }

    private static void finishWorker(Object token, boolean successful) {
        if (!(token instanceof WorkerScope scope) || scope.done) return;
        scope.done = true;
        try {
            Ticket ticket;
            synchronized (LOCK) { ticket = TASKS.get(scope.task); }
            complete(ticket, successful && scope.committed);
            synchronized (LOCK) { PUBLICATIONS.remove(scope.task); }
        } finally {
            scope.task = null;
            if (WORKER.get() == scope) {
                if (scope.previous == null) WORKER.remove(); else WORKER.set(scope.previous);
            }
        }
    }

    /** Called outside the native body's handlers/finally; always rethrow the original failure. */
    public static void workerFailed(Object token, Throwable failure) {
        try {
            finishWorker(token, false);
        } catch (Throwable cleanup) {
            if (cleanup != failure) failure.addSuppressed(cleanup);
        }
    }

    public static int pendingTasks() { synchronized (LOCK) { return ACTIVE_TICKETS.size(); } }

    public static boolean pendingColumn(int x, int z) { return COLUMNS.containsKey(column(x, z)); }

    static boolean pendingColumn(Object engine, int x, int z) {
        synchronized (LOCK) {
            Map<Long, Integer> columns = ENGINE_COLUMNS.get(engine);
            long column = column(x, z);
            return UNSCOPED_COLUMNS.containsKey(column) || columns != null && columns.containsKey(column);
        }
    }

    static int pendingSection(Object section) {
        synchronized (LOCK) { return SECTIONS.getOrDefault(section, 0); }
    }

    static int taskCount() { synchronized (LOCK) { return TASKS.size(); } }
    static boolean rawScopeActive() { return RAW.get() != null; }
    static boolean workerScopeActive() { return WORKER.get() != null; }
    static long generation() { synchronized (LOCK) { return generation; } }

    public static void reset() {
        ArrayList<Ticket> retired;
        synchronized (LOCK) {
            generation++;
            retired = new ArrayList<>(ACTIVE_TICKETS.keySet());
            for (Ticket ticket : retired) {
                lost(ticket);
                ticket.done = true;
                ticket.task = null;
            }
            ACTIVE_TICKETS.clear();
            TASKS.clear(); SECTIONS.clear(); COLUMNS.clear(); ENGINE_COLUMNS.clear(); UNSCOPED_COLUMNS.clear();
        }
        StrictLodVisibility.workChanged();
        // A same-world renderer reset must not strand native timestamp entries as completed.
        for (Ticket ticket : retired) if (ticket.completion != null) ticket.completion.accept(false);
    }

    /** Renderer resets retire queue readiness only; a world disconnect retires real ownership too. */
    static void resetWorld() {
        synchronized (LOCK) {
            authorityGeneration++;
            PUBLICATIONS.clear();
            VoxyRealCoverage.reset();
            VoxyRealCoveragePersistence.reset();
        }
        reset();
        synchronized (LOCK) { scope = new Scope(); EVICTED.clear(); LOST_ELSEWHERE.clear(); }
        // disconnect has removed the missing receipts and flushed the rest, even if Voxy closed first.
        VoxyStorageRun.endIfSettled();
    }

    private static long column(int x, int z) {
        return dev.xantha.vss.common.PositionUtil.packPosition(x, z);
    }
}
