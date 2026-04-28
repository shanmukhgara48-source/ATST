package com.autosync;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SyncStats.java — Centralised, thread-safe statistics accumulator.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Atomic Operations (Lock-Free Counters):</b>
 *       Every counter is an {@link AtomicLong} backed by a hardware
 *       Compare-And-Swap (CAS) instruction.  Many-writers can increment
 *       counters simultaneously with zero lock contention — the same
 *       mechanism used by Linux kernel per-CPU statistics ({@code percpu_counter})
 *       and the {@code /proc/net/dev} interface that accumulates packet
 *       counts across all CPU cores without a global lock.</li>
 *
 *   <li><b>Periodic Interrupt / Accounting Timer:</b>
 *       A single-thread {@link ScheduledExecutorService} fires
 *       {@link #printDashboard()} at fixed intervals.  This mirrors the
 *       Linux kernel's accounting timer (fired by {@code ITIMER_REAL} /
 *       {@code jiffies}) that periodically samples process statistics and
 *       updates {@code /proc/[pid]/stat} without being triggered by the
 *       processes themselves.</li>
 *
 *   <li><b>Memory Visibility (No Synchronisation Needed):</b>
 *       {@link AtomicLong#get()} / {@link AtomicLong#incrementAndGet()} carry
 *       full {@code volatile} semantics in the Java Memory Model — any thread
 *       that reads the counter after an increment is guaranteed to see the
 *       updated value, with no explicit {@code synchronized} block or
 *       {@code volatile} declaration needed on the field itself.</li>
 *
 *   <li><b>Ready-Queue Depth (Pending Task Accounting):</b>
 *       {@code pending = tasksQueued − tasksCompleted} gives an instantaneous
 *       view of in-flight work — the same metric exposed by the Linux scheduler
 *       as the run-queue length ({@code /proc/loadavg}).</li>
 *
 *   <li><b>Content-Dedup Accounting:</b>
 *       {@code filesSkipped} counts copies avoided by SHA-256 content-hash
 *       comparison, analogous to the dedup-ratio statistic reported by ZFS
 *       ({@code zpool status -D}).</li>
 *
 *   <li><b>Live Terminal Dashboard (ANSI In-Place Refresh):</b>
 *       {@link #printDashboard()} writes ANSI escape sequences directly to
 *       {@link System#out}, clearing the screen and redrawing stats in place
 *       — identical to the {@code top(1)} / {@code htop} approach: write the
 *       full frame, then overwrite with the next frame without scrolling.</li>
 * </ol>
 */
public class SyncStats {

    // ── OS Concept: Lock-Free Atomic Counters ─────────────────────────────────
    // Each counter uses a hardware CAS instruction for increment.
    // No mutex is needed even when all 8 worker threads update simultaneously.

    /** Files created in the destination (CREATE events). */
    private final AtomicLong totalFilesCreated     = new AtomicLong(0);

    /** Files overwritten in the destination (MODIFY events). */
    private final AtomicLong totalFilesModified    = new AtomicLong(0);

    /** Files removed from the destination (DELETE events). */
    private final AtomicLong totalFilesDeleted     = new AtomicLong(0);

    /** Cumulative bytes transferred to the destination. */
    private final AtomicLong totalBytesTransferred = new AtomicLong(0);

    /** Tasks that failed after all retries were exhausted. */
    private final AtomicLong totalErrors           = new AtomicLong(0);

    // OS Concept: Ready-Queue Accounting — submitted but not yet completed
    private final AtomicLong tasksQueued           = new AtomicLong(0);
    private final AtomicLong tasksCompleted        = new AtomicLong(0);

    // OS Concept: Content-Dedup Accounting — copies skipped by checksum match
    private final AtomicLong filesSkipped          = new AtomicLong(0);

    // OS Concept: Metadata Cache Hit Accounting — copies skipped because the
    // registry's mtime+size matched (faster than SHA-256; no I/O at all)
    private final AtomicLong registryHits          = new AtomicLong(0);

    // OS Concept: Rename-as-Inode-Relink Accounting — DELETE+CREATE pairs
    // collapsed into a single in-destination Files.move() (no source re-read).
    private final AtomicLong renamesOptimized      = new AtomicLong(0);

    // ── OS Concept: Live Progress State ──────────────────────────────────────
    // Maps filename → [bytesWritten, totalBytes] for in-flight large-file copies.
    // ConcurrentHashMap: worker threads write; the scheduler thread reads.
    // Reading a stale snapshot is fine — the dashboard is best-effort.
    private final ConcurrentHashMap<String, long[]> largeFileProgress =
            new ConcurrentHashMap<>();

    // ── OS Concept: Throughput Sampling ──────────────────────────────────────
    // These fields are written and read exclusively by the single scheduler
    // thread, so no atomics or synchronisation are needed (thread confinement).
    private long lastSnapshotBytes  = 0L;
    private long lastSnapshotTimeNs = System.nanoTime();

    // ── Dependencies ──────────────────────────────────────────────────────────

    private final SyncLogger logger;

    // Design fix: read max worker count from config at construction so
    // printDashboard() never needs poolManager just for the static denominator.
    private final int maxWorkers;

    // OS Concept: Live-Dashboard Back-Reference — pool manager registered after
    // construction for live active-count and queue-depth only.
    // volatile so the scheduler thread observes the write from main thread.
    private volatile ThreadPoolManager poolManager = null;

    // Design fix: when the Swing GUI is running, the ANSI full-screen clear
    // conflicts with SyncLogger's stdout writes.  GUI mode keeps periodic
    // accounting active but suppresses the VT100 repaint.
    private volatile boolean guiMode = false;

    // ── OS Concept: Periodic Accounting Timer ────────────────────────────────
    // Single daemon thread fires the dashboard printer at a configurable rate,
    // analogous to the kernel's accounting tick that samples /proc statistics.
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "stats-scheduler");
                t.setDaemon(true); // OS Concept: Daemon Thread — must not block JVM exit
                return t;
            });

    // ── Constructor ───────────────────────────────────────────────────────────

    public SyncStats(SyncLogger logger, ConfigLoader config) {
        this.logger     = logger;
        this.maxWorkers = config.getInt("thread.pool.size", 4);

        int intervalSecs = config.getInt("stats.interval.seconds", 5);

        // OS Concept: Periodic Interrupt — schedule a repeating callback at a
        // fixed rate.  Initial delay == interval so the dashboard does not fire
        // immediately on startup before any work has been done.
        scheduler.scheduleAtFixedRate(
                this::printDashboard,
                intervalSecs,
                intervalSecs,
                TimeUnit.SECONDS);
    }

    // ── Registration ──────────────────────────────────────────────────────────

    /**
     * Called by {@link ThreadPoolManager} at the end of its own constructor to
     * register itself so the live dashboard can display active-worker count and
     * queue depth.
     *
     * <p>OS Concept: Driver Self-Registration — analogous to a kernel module
     * calling {@code register_blkdev()} to make itself visible to the I/O
     * scheduler after initialisation completes.</p>
     */
    public void setPoolManager(ThreadPoolManager pm) {
        this.poolManager = pm;
    }

    /** Suppresses the ANSI full-screen repaint when the Swing GUI is active. */
    public void setGuiMode(boolean guiMode) {
        this.guiMode = guiMode;
    }

    // ── Increment methods — called by worker threads ──────────────────────────
    // OS Concept: Atomic Increment — each method is a single CAS instruction;
    // no lock contention even when all pool threads call in parallel.

    public void incrementFilesCreated()         { totalFilesCreated.incrementAndGet(); }
    public void incrementFilesModified()        { totalFilesModified.incrementAndGet(); }
    public void incrementFilesDeleted()         { totalFilesDeleted.incrementAndGet(); }
    public void addBytesTransferred(long bytes) { totalBytesTransferred.addAndGet(bytes); }
    public void incrementErrors()               { totalErrors.incrementAndGet(); }
    public void incrementTasksQueued()          { tasksQueued.incrementAndGet(); }
    public void incrementTasksCompleted()       { tasksCompleted.incrementAndGet(); }

    /**
     * Increments the count of copies skipped because source and dest had
     * identical SHA-256 checksums (content-based deduplication).
     */
    public void incrementFilesSkipped()         { filesSkipped.incrementAndGet(); }

    /**
     * Increments the count of copies skipped because the StateRegistry's
     * mtime+size matched — the cheapest possible dedup (pure map lookup,
     * no I/O).  Analogous to a TLB hit that avoids a page-table walk.
     */
    public void incrementRegistryHits()         { registryHits.incrementAndGet(); }

    /**
     * Increments the count of DELETE+CREATE pairs detected as a rename and
     * collapsed into a single in-destination {@link java.nio.file.Files#move}.
     * Avoids a full source re-read and re-copy of the renamed file.
     */
    public void incrementRenamesOptimized()     { renamesOptimized.incrementAndGet(); }

    public long getRenamesOptimized()           { return renamesOptimized.get(); }

    // ── Large-file Progress Tracking ─────────────────────────────────────────

    /**
     * Updates the in-progress byte count for a large-file copy.
     *
     * <p>OS Concept: I/O Progress Register — analogous to a DMA controller's
     * "bytes remaining" register that the kernel reads to report progress
     * (e.g., {@code /proc/pid/fdinfo} on Linux, or the Windows
     * {@code CopyFileEx} progress callback).</p>
     *
     * @param filename     relative file path (used as the map key)
     * @param bytesWritten bytes written so far
     * @param totalBytes   total file size in bytes
     */
    public void updateLargeFileProgress(String filename,
                                        long bytesWritten,
                                        long totalBytes) {
        long[] slot = largeFileProgress.computeIfAbsent(
                filename, k -> new long[2]);
        slot[0] = bytesWritten;
        slot[1] = totalBytes;
    }

    /**
     * Removes the progress entry for a completed or failed large-file copy.
     *
     * <p>OS Concept: I/O Descriptor Release — analogous to closing a file
     * descriptor that was used to track a long I/O operation.</p>
     */
    public void clearLargeFileProgress(String filename) {
        largeFileProgress.remove(filename);
    }

    // ── Read methods ──────────────────────────────────────────────────────────

    // OS Concept: Atomic Read — full memory-visibility guarantee, no lock
    public long getTasksQueued()    { return tasksQueued.get(); }
    public long getTasksCompleted() { return tasksCompleted.get(); }

    // ── Dashboard ─────────────────────────────────────────────────────────────

    /**
     * Clears the terminal and redraws the live stats panel using ANSI escape
     * codes — identical to the rendering strategy used by {@code top(1)} and
     * {@code htop}: write the full frame, then overwrite on the next tick.
     *
     * <h4>OS Concept: ANSI Terminal Control (VT100 Escape Sequences)</h4>
     * <p>{@code \033[H\033[2J} is a two-command VT100 sequence:
     * {@code \033[H} moves the cursor to row 1, col 1; {@code \033[2J} erases
     * the entire screen.  Together they reset the visible frame — the same
     * mechanism the kernel's TTY layer uses when a full-screen ncurses
     * application repaints itself.</p>
     *
     * <p>Output goes directly to {@link System#out} (bypassing the logger's
     * queue) because ANSI control codes must land on stdout in the same write
     * as the content they position — interleaving with log entries would
     * corrupt the display.</p>
     */
    public void printDashboard() {
        // OS Concept: Atomic Stats Snapshot — all reads happen in one method
        // call.  Each AtomicLong.get() is sequentially consistent; the snapshot
        // is always coherent (no counter partially updated between two reads).
        long created   = totalFilesCreated.get();
        long modified  = totalFilesModified.get();
        long deleted   = totalFilesDeleted.get();
        long skipped   = filesSkipped.get();
        long regHits   = registryHits.get();
        long bytes     = totalBytesTransferred.get();
        long errors    = totalErrors.get();

        // OS Concept: Ready-Queue Depth (run-queue length analogue)
        long pending   = Math.max(0L, tasksQueued.get() - tasksCompleted.get());
        long completed = tasksCompleted.get();

        // OS Concept: Pool Telemetry — read active-worker count from pool manager
        ThreadPoolManager pm = poolManager; // read volatile once (prevents torn read)
        int activeWorkers = (pm != null) ? pm.getActiveThreadCount() : 0;
        int queueDepth    = (pm != null) ? pm.getQueuedTaskCount()    : (int) pending;

        // OS Concept: Throughput Sampling — Δbytes / Δtime (like vmstat's
        // "bi/bo" fields which sample block I/O over a fixed reporting interval)
        long   nowNs      = System.nanoTime();
        long   deltaNs    = nowNs - lastSnapshotTimeNs;
        long   deltaBytes = bytes - lastSnapshotBytes;
        double mbps = deltaNs > 0
                ? (deltaBytes / 1_048_576.0) / (deltaNs / 1_000_000_000.0)
                : 0.0;
        lastSnapshotBytes  = bytes;
        lastSnapshotTimeNs = nowNs;

        // When the Swing GUI is active, skip the VT100 repaint — it would
        // corrupt the terminal output interleaved with SyncLogger's writes.
        if (guiMode) return;

        StringBuilder sb = new StringBuilder(1024);

        // OS Concept: ANSI Escape — cursor home + clear screen (VT100 \033[H\033[2J)
        sb.append("\033[H\033[2J");

        String h = "\u2500".repeat(52);
        String top    = "\u250C" + h + "\u2510";
        String sep    = "\u251C" + h + "\u2524";
        String bottom = "\u2514" + h + "\u2518";

        sb.append(top).append('\n');
        sb.append(row("      ATST LIVE SYNC DASHBOARD              ")).append('\n');
        sb.append(sep).append('\n');

        // Active Workers load bar (OS Concept: /proc/loadavg visual analogue)
        sb.append(row(workerBar(activeWorkers, maxWorkers))).append('\n');
        sb.append(row(String.format("  Queue Depth  : %-6d pending tasks        ", queueDepth))).append('\n');
        sb.append(row(String.format("  Throughput   : %-8.2f MB/s               ", mbps))).append('\n');

        sb.append(sep).append('\n');

        // File operation counters
        sb.append(row(String.format("  \u2714 Created   : %6d files               ", created))).append('\n');
        sb.append(row(String.format("  \u270E Modified  : %6d files               ", modified))).append('\n');
        sb.append(row(String.format("  \u2718 Deleted   : %6d files               ", deleted))).append('\n');
        sb.append(row(String.format("  \u23E9 Skipped   : %6d (identical content)  ", skipped))).append('\n');
        sb.append(row(String.format("  \u26A1 Reg.Hits  : %6d (mtime+size cache)   ", regHits))).append('\n');
        sb.append(row(String.format("  \u2191 Transferred: %-30s", formatBytes(bytes)))).append('\n');
        sb.append(row(String.format("  \u2716 Errors    : %6d                     ", errors))).append('\n');
        sb.append(row(String.format("  \u23F3 Queue     : %6d pending              ", pending))).append('\n');
        sb.append(row(String.format("  \u2713 Completed : %6d tasks                ", completed))).append('\n');

        // Large-file progress bars
        // OS Concept: /proc/pid/fdinfo "pos" field — shows in-flight I/O progress
        if (!largeFileProgress.isEmpty()) {
            sb.append(sep).append('\n');
            sb.append(row("  In-Progress Large Files:                    ")).append('\n');
            for (java.util.Map.Entry<String, long[]> e : largeFileProgress.entrySet()) {
                long[] v        = e.getValue();
                long   written  = v[0];
                long   total    = v[1];
                int    pct      = total > 0 ? (int)(written * 100L / total) : 0;
                String shortName = truncate(e.getKey(), 20);
                String bar       = progressBar(pct, 16);
                sb.append(row(String.format("  %-20s %s %3d%%", shortName, bar, pct))).append('\n');
            }
        }

        sb.append(bottom).append('\n');

        // Write the full frame in one shot — avoids interleaving with log entries
        System.out.print(sb);
        System.out.flush();
    }

    /**
     * Returns a compact one-liner summary — used by the shutdown hook and
     * wherever a concise status is needed.
     *
     * <p>OS Concept: Accounting Summary — equivalent to the final line printed
     * by {@code /usr/bin/time} when a process exits (wall time, bytes, errors).</p>
     */
    public String getSummary() {
        return String.format(
            "Created: %d | Modified: %d | Deleted: %d | "
          + "Skipped: %d | Registry Hits: %d | "
          + "Transferred: %s | Errors: %d | Completed: %d",
            totalFilesCreated.get(),
            totalFilesModified.get(),
            totalFilesDeleted.get(),
            filesSkipped.get(),
            registryHits.get(),
            formatBytes(totalBytesTransferred.get()),
            totalErrors.get(),
            tasksCompleted.get());
    }

    // ── Shutdown ──────────────────────────────────────────────────────────────

    /**
     * Stops the periodic dashboard scheduler.
     *
     * <p>OS Concept: Timer Deactivation — analogous to calling
     * {@code del_timer()} in the Linux kernel to cancel a recurring
     * software timer before the system shuts down.</p>
     */
    public void shutdown() {
        scheduler.shutdown();
        try {
            scheduler.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Wraps {@code content} in Unicode box-drawing vertical bars, padding or
     * truncating to exactly 52 visible characters.
     */
    private static String row(String content) {
        String padded = String.format("%-52s", content);
        if (padded.length() > 52) padded = padded.substring(0, 52);
        return "\u2502" + padded + "\u2502";
    }

    /**
     * Builds a compact "Active Workers" load bar.
     *
     * <p>OS Concept: Load Average Visualisation — analogous to the CPU-usage
     * bar in {@code htop} that fills proportionally to the number of busy CPUs
     * out of the total pool size.</p>
     *
     * <pre>  Active Workers: [████████░░░░] 4 / 8</pre>
     */
    private static String workerBar(int active, int max) {
        if (max <= 0) return "  Active Workers: N/A                         ";
        int filled = max > 0 ? (active * 12 / max) : 0;
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < 12; i++) bar.append(i < filled ? '\u2588' : '\u2591');
        bar.append(']');
        return String.format("  Active Workers: %s %d / %d         ", bar, active, max);
    }

    /**
     * Builds a simple ASCII progress bar for large-file transfer tracking.
     *
     * <p>OS Concept: I/O Progress Bar — analogous to the progress indicator
     * shown by {@code dd(1) status=progress} or {@code rsync --progress}.</p>
     */
    private static String progressBar(int pct, int width) {
        int filled = width * pct / 100;
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < width; i++) bar.append(i < filled ? '\u2588' : '\u2591');
        bar.append(']');
        return bar.toString();
    }

    /** Truncates {@code s} to at most {@code max} characters, appending "…" if cut. */
    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max - 1) + "\u2026";
    }

    /**
     * Human-readable byte size: B, KB, MB, GB.
     *
     * <p>OS Concept: Unit Formatting — identical to the output of
     * {@code ls -lh} or {@code df -h} in a UNIX shell.</p>
     */
    static String formatBytes(long bytes) {
        if (bytes < 1_024L)                   return bytes + " B";
        if (bytes < 1_024L * 1_024L)          return String.format("%.1f KB", bytes / 1_024.0);
        if (bytes < 1_024L * 1_024L * 1_024L) return String.format("%.1f MB", bytes / (1_024.0 * 1_024));
        return String.format("%.2f GB", bytes / (1_024.0 * 1_024 * 1_024));
    }
}
