package com.autosync;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RetryManager.java — Error-classifying, exponential-backoff retry scheduler.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Exponential Backoff (Congestion Control):</b>
 *       Each transient retry is delayed by {@code 1000 × 2^attempt} ms,
 *       mirroring TCP RFC 6298 and Ethernet CSMA/CD collision resolution.</li>
 *
 *   <li><b>Deferred Work / Tasklet Pattern:</b>
 *       A {@link ScheduledExecutorService} ("retry-scheduler") parks retries as
 *       lightweight futures and returns the worker thread to the pool immediately
 *       — identical to the Linux kernel bottom-half mechanism.</li>
 *
 *   <li><b>Error Classification (Admission Control):</b>
 *       {@link #classifyError(Throwable)} distinguishes:
 *       <ul>
 *         <li>{@link ErrorClass#PERMANENT} — file gone, access denied, invalid
 *             path: no retry, give up immediately.</li>
 *         <li>{@link ErrorClass#DISK_FULL} — ENOSPC: pause ALL writes and
 *             schedule retry after a cooling-off period.</li>
 *         <li>{@link ErrorClass#TRANSIENT} — everything else: standard
 *             exponential backoff up to {@code maxAttempts}.</li>
 *       </ul>
 *       This prevents infinite retry floods for unrecoverable errors — the
 *       same admission-control principle used by OS I/O schedulers.</li>
 *
 *   <li><b>Disk-Full Pause (Demand Paging / Thrashing Prevention):</b>
 *       When ENOSPC is detected, {@code diskFullUntilMs} is set to a future
 *       timestamp.  All copy tasks check {@link #isDiskFull()} before writing;
 *       tasks that find it set re-enter the scheduler for after the pause,
 *       preventing futile write attempts while the disk remains full —
 *       analogous to the Linux OOM killer's cool-down before re-attempting
 *       allocation.</li>
 *
 *   <li><b>Concurrent State — Lock-Free Map:</b>
 *       {@link ConcurrentHashMap} tracks retry attempt counts per filename.
 *       Lock-striped implementation avoids a global mutex.</li>
 * </ol>
 */
public class RetryManager {

    // ── Error classification ──────────────────────────────────────────────────

    /**
     * Classifies an exception into a retry policy category.
     *
     * <p>Called by {@link SyncTask} before invoking
     * {@link #scheduleRetry(SyncTask, int, ErrorClass)} so that permanent
     * errors are discarded immediately without re-queuing.</p>
     */
    public enum ErrorClass {
        /** Likely transient (lock conflict, network glitch) — schedule retry. */
        TRANSIENT,

        /** Permanent error — file gone, access denied, invalid path: give up. */
        PERMANENT,

        /** Disk full (ENOSPC) — pause all writes and retry after cooling off. */
        DISK_FULL
    }

    /**
     * Maps an exception to its {@link ErrorClass}.
     *
     * <p>Uses instanceof checks for specific NIO exceptions before falling back
     * to message-content scanning for ENOSPC (Java has no dedicated exception
     * for disk-full; the OS surfaces it as a plain {@link IOException} with a
     * platform-dependent message).</p>
     */
    public static ErrorClass classifyError(Throwable t) {
        // Permanent: source file gone — copying it will never succeed
        if (t instanceof NoSuchFileException)  return ErrorClass.PERMANENT;

        // Permanent: permission denied — retrying without external change is futile
        if (t instanceof AccessDeniedException) return ErrorClass.PERMANENT;

        // Permanent: caller constructed an invalid path (config / programming error)
        if (t instanceof InvalidPathException)  return ErrorClass.PERMANENT;

        // Disk full: no dedicated Java exception — detect by message content.
        // Messages from common platforms:
        //   Linux   : "No space left on device"
        //   macOS   : "No space left on device"
        //   Windows : "There is not enough space on the disk"
        //   Java NIO: sometimes includes "ENOSPC" in the message directly
        if (t instanceof IOException) {
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("no space left on device")
                        || lower.contains("not enough space")
                        || lower.contains("enospc")
                        || lower.contains("disk full")) {
                    return ErrorClass.DISK_FULL;
                }
            }
        }

        return ErrorClass.TRANSIENT;
    }

    // ── Disk-full pause state ─────────────────────────────────────────────────

    /**
     * When {@code System.currentTimeMillis() < diskFullUntilMs.get()}, the
     * disk-full pause is active and copy tasks should defer writes.
     */
    private final AtomicLong diskFullUntilMs    = new AtomicLong(0);
    private final AtomicLong diskFullPauseCount = new AtomicLong(0);

    /** Initial disk-full pause: 30 seconds. */
    private static final long DISK_FULL_BASE_PAUSE_MS = 30_000L;
    /** Maximum disk-full pause: 10 minutes (prevents indefinite escalation). */
    private static final long DISK_FULL_MAX_PAUSE_MS  = 600_000L;

    // ── Config ────────────────────────────────────────────────────────────────

    private final int maxAttempts;

    // ── Retry state ───────────────────────────────────────────────────────────

    private final ConcurrentHashMap<String, Integer> retryAttempts =
            new ConcurrentHashMap<>();

    /** Count of permanently abandoned files this session. */
    private final AtomicLong permanentFailureCount = new AtomicLong(0);

    // ── Scheduler ─────────────────────────────────────────────────────────────

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "retry-scheduler");
                t.setDaemon(true);
                return t;
            });

    // ── Dependencies ──────────────────────────────────────────────────────────

    private final ThreadPoolManager poolManager;
    private final SyncStats         stats;
    private final SyncLogger        logger;

    // ── Constructor ───────────────────────────────────────────────────────────

    public RetryManager(ConfigLoader config,
                        ThreadPoolManager poolManager,
                        SyncStats stats,
                        SyncLogger logger) {
        int raw = config.getInt("retry.max.attempts", 3);
        if (raw < 0 || raw > 20)
            throw new IllegalArgumentException(
                "retry.max.attempts must be 0–20, got: " + raw);
        this.maxAttempts = raw;
        this.poolManager = poolManager;
        this.stats       = stats;
        this.logger      = logger;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Primary retry entry point — error-class-aware.
     *
     * <h4>Decision tree</h4>
     * <pre>
     *  PERMANENT  → log, increment error counter, evict from map, return.
     *  DISK_FULL  → if pause not already active: set pause and extend duration
     *               exponentially.  Schedule task after pause expires.
     *               If pause already active: schedule after remaining pause.
     *  TRANSIENT  → standard exponential backoff up to maxAttempts.
     * </pre>
     */
    public void scheduleRetry(SyncTask task, int attempt, ErrorClass errorClass) {
        String filename = task.getFilename();

        switch (errorClass) {

            case PERMANENT: {
                logger.log("ERROR",
                    String.format(
                        "Permanent error for '%s' — giving up immediately"
                        + " (error type does not benefit from retry).", filename));
                permanentFailureCount.incrementAndGet();
                stats.incrementErrors();
                retryAttempts.remove(filename);
                return;
            }

            case DISK_FULL: {
                long now          = System.currentTimeMillis();
                long currentUntil = diskFullUntilMs.get();
                long delayMs;

                if (now >= currentUntil) {
                    // Fresh disk-full detection (or previous pause expired).
                    // Escalate pause duration exponentially, capped at the max.
                    long count   = diskFullPauseCount.incrementAndGet();
                    long pauseMs = Math.min(
                        DISK_FULL_BASE_PAUSE_MS * (1L << Math.min(count - 1, 10)),
                        DISK_FULL_MAX_PAUSE_MS);
                    diskFullUntilMs.set(now + pauseMs);
                    delayMs = pauseMs;
                    logger.log("ERROR",
                        String.format(
                            "DISK FULL detected for '%s' — pausing all writes"
                            + " for %d s (pause event #%d).",
                            filename, pauseMs / 1000, count));
                } else {
                    // Pause already active — wait until it clears (+1 s buffer).
                    delayMs = currentUntil - now + 1_000L;
                    logger.log("RETRY",
                        String.format(
                            "Disk-full pause active for '%s' — deferring %d s.",
                            filename, delayMs / 1000));
                }

                retryAttempts.put(filename, attempt + 1);
                scheduler.schedule(
                    () -> poolManager.submitTask(task),
                    delayMs, TimeUnit.MILLISECONDS);
                return;
            }

            case TRANSIENT:
            default: {
                if (attempt >= maxAttempts) {
                    logger.log("ERROR",
                        String.format(
                            "Max retries (%d) exceeded for '%s' — abandoning.",
                            maxAttempts, filename));
                    stats.incrementErrors();
                    retryAttempts.remove(filename);
                    return;
                }

                long delayMs = 1000L * (1L << attempt); // 1s, 2s, 4s, …
                retryAttempts.put(filename, attempt + 1);

                logger.log("RETRY",
                    String.format(
                        "Scheduling retry %d/%d for '%s' in %d ms.",
                        attempt + 1, maxAttempts, filename, delayMs));

                scheduler.schedule(
                    () -> poolManager.submitTask(task),
                    delayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    /**
     * Backward-compatible overload.  Classifies the error as
     * {@link ErrorClass#TRANSIENT} (safe default used by code paths
     * that do not have a specific error context).
     */
    public void scheduleRetry(SyncTask task, int attempt) {
        scheduleRetry(task, attempt, ErrorClass.TRANSIENT);
    }

    /**
     * Returns {@code true} while the disk-full pause is active.
     *
     * <p>Copy tasks call this before any write to defer work without
     * attempting a doomed I/O operation.  An IOException thrown after a
     * positive check is classified as DISK_FULL and re-scheduled after
     * the current pause expires.</p>
     */
    public boolean isDiskFull() {
        return System.currentTimeMillis() < diskFullUntilMs.get();
    }

    /**
     * Returns {@code true} when further retries are still permitted.
     */
    public boolean shouldRetry(String filename) {
        return retryAttempts.getOrDefault(filename, 0) < maxAttempts;
    }

    /**
     * Marks {@code filename} as successfully resolved — evicts from the
     * retry-tracking map and resets any per-file state.
     */
    public void markSuccess(String filename) {
        retryAttempts.remove(filename);
    }

    // ── Metrics ───────────────────────────────────────────────────────────────

    /** Total files permanently abandoned (no retry) this session. */
    public long getPermanentFailureCount() { return permanentFailureCount.get(); }

    /** Total number of times a disk-full pause was initiated. */
    public long getDiskFullPauseCount()    { return diskFullPauseCount.get();    }

    /** {@code true} if a disk-full pause is currently active. */
    public boolean isDiskFullActive()      { return isDiskFull();                }

    // ── Shutdown ──────────────────────────────────────────────────────────────

    /**
     * Stops the retry scheduler.
     *
     * <p>{@code shutdownNow()} cancels pending futures and sends interrupt
     * signals to the scheduler thread — analogous to SIGTERM + SIGKILL.</p>
     */
    public void shutdown() {
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
