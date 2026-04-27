package com.autosync;

import java.io.File;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ThreadPoolManager.java — Worker thread pool with bounded backpressure,
 * three-tier I/O priority scheduling, per-file mutual exclusion, and
 * large-file I/O throttling.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Thread Pool (Resource Limit / ulimit analogue):</b>
 *       A fixed {@link ThreadPoolExecutor} caps active OS threads, preventing
 *       resource exhaustion identical to {@code ulimit -u}.</li>
 *
 *   <li><b>Multi-Level I/O Priority Queue (SJF + Nice Values):</b>
 *       Work queue is a {@link PriorityBlockingQueue} ordered by the
 *       {@link Priority} enum.  Three tiers are defined by file size, mirroring
 *       Linux SCHED_FIFO / SCHED_OTHER / SCHED_BATCH classes.</li>
 *
 *   <li><b>Bounded Backpressure — CallerRunsPolicy:</b>
 *       When the work queue reaches {@code task.queue.max.size} (default 1 000),
 *       {@link #submitTask} executes the task in the calling thread (the
 *       DirectoryWatcher event loop) instead of enqueuing it.  This naturally
 *       slows event ingestion under load — identical to TCP's receive-window
 *       zero-window probe preventing sender overrun.
 *
 *       <p><b>BUG FIX (unbounded queue OOM):</b> the previous implementation
 *       used an unbounded {@link PriorityBlockingQueue} with no admission
 *       control.  Under an event burst (e.g. millions of files on startup)
 *       the queue could grow without bound and exhaust heap.  The CallerRuns
 *       policy caps queue depth at {@code maxQueueSize} by blocking new
 *       submissions in the producer thread, creating natural back-pressure.</p>
 *   </li>
 *
 *   <li><b>Semaphore (I/O Concurrency Throttle — P/V operations):</b>
 *       A counting {@link Semaphore} limits simultaneous large-file buffered
 *       I/O, preventing disk-bus saturation analogous to an OS DMA limit.</li>
 *
 *   <li><b>Mutual Exclusion (Per-File Critical Section):</b>
 *       {@link ConcurrentHashMap#computeIfAbsent} delivers one
 *       {@link ReentrantLock} per filename — fine-grained locking with no
 *       global mutex.</li>
 *
 *   <li><b>Config Validation (Admission Control / Fail-Fast):</b>
 *       Thread pool size and queue depth are validated at construction; an
 *       out-of-range value throws {@link IllegalArgumentException} immediately
 *       rather than manifesting as a subtle runtime failure hours later.</li>
 * </ol>
 */
public class ThreadPoolManager {

    // ─────────────────────────────────────────────────────────────────────────
    // OS Concept: Multi-Level Priority Queue — Priority Enum
    //
    // Tier     | Linux analogue  | File-size heuristic
    // ---------+-----------------+------------------------------
    // CRITICAL | SCHED_FIFO      | < 1 MB   (or critical dir)
    // HIGH     | SCHED_RR        | DELETE events (always fast)
    // NORMAL   | SCHED_OTHER     | 1 MB – 100 MB
    // BULK     | SCHED_BATCH/+19 | > 100 MB (long I/O burst)
    // ─────────────────────────────────────────────────────────────────────────
    public enum Priority {
        CRITICAL,
        HIGH,
        NORMAL,
        BULK;

        static final long CRITICAL_THRESHOLD_BYTES = 1L   * 1024 * 1024;  //   1 MB
        static final long BULK_THRESHOLD_BYTES     = 100L * 1024 * 1024;  // 100 MB
    }

    // ── Config bounds ─────────────────────────────────────────────────────────

    private static final int MIN_POOL_SIZE  = 1;
    private static final int MAX_POOL_SIZE  = 64;
    private static final int MIN_QUEUE_SIZE = 10;
    private static final int MAX_QUEUE_SIZE = 100_000;
    private static final int DEF_QUEUE_SIZE = 1_000;

    // ── Core fields ───────────────────────────────────────────────────────────

    private final ThreadPoolExecutor executor;
    private final int                threadCount;
    private final int                maxQueueSize;

    /**
     * OS Concept: Admission-Control Metric — counts tasks run in the calling
     * thread due to queue saturation.  Non-zero values indicate sustained
     * back-pressure and may prompt an operator to increase pool size.
     */
    private final AtomicLong callerRunsCount = new AtomicLong(0);

    // OS Concept: Semaphore — fair=true → FIFO ordering (elevator algorithm)
    private final Semaphore largeFileIoSemaphore;

    // OS Concept: Per-File Mutex Registry
    private final ConcurrentHashMap<String, ReentrantLock> fileLocks =
            new ConcurrentHashMap<>();

    private final Set<String> criticalDirs;
    private final SyncStats   stats;
    private final SyncLogger  logger;

    // ── Constructor ───────────────────────────────────────────────────────────

    public ThreadPoolManager(ConfigLoader config, SyncStats stats, SyncLogger logger) {
        this.stats  = stats;
        this.logger = logger;

        // ── Config validation (Fail-Fast) ─────────────────────────────────────
        int rawPool  = config.getInt("thread.pool.size",    4);
        int rawQueue = config.getInt("task.queue.max.size", DEF_QUEUE_SIZE);

        if (rawPool  < MIN_POOL_SIZE  || rawPool  > MAX_POOL_SIZE)
            throw new IllegalArgumentException(
                "thread.pool.size must be " + MIN_POOL_SIZE
                + "–" + MAX_POOL_SIZE + ", got: " + rawPool);
        if (rawQueue < MIN_QUEUE_SIZE || rawQueue > MAX_QUEUE_SIZE)
            throw new IllegalArgumentException(
                "task.queue.max.size must be " + MIN_QUEUE_SIZE
                + "–" + MAX_QUEUE_SIZE + ", got: " + rawQueue);

        this.threadCount  = rawPool;
        this.maxQueueSize = rawQueue;
        this.criticalDirs = config.getCriticalDirectories();

        // PriorityBlockingQueue — initial capacity is a hint, NOT a hard cap.
        // The hard cap (maxQueueSize) is enforced by CallerRunsPolicy in submitTask().
        BlockingQueue<Runnable> workQueue = new PriorityBlockingQueue<>(
                Math.min(maxQueueSize, 256), priorityComparator());

        executor = new ThreadPoolExecutor(
                threadCount, threadCount,
                0L, TimeUnit.MILLISECONDS,
                workQueue,
                new NamedThreadFactory("sync-worker"),
                // Safety-net handler: tasks arriving after shutdown() are discarded.
                (r, ex) -> logger.log("POOL",
                    "Task rejected — executor already shut down."));

        int ioPermits = Math.max(1, threadCount / 2);
        largeFileIoSemaphore = new Semaphore(ioPermits, /* fair= */ true);

        logger.log("POOL",
            String.format(
                "Thread pool started: %d workers | queue cap: %d"
                + " | I/O semaphore: %d permits | Critical dirs: %s",
                threadCount, maxQueueSize, ioPermits,
                criticalDirs.isEmpty() ? "none" : criticalDirs));

        stats.setPoolManager(this);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Submits {@code task} for execution.
     *
     * <h4>OS Concept: Bounded Queue + CallerRunsPolicy Backpressure</h4>
     * <p>When {@code queue.size() ≥ maxQueueSize}, the task is run immediately
     * in the calling thread (DirectoryWatcher event loop).  This:
     * <ul>
     *   <li>Prevents unbounded heap growth under event bursts.</li>
     *   <li>Naturally throttles the watcher — it cannot deliver the next event
     *       until the current task completes.</li>
     *   <li>Preserves all events — nothing is dropped.</li>
     * </ul>
     * </p>
     */
    public void submitTask(SyncTask task) {
        if (executor.isShutdown()) {
            logger.log("POOL",
                "Executor shut down — ignoring task for: " + task.getFilename());
            return;
        }

        Priority priority   = computePriority(task);
        int      queueDepth = executor.getQueue().size();

        // Backpressure: queue at capacity — run in calling thread
        if (queueDepth >= maxQueueSize) {
            long total = callerRunsCount.incrementAndGet();
            logger.log("POOL",
                String.format(
                    "Backpressure [queue=%d/%d, callerRuns=%d]: %s",
                    queueDepth, maxQueueSize, total, task.getFilename()));
            withCompletion(task).run();
            return;
        }

        stats.incrementTasksQueued();
        logger.log("POOL",
            "Submitted: " + task.getFilename()
            + "  [priority=" + priority.name()
            + ", queue=" + (queueDepth + 1) + "/" + maxQueueSize + "]");

        executor.execute(new PriorityRunnable(withCompletion(task), priority));
    }

    /**
     * Returns the per-file {@link ReentrantLock}, creating one atomically if
     * absent.
     */
    public ReentrantLock getFileLock(String filename) {
        return fileLocks.computeIfAbsent(filename, k -> new ReentrantLock());
    }

    /**
     * Evicts the per-file lock entry after a successful DELETE.
     * Call only after the lock is already released and the file is gone.
     */
    public void releaseFileLock(String filename) {
        fileLocks.remove(filename);
    }

    public Semaphore getLargeFileIoSemaphore() {
        return largeFileIoSemaphore;
    }

    // ── Metrics ───────────────────────────────────────────────────────────────

    /** Returns the number of tasks currently in the work queue. */
    public int getQueuedTaskCount()   { return executor.getQueue().size(); }

    /** Returns the number of worker threads currently executing a task. */
    public int getActiveThreadCount() { return executor.getActiveCount();  }

    /** Returns the maximum number of worker threads in this pool. */
    public int getThreadCount()       { return threadCount;                }

    /** Returns the configured work-queue capacity ceiling. */
    public int getMaxQueueSize()      { return maxQueueSize;               }

    /**
     * Returns the number of tasks that were executed in the calling thread
     * due to queue saturation (CallerRunsPolicy backpressure events).
     */
    public long getCallerRunsCount()  { return callerRunsCount.get();      }

    // ── Shutdown ──────────────────────────────────────────────────────────────

    /**
     * Orderly shutdown — SIGTERM then SIGKILL analogue.
     *
     * <p>Waits up to 30 s for in-flight tasks (cooperative stop), then
     * force-interrupts stragglers and waits a final 5 s.</p>
     */
    public void shutdown() {
        logger.log("POOL", "Shutting down thread pool…");
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.log("POOL",
                    "Shutdown timeout after 30 s — forcing termination.");
                executor.shutdownNow();
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    logger.log("POOL",
                        "Thread pool did not terminate after forced stop.");
                }
            } else {
                logger.log("POOL", "Thread pool shut down cleanly.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
            logger.log("POOL", "Shutdown interrupted — pool forcibly terminated.");
        }
    }

    // ── Priority computation ──────────────────────────────────────────────────

    private Priority computePriority(SyncTask task) {
        if ("DELETE".equals(task.getEventType())) return Priority.HIGH;

        if (!criticalDirs.isEmpty()) {
            String norm = task.getFilename().replace(File.separatorChar, '/');
            for (String dir : criticalDirs) {
                String nd = dir.replace(File.separatorChar, '/');
                if (norm.startsWith(nd + "/") || norm.equals(nd)) {
                    return Priority.CRITICAL;
                }
            }
        }

        long size = task.getFileSizeBytes();
        if (size < Priority.CRITICAL_THRESHOLD_BYTES) return Priority.CRITICAL;
        if (size > Priority.BULK_THRESHOLD_BYTES)     return Priority.BULK;
        return Priority.NORMAL;
    }

    // ── Completion wrapper ────────────────────────────────────────────────────

    private Runnable withCompletion(SyncTask task) {
        return () -> {
            try {
                task.run();
            } finally {
                stats.incrementTasksCompleted();
            }
        };
    }

    // ── PriorityBlockingQueue comparator ──────────────────────────────────────

    private static Comparator<Runnable> priorityComparator() {
        return (a, b) -> {
            Priority pa = a instanceof PriorityRunnable
                    ? ((PriorityRunnable) a).priority : Priority.NORMAL;
            Priority pb = b instanceof PriorityRunnable
                    ? ((PriorityRunnable) b).priority : Priority.NORMAL;
            return pa.compareTo(pb);
        };
    }

    // ── Inner classes ─────────────────────────────────────────────────────────

    private static final class PriorityRunnable implements Runnable {
        final Runnable delegate;
        final Priority priority;

        PriorityRunnable(Runnable delegate, Priority priority) {
            this.delegate = delegate;
            this.priority = priority;
        }

        @Override public void run() { delegate.run(); }
    }

    private static final class NamedThreadFactory
            implements java.util.concurrent.ThreadFactory {

        private final String        baseName;
        private final AtomicInteger counter = new AtomicInteger(1);

        NamedThreadFactory(String baseName) { this.baseName = baseName; }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, baseName + "-" + counter.getAndIncrement());
            t.setDaemon(false); // Non-daemon: JVM waits for workers to finish
            return t;
        }
    }
}
