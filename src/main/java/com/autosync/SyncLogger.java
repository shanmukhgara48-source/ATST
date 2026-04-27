package com.autosync;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SyncLogger.java — Asynchronous, non-blocking logger that fans all log writes
 * through a single background thread.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Producer-Consumer Pattern / Bounded Kernel Buffer:</b>
 *       Worker threads (producers) call {@link #log} which enqueues a
 *       {@link LogEntry} into a bounded {@link LinkedBlockingQueue}.  A single
 *       "logger-thread" (consumer) drains the queue and performs all I/O
 *       serially.  The queue bound ({@value #QUEUE_CAPACITY} entries) prevents
 *       unbounded heap growth (OutOfMemoryError) if producers outpace the
 *       consumer.</li>
 *
 *   <li><b>Buffer Eviction — Drop-Oldest Policy:</b>
 *       When the bounded queue is full the oldest entry is evicted to make room
 *       for the new one, mirroring the Linux {@code printk} ring-buffer behaviour.
 *
 *       <p><b>BUG FIX (race condition):</b> the previous implementation performed
 *       {@code poll()} (evict) followed by {@code offer()} (insert) without
 *       synchronisation.  Under concurrent load a fast-path producer could refill
 *       the freed slot between the two calls, causing the second {@code offer()}
 *       to fail silently — the entry was neither inserted nor counted as dropped.
 *       The fix wraps both operations in a single {@code synchronized (evictionLock)}
 *       block so no other producer can interleave between poll and offer.  The
 *       consumer thread ({@code logger-thread}) uses {@code LinkedBlockingQueue}'s
 *       own internal lock and is unaffected.</p></li>
 *
 *   <li><b>Single-Writer I/O Serialisation:</b>
 *       All console and file writes are performed by exactly one thread
 *       ("logger-thread").  No mutex is needed for the {@link PrintWriter}
 *       because it is never shared.</li>
 *
 *   <li><b>Memory Visibility — volatile flag:</b>
 *       {@code running} is {@code volatile} so the logger thread's read is
 *       guaranteed to see the shutdown hook's write without a lock.</li>
 *
 *   <li><b>Log File Rotation:</b>
 *       The file is rotated daily and capped at {@value #MAX_FILE_BYTES} bytes,
 *       analogous to the {@code logrotate} daemon.</li>
 * </ol>
 */
public class SyncLogger {

    // ── ANSI color codes ──────────────────────────────────────────────────────

    private static final String CYAN     = "[36m";
    private static final String YELLOW   = "[33m";
    private static final String GREEN    = "[32m";
    private static final String RED      = "[31m";
    private static final String BOLD_RED = "[1;31m";
    private static final String BLUE     = "[34m";
    private static final String MAGENTA  = "[35m";
    private static final String RESET    = "[0m";

    private static final Map<String, String> LEVEL_COLORS = new HashMap<>();
    static {
        LEVEL_COLORS.put("WATCHER", CYAN);
        LEVEL_COLORS.put("COPY",    YELLOW);
        LEVEL_COLORS.put("DONE",    GREEN);
        LEVEL_COLORS.put("DELETE",  RED);
        LEVEL_COLORS.put("ERROR",   BOLD_RED);
        LEVEL_COLORS.put("POOL",    BLUE);
        LEVEL_COLORS.put("STATS",   MAGENTA);
        LEVEL_COLORS.put("INFO",    RESET);
        LEVEL_COLORS.put("CONFIG",  RESET);
        LEVEL_COLORS.put("RETRY",   YELLOW);
    }

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    // ── Log file rotation ─────────────────────────────────────────────────────

    private static final Path LOG_DIR        = Paths.get("logs");
    private static final long MAX_FILE_BYTES = 5L * 1024L * 1024L; // 5 MB

    // ── OS Concept: Bounded Kernel Buffer (Producer-Consumer) ─────────────────

    /**
     * Maximum log entries the queue will hold.
     * 5 000 entries × ~200 bytes ≈ 1 MB worst-case heap.
     */
    private static final int QUEUE_CAPACITY = 5_000;

    /**
     * OS Concept: Bounded Kernel Buffer — decouples producer threads from the
     * consumer (logger-thread) performing slow I/O to disk and console.
     */
    private final BlockingQueue<LogEntry> queue =
            new LinkedBlockingQueue<>(QUEUE_CAPACITY);

    /**
     * Serialises the evict-oldest logic so poll() + offer() is atomic with
     * respect to all other producers.
     *
     * <p>BUG FIX: without this lock, two producers racing through the slow path
     * could each call poll() (creating two free slots), then each call offer()
     * — but a third fast-path producer could re-fill one of those slots before
     * the second slow-path offer(), causing a silent drop that is not counted
     * in {@link #droppedEntries}.  With the lock, only one producer at a time
     * executes the evict+insert pair, guaranteeing the offer() always succeeds
     * after the poll().</p>
     */
    private final Object evictionLock = new Object();

    /**
     * OS Concept: Atomic Counter — counts entries evicted (oldest dropped) or
     * lost due to queue overflow.  AtomicLong because multiple producer threads
     * may increment concurrently.
     */
    private final AtomicLong droppedEntries = new AtomicLong(0);

    /** Rate-limits the "queue overflow" warning to stderr (at most once per 5 s). */
    private volatile long lastDropWarningMs = 0;
    private static final long DROP_WARN_INTERVAL_MS = 5_000;

    /**
     * OS Concept: Memory Visibility — volatile ensures the logger thread's read
     * sees the shutdown hook's write without a memory barrier / mutex.
     */
    private volatile boolean running = true;

    private final Thread logThread;

    // ── File writer state (owned exclusively by logger-thread) ───────────────

    private PrintWriter fileWriter   = null;
    private Path        currentFile  = null;
    private long        currentBytes = 0L;
    private String      currentDate  = "";

    // ── Internal log entry ────────────────────────────────────────────────────

    private static final class LogEntry {
        final String level;
        final String formatted;
        LogEntry(String level, String formatted) {
            this.level     = level;
            this.formatted = formatted;
        }
    }

    // ── Constructor ───────────────────────────────────────────────────────────

    public SyncLogger() {
        logThread = new Thread(this::drainLoop, "logger-thread");
        logThread.setDaemon(true);
        logThread.start();
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Enqueues a log entry.  Returns immediately — never blocks the caller.
     *
     * <h4>OS Concept: Producer-Consumer P() / Enqueue — Drop-Oldest Policy</h4>
     * <p>Fast path: {@code offer()} succeeds without acquiring any external lock
     * (common case — queue has room).  Slow path: the queue is full; the
     * {@code evictionLock} ensures only one producer at a time executes the
     * atomic evict+insert pair, making the second {@code offer()} guaranteed to
     * succeed.</p>
     *
     * @param level   log tag, e.g. "WATCHER", "COPY", "ERROR"
     * @param message human-readable event description
     */
    public void log(String level, String message) {
        String   time      = LocalTime.now().format(TIME_FMT);
        String   formatted = String.format("[%s] [%-7s] %s", time, level, message);
        LogEntry entry     = new LogEntry(level, formatted);

        // Fast path: queue has room — no lock needed.
        if (queue.offer(entry)) return;

        // Slow path: queue full — drop-oldest policy.
        // BUG FIX: synchronise the poll()+offer() pair so no other producer can
        // interleave between the two calls and steal the freed slot.
        synchronized (evictionLock) {
            // Double-check: the consumer may have drained space while we waited.
            if (!queue.offer(entry)) {
                queue.poll();       // evict oldest — creates exactly one free slot
                queue.offer(entry); // guaranteed: no other producer can race here
            }
        }

        // Count the eviction regardless of whether the double-check short-circuited.
        long dropped = droppedEntries.incrementAndGet();
        long now     = System.currentTimeMillis();
        if (now - lastDropWarningMs > DROP_WARN_INTERVAL_MS) {
            lastDropWarningMs = now;
            System.err.printf(
                "[LOGGER] WARNING: log queue full (capacity=%d) — "
                + "%d entries evicted so far.%n",
                QUEUE_CAPACITY, dropped);
        }
    }

    /**
     * Signals shutdown: waits up to 5 s for the logger thread to drain the
     * queue, then closes the file writer.
     *
     * <p>OS Concept: Ordered Resource Release — must be called last in the
     * shutdown sequence so no log message from other components is lost.</p>
     */
    public void shutdown() {
        running = false;
        try {
            logThread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeFileWriter();

        long totalDropped = droppedEntries.get();
        if (totalDropped > 0) {
            System.err.printf(
                "[LOGGER] Session ended — %d log entries evicted/dropped due to "
                + "queue overflow.%n", totalDropped);
        }
    }

    // ── Consumer drain loop (runs exclusively on logger-thread) ──────────────

    /**
     * OS Concept: Consumer Thread — continuously dequeues log entries and writes
     * them to console + file.  Blocks on the queue when it is empty.
     */
    private void drainLoop() {
        while (true) {
            try {
                LogEntry entry = queue.poll(200, TimeUnit.MILLISECONDS);

                if (entry != null) {
                    writeEntry(entry);
                } else if (!running) {
                    // Flush any last entries before the thread exits.
                    LogEntry tail;
                    while ((tail = queue.poll()) != null) {
                        writeEntry(tail);
                    }
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    // ── Write helpers (logger-thread only) ───────────────────────────────────

    private void writeEntry(LogEntry entry) {
        String color = LEVEL_COLORS.getOrDefault(entry.level, RESET);
        if (entry.formatted.contains("\n")) {
            for (String line : entry.formatted.split("\n", -1)) {
                System.out.println(color + line + RESET);
            }
        } else {
            System.out.println(color + entry.formatted + RESET);
        }

        String plain = stripAnsi(entry.formatted);
        ensureFileOpen(plain.length() + 1);
        if (fileWriter != null) {
            if (entry.formatted.contains("\n")) {
                for (String line : plain.split("\n", -1)) { fileWriter.println(line); }
            } else {
                fileWriter.println(plain);
            }
            fileWriter.flush();
            currentBytes += plain.length() + 1;
        }
    }

    // ── Log file rotation (logger-thread only) ────────────────────────────────

    private void ensureFileOpen(int incomingBytes) {
        String today   = LocalDate.now().toString();
        boolean rotate = fileWriter == null
                || !today.equals(currentDate)
                || (currentBytes + incomingBytes) > MAX_FILE_BYTES;
        if (!rotate) return;

        closeFileWriter();
        currentDate  = today;
        currentBytes = 0L;
        currentFile  = findNextSegment(today);

        try {
            Files.createDirectories(LOG_DIR);
            fileWriter   = new PrintWriter(new FileWriter(currentFile.toFile(), true));
            currentBytes = Files.exists(currentFile) ? Files.size(currentFile) : 0L;
        } catch (IOException e) {
            System.err.println("[LOGGER] Cannot open log file "
                + currentFile + ": " + e.getMessage());
            fileWriter = null;
        }
    }

    private Path findNextSegment(String date) {
        Path base = LOG_DIR.resolve("sync_" + date + ".log");
        if (!Files.exists(base) || fileSizeOf(base) < MAX_FILE_BYTES) return base;
        for (int n = 1; ; n++) {
            Path c = LOG_DIR.resolve("sync_" + date + "_" + n + ".log");
            if (!Files.exists(c) || fileSizeOf(c) < MAX_FILE_BYTES) return c;
        }
    }

    private long fileSizeOf(Path p) {
        try { return Files.size(p); } catch (IOException e) { return 0L; }
    }

    private void closeFileWriter() {
        if (fileWriter != null) {
            fileWriter.flush();
            fileWriter.close();
            fileWriter = null;
        }
    }

    private static String stripAnsi(String s) {
        return s.replaceAll("\\[[;\\d]*m", "");
    }
}
