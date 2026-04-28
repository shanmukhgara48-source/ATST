package com.autosync;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.file.StandardWatchEventKinds.*;

/**
 * DirectoryWatcher.java — Kernel-backed recursive file-system event monitor
 * with startup scan, periodic reconciliation, and rename detection.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Interrupt-Driven I/O (NIO WatchService):</b>
 *       {@link WatchService} is a JVM façade over the OS's native
 *       file-system notification mechanism ({@code inotify} on Linux,
 *       {@code kqueue} on macOS, {@code ReadDirectoryChangesW} on Windows).
 *       The OS kernel fires an interrupt when a directory entry changes;
 *       the WatchService delivers that as a {@link WatchEvent} — eliminating
 *       the need for polling.</li>
 *
 *   <li><b>Memory Visibility — volatile flag:</b>
 *       {@code running} is {@code volatile} so the watcher thread's read is
 *       guaranteed to observe the shutdown hook's write without a lock.</li>
 *
 *   <li><b>Event Debouncing (Software Filter):</b>
 *       The OS delivers multiple raw events per logical file change.
 *       {@code lastProcessed} maps each filename to the last event timestamp;
 *       events within the debounce window are silently dropped.</li>
 *
 *   <li><b>Resource Safety — AtomicReference + AutoCloseable:</b>
 *       The WatchService handle is stored in an {@link AtomicReference} so
 *       {@link #closeWatchService()} is idempotent and safe to call from any
 *       thread.  {@code getAndSet(null)} ensures the handle is closed exactly
 *       once regardless of how many threads race to close it.</li>
 *
 *   <li><b>Startup Scan (Initial State Sync):</b>
 *       Before entering the event loop, {@link #performStartupScan()} walks
 *       the source tree and submits copy tasks for any file absent from or
 *       newer than its counterpart in the destination.  This eliminates the
 *       window between "first run" and "first event" during which the
 *       destination could miss pre-existing files.</li>
 *
 *   <li><b>Periodic Reconciliation (Anti-Drift):</b>
 *       {@link WatchService} is not 100% reliable — events can be lost under
 *       high load ({@code OVERFLOW}), across filesystem boundaries, or after
 *       NFS / FUSE errors.  A scheduled {@link #reconcile()} walk compares
 *       source and destination every {@code reconcile.interval.minutes}
 *       minutes and corrects any drift — analogous to a filesystem fsck or a
 *       distributed-systems anti-entropy reconciliation process.</li>
 *
 *   <li><b>Rename Detection (Best-Effort):</b>
 *       A rename produces a DELETE followed by a CREATE.  The watcher
 *       records each DELETE with its timestamp.  When a CREATE arrives
 *       within {@value #RENAME_WINDOW_MS} ms of a recent DELETE, it logs
 *       a "possible rename" hint.  The corrective action (copy) happens
 *       regardless — the hint is informational only.</li>
 * </ol>
 */
public class DirectoryWatcher implements Runnable, AutoCloseable {

    // ── Constants ─────────────────────────────────────────────────────────────

    /** Time window in which a CREATE after a DELETE is flagged as a possible rename. */
    private static final long RENAME_WINDOW_MS = 5_000L;

    /** Files owned by ATST inside the destination tree, not user payload. */
    private static final String STATE_JOURNAL_NAME = ".sync_state.journal";
    private static final String STATE_JOURNAL_TMP_NAME = STATE_JOURNAL_NAME + ".tmp";

    // ── Fields ────────────────────────────────────────────────────────────────

    private final Path              sourceDir;
    private final Path              destDir;
    private final ThreadPoolManager poolManager;
    private final FileFilter        fileFilter;
    private final SyncLogger        logger;
    private final SyncStats         stats;
    private final RetryManager      retryManager;
    private final StateRegistry     registry;
    private final SyncObserver      observer;

    private final long debounceMs;
    private final int  reconcileIntervalMin;

    /**
     * OS Concept: Event Debounce / Software Filter — tracks the last-processed
     * timestamp (epoch ms) per relative filename.
     */
    private final ConcurrentHashMap<String, Long> lastProcessed =
            new ConcurrentHashMap<>();

    /**
     * OS Concept: Interrupt Vector Table analogue — maps each {@link WatchKey}
     * to the directory it watches.
     */
    private final ConcurrentHashMap<WatchKey, Path> watchKeyToPaths =
            new ConcurrentHashMap<>();

    /** OS Concept: Atomic Counter — total valid events since startup. */
    private final AtomicLong totalEventsDetected = new AtomicLong(0);

    /**
     * Rename detection: maps relative path → epoch-ms of the DELETE event.
     * Entries older than RENAME_WINDOW_MS are pruned on each CREATE event.
     */
    private final ConcurrentHashMap<String, Long> recentDeleteTimes =
            new ConcurrentHashMap<>();

    /**
     * OS Concept: Memory Visibility (volatile) — checked on every poll cycle
     * by the watcher thread; written by the shutdown hook from a different thread.
     */
    private volatile boolean running = true;

    /**
     * OS Concept: Resource Safety — AtomicReference enables a lock-free,
     * idempotent close.  {@code getAndSet(null)} in {@link #closeWatchService()}
     * guarantees the WatchService OS handle is released exactly once, even when
     * {@code stop()}, the {@code finally} block, and {@link #close()} race
     * concurrently from different threads.
     *
     * <p><b>BUG FIX (resource leak):</b> the previous {@code volatile} field
     * allowed two threads to both read the non-null reference and both call
     * {@code close()}.  The {@code AtomicReference} + {@code getAndSet(null)}
     * pattern eliminates that race entirely.</p>
     */
    private final AtomicReference<WatchService> watchServiceRef =
            new AtomicReference<>(null);

    // ── Schedulers ────────────────────────────────────────────────────────────

    private final ScheduledExecutorService eventStatsScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "event-stats-scheduler");
                t.setDaemon(true);
                return t;
            });

    private final ScheduledExecutorService reconcileScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "reconcile-scheduler");
                t.setDaemon(true);
                return t;
            });

    // ── Constructor ───────────────────────────────────────────────────────────

    public DirectoryWatcher(Path sourceDir,
                            Path destDir,
                            ThreadPoolManager poolManager,
                            FileFilter fileFilter,
                            ConfigLoader config,
                            SyncLogger logger,
                            SyncStats stats,
                            RetryManager retryManager,
                            StateRegistry registry,
                            SyncObserver observer) {
        this.sourceDir            = sourceDir;
        this.destDir              = destDir;
        this.poolManager          = poolManager;
        this.fileFilter           = fileFilter;
        this.logger               = logger;
        this.stats                = stats;
        this.retryManager         = retryManager;
        this.registry             = registry;
        this.observer             = observer;
        this.debounceMs           = config.getInt("debounce.ms", 500);
        this.reconcileIntervalMin = config.getInt("reconcile.interval.minutes", 15);
    }

    // ── Runnable ──────────────────────────────────────────────────────────────

    @Override
    public void run() {

        // Phase 1: create the OS handle.
        WatchService ws;
        try {
            ws = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            logger.log("ERROR", "Cannot create WatchService: " + e.getMessage());
            eventStatsScheduler.shutdown();
            reconcileScheduler.shutdown();
            return;
        }
        watchServiceRef.set(ws);

        // Phase 2: use the handle — outer finally always closes it via the ref.
        try {
            // Register source root and all existing subdirectories.
            registerDirectory(sourceDir);
            Files.walkFileTree(sourceDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                        throws IOException {
                    if (!dir.equals(sourceDir)) registerDirectory(dir);
                    return FileVisitResult.CONTINUE;
                }
            });

            logger.log("WATCHER",
                "Listening on: " + sourceDir.toAbsolutePath()
              + "  (debounce: " + debounceMs + "ms"
              + ", reconcile: every " + reconcileIntervalMin + "min"
              + ", recursive: yes)");

            // Phase 3: startup scan — sync initial state before watching events.
            performStartupScan();

            // Phase 4: start periodic schedulers.
            eventStatsScheduler.scheduleAtFixedRate(
                () -> logger.log("WATCHER",
                    "Total events detected so far: " + totalEventsDetected.get()),
                60, 60, TimeUnit.SECONDS);

            reconcileScheduler.scheduleAtFixedRate(
                this::reconcile,
                reconcileIntervalMin, reconcileIntervalMin, TimeUnit.MINUTES);

            // Phase 5: event loop.
            while (running) {
                WatchKey key;
                try {
                    WatchService current = watchServiceRef.get();
                    if (current == null) break;
                    key = current.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ClosedWatchServiceException e) {
                    break;
                }

                if (key == null) continue;

                Path watchedDir = watchKeyToPaths.get(key);
                if (watchedDir == null) {
                    logger.log("WATCHER",
                        "WARNING: Received event for unknown WatchKey — resetting.");
                    key.reset();
                    continue;
                }

                for (WatchEvent<?> event : key.pollEvents()) {
                    processEvent(event, watchedDir);
                }

                boolean valid = key.reset();
                if (!valid) {
                    watchKeyToPaths.remove(key);
                    logger.log("WATCHER", "Watch key invalidated for: " + watchedDir);
                    if (watchedDir.equals(sourceDir)) {
                        logger.log("ERROR",
                            "Source root directory was deleted — stopping watcher.");
                        break;
                    }
                }
            }

        } catch (IOException e) {
            logger.log("ERROR", "WatchService failed: " + e.getMessage());
        } finally {
            eventStatsScheduler.shutdown();
            reconcileScheduler.shutdown();
            closeWatchService();
            logger.log("WATCHER",
                "Watcher stopped. Total events: " + totalEventsDetected.get());
        }
    }

    // ── Startup scan ──────────────────────────────────────────────────────────

    /**
     * Walks the source tree and submits a copy task for each file that is
     * absent from the destination or differs in size / modification time.
     *
     * <p>OS Concept: Initial State Synchronisation — eliminates the window
     * between tool startup and first WatchService event during which the
     * destination could miss pre-existing or recently modified files.</p>
     *
     * <p>Symlinked files and filtered files are skipped, matching the same
     * rules applied in {@link #processEvent}.</p>
     */
    private void performStartupScan() {
        logger.log("WATCHER", "Starting initial startup scan…");
        int[] count = {0};

        try {
            Files.walkFileTree(sourceDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file))  return FileVisitResult.CONTINUE;
                    if (fileFilter.isIgnored(file))  return FileVisitResult.CONTINUE;
                    if (!isWithinSourceDir(file))    return FileVisitResult.CONTINUE;

                    Path rel  = sourceDir.relativize(file);
                    Path dest = destDir.resolve(rel);

                    boolean needsCopy = !Files.exists(dest);
                    if (!needsCopy) {
                        try {
                            long srcSize  = attrs.size();
                            long dstSize  = Files.size(dest);
                            long srcMtime = attrs.lastModifiedTime().toMillis();
                            long dstMtime = Files.getLastModifiedTime(dest).toMillis();
                            needsCopy = (srcSize != dstSize) || (srcMtime > dstMtime);
                        } catch (IOException e) {
                            needsCopy = true; // Cannot compare → assume stale
                        }
                    }

                    if (needsCopy) {
                        SyncTask task = new SyncTask(
                            sourceDir, destDir, rel, "CREATE",
                            poolManager, stats, logger, retryManager,
                            fileFilter, registry, observer);
                        poolManager.submitTask(task);
                        count[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    logger.log("WATCHER",
                        "Startup scan: cannot visit '" + file
                        + "': " + exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log("ERROR", "Startup scan failed: " + e.getMessage());
        }

        logger.log("WATCHER",
            "Startup scan complete: " + count[0] + " file(s) queued for sync.");
    }

    // ── Periodic reconciliation ───────────────────────────────────────────────

    /**
     * Detects and corrects drift between source and destination.
     *
     * <p>OS Concept: Anti-Entropy / fsck — WatchService events can be lost
     * under OVERFLOW, filesystem boundary crossings, or NFS hiccups.  This
     * scheduled walk finds:
     * <ul>
     *   <li>Files present in source but absent from dest → submit copy.</li>
     *   <li>Files present in both but with mismatched size or older dest
     *       mtime → submit copy.</li>
     *   <li>Files present in dest but absent from source → submit delete.</li>
     * </ul>
     * </p>
     */
    private void reconcile() {
        if (!running) return;
        logger.log("WATCHER", "Reconciliation: starting scan…");

        // Phase A: walk source tree
        Map<String, long[]> sourceFiles = new HashMap<>(); // rel → [mtime, size]
        try {
            Files.walkFileTree(sourceDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!Files.isSymbolicLink(file) && !fileFilter.isIgnored(file)
                            && isWithinSourceDir(file)) {
                        String rel = sourceDir.relativize(file).toString();
                        sourceFiles.put(rel, new long[]{
                            attrs.lastModifiedTime().toMillis(),
                            attrs.size()
                        });
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    logger.log("WATCHER",
                        "Reconcile: cannot read source file '" + file
                        + "': " + exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log("ERROR",
                "Reconciliation aborted (source scan failed): " + e.getMessage());
            return;
        }

        // Phase B: walk dest tree
        Set<String> destFiles = new HashSet<>();
        if (Files.exists(destDir)) {
            try {
                Files.walkFileTree(destDir, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        Path rel = destDir.relativize(file);
                        if (!isInternalDestinationFile(rel)) {
                            destFiles.add(rel.toString());
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                logger.log("ERROR",
                    "Reconciliation aborted (dest scan failed): " + e.getMessage());
                return;
            }
        }

        // Phase C: source → dest (missing or stale)
        int copyCount = 0;
        for (Map.Entry<String, long[]> entry : sourceFiles.entrySet()) {
            String relPath = entry.getKey();
            long[] srcMeta = entry.getValue(); // [mtime, size]

            boolean needsCopy = !destFiles.contains(relPath);
            if (!needsCopy) {
                Path destPath = destDir.resolve(relPath);
                try {
                    long dstSize  = Files.size(destPath);
                    long dstMtime = Files.getLastModifiedTime(destPath).toMillis();
                    needsCopy = (srcMeta[1] != dstSize) || (srcMeta[0] > dstMtime);
                } catch (IOException e) {
                    needsCopy = true;
                }
            }

            if (needsCopy) {
                SyncTask task = new SyncTask(
                    sourceDir, destDir, Paths.get(relPath), "MODIFY",
                    poolManager, stats, logger, retryManager,
                    fileFilter, registry, observer);
                poolManager.submitTask(task);
                copyCount++;
            }
        }

        // Phase D: dest → source (orphaned files in dest)
        int deleteCount = 0;
        for (String relPath : destFiles) {
            if (!sourceFiles.containsKey(relPath)) {
                SyncTask task = new SyncTask(
                    sourceDir, destDir, Paths.get(relPath), "DELETE",
                    poolManager, stats, logger, retryManager,
                    fileFilter, registry, observer);
                poolManager.submitTask(task);
                deleteCount++;
            }
        }

        logger.log("WATCHER",
            String.format(
                "Reconciliation complete: %d file(s) to copy, %d file(s) to delete.",
                copyCount, deleteCount));
    }

    private boolean isInternalDestinationFile(Path relativePath) {
        Path name = relativePath.getFileName();
        if (name == null) return false;
        String filename = name.toString();
        return STATE_JOURNAL_NAME.equals(filename)
            || STATE_JOURNAL_TMP_NAME.equals(filename)
            || filename.endsWith(".synctmp");
    }

    // ── Event processing ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void processEvent(WatchEvent<?> event, Path watchedDir) {
        WatchEvent.Kind<?> kind = event.kind();

        if (kind == OVERFLOW) {
            logger.log("WATCHER",
                "OVERFLOW event — some FS changes may have been missed."
                + " Reconciliation will correct any drift.");
            return;
        }

        WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
        Path              filename  = pathEvent.context();
        if (filename == null) return;

        Path fullPath    = watchedDir.resolve(filename);
        Path relToSource = sourceDir.relativize(fullPath);

        // SECURITY: prevent path traversal — verify the resolved path stays within sourceDir.
        if (!isWithinSourceDir(fullPath)) {
            logger.log("WATCHER",
                "SECURITY: Rejecting path outside source tree (traversal attempt?): "
                + fullPath);
            return;
        }

        if (Files.isDirectory(fullPath, LinkOption.NOFOLLOW_LINKS)) {
            if (kind == ENTRY_CREATE) {
                // SECURITY: never register a symlinked directory — it could
                // point outside sourceDir and allow the watcher to escape the sandbox.
                if (Files.isSymbolicLink(fullPath)) {
                    logger.log("WATCHER",
                        "SECURITY: Skipping symlinked directory: " + relToSource);
                    return;
                }
                try {
                    registerDirectory(fullPath);
                    logger.log("WATCHER",
                        "Registered new subdirectory: " + relToSource);
                    Files.walkFileTree(fullPath, new SimpleFileVisitor<Path>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir,
                                BasicFileAttributes attrs) throws IOException {
                            if (!dir.equals(fullPath)) {
                                registerDirectory(dir);
                                logger.log("WATCHER",
                                    "Registered nested subdirectory: "
                                    + sourceDir.relativize(dir));
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException e) {
                    logger.log("ERROR",
                        "Failed to register subdirectory '" + relToSource + "': "
                        + e.getMessage());
                }
            }
            return;
        }

        // SECURITY: for file events, check that symlinks don't escape sourceDir.
        if (Files.isSymbolicLink(fullPath)) {
            try {
                Path target = fullPath.toRealPath(); // resolves entire symlink chain
                Path root   = sourceDir.toRealPath();
                if (!target.startsWith(root)) {
                    logger.log("WATCHER",
                        "SECURITY: Skipping unsafe symlink '" + relToSource
                        + "' -> '" + target + "' (target outside source tree)");
                    return;
                }
            } catch (IOException e) {
                logger.log("WATCHER",
                    "SECURITY: Cannot resolve symlink '" + relToSource
                    + "' — skipping.");
                return;
            }
        }

        if (fileFilter.isIgnored(fullPath)) return;

        String key = relToSource.toString();
        long   now = System.currentTimeMillis();

        // Debounce: drop events within the debounce window.
        Long last = lastProcessed.get(key);
        if (last != null && (now - last) < debounceMs) return;
        lastProcessed.put(key, now);

        String eventType;
        if      (kind == ENTRY_CREATE) eventType = "CREATE";
        else if (kind == ENTRY_MODIFY) eventType = "MODIFY";
        else                           eventType = "DELETE";

        // ── Rename detection (best-effort) ────────────────────────────────────
        // OS Concept: Inode Relink — a UNIX rename(2) is a metadata-only
        // operation that moves a directory entry without copying file data.
        // When we detect a DELETE+CREATE pair within RENAME_WINDOW_MS *and*
        // the old destination still exists (i.e., the queued DELETE task has
        // not yet executed), we collapse the pair into a single in-destination
        // Files.move() — saving an entire source re-read + re-copy.
        if ("DELETE".equals(eventType)) {
            recentDeleteTimes.put(key, now);
        } else if ("CREATE".equals(eventType)) {
            String renameCandidate = null;
            for (Map.Entry<String, Long> del : recentDeleteTimes.entrySet()) {
                if (now - del.getValue() > RENAME_WINDOW_MS) {
                    recentDeleteTimes.remove(del.getKey());
                } else if (renameCandidate == null) {
                    renameCandidate = del.getKey();
                }
            }
            if (renameCandidate != null && tryOptimiseRename(renameCandidate, key)) {
                // Pair collapsed into a single in-destination move; the queued
                // DELETE task will short-circuit when it sees the file is gone.
                recentDeleteTimes.remove(renameCandidate);
                totalEventsDetected.incrementAndGet();
                return;
            }
        }

        totalEventsDetected.incrementAndGet();
        logger.log("WATCHER", "Detected " + eventType + ": " + key);

        SyncTask task = new SyncTask(
            sourceDir, destDir, relToSource, eventType,
            poolManager, stats, logger, retryManager, fileFilter, registry,
            observer);
        poolManager.submitTask(task);
    }

    // ── Rename optimisation ───────────────────────────────────────────────────

    /**
     * Attempts to collapse a detected DELETE→CREATE pair into a single
     * in-destination {@link Files#move} — i.e., a rename of the existing backup
     * rather than a delete-and-recopy.
     *
     * <p>OS Concept: Inode Relink — a UNIX {@code rename(2)} is a metadata-only
     * operation; collapsing the pair here means we never re-read the source
     * file or re-write the destination.</p>
     *
     * <p>Returns {@code true} if the destination was successfully renamed
     * (caller should suppress the CREATE task).  Returns {@code false} on any
     * failure — caller falls back to the standard delete + create path.</p>
     */
    private boolean tryOptimiseRename(String oldKey, String newKey) {
        Path oldDest = destDir.resolve(oldKey);
        Path newDest = destDir.resolve(newKey);
        Path source  = sourceDir.resolve(newKey);

        // Old destination must still exist — if the DELETE task already ran we
        // cannot rename it; fall through to a normal CREATE.
        if (!Files.exists(oldDest, LinkOption.NOFOLLOW_LINKS)) return false;

        // Cheap soundness check: source size should match old-dest size for a
        // pure rename.  A size mismatch means the file was also modified —
        // safer to do a real copy.
        try {
            if (Files.exists(source) && Files.size(source) != Files.size(oldDest)) {
                return false;
            }
        } catch (IOException ignore) {
            return false;
        }

        try {
            Files.createDirectories(newDest.getParent());
            try {
                Files.move(oldDest, newDest,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(oldDest, newDest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.log("WATCHER",
                "Rename optimisation failed (" + oldKey + " → " + newKey
                + "): " + e.getMessage() + " — falling back to copy.");
            return false;
        }

        // Update registry: remove old entry, refresh new entry from source mtime/size.
        registry.remove(oldKey);
        try {
            long mtime = Files.getLastModifiedTime(source).toMillis();
            long size  = Files.size(source);
            registry.update(newKey, mtime, size);
        } catch (IOException ignore) { /* registry will refresh on next event */ }

        stats.incrementRenamesOptimized();
        logger.log("WATCHER",
            "Rename optimised in-destination: '" + oldKey + "' → '" + newKey + "'");
        return true;
    }

    // ── Directory registration ────────────────────────────────────────────────

    /**
     * Registers {@code dir} with the WatchService.
     *
     * <p>SECURITY: symlinked directories are skipped to prevent the watcher
     * from escaping the source tree via a crafted symlink.</p>
     */
    private void registerDirectory(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir)) {
            logger.log("WATCHER",
                "SECURITY: Skipping registration of symlinked directory: " + dir);
            return;
        }

        WatchService current = watchServiceRef.get();
        if (current == null) {
            throw new IOException(
                "WatchService already closed — cannot register: " + dir);
        }

        try {
            WatchKey key = dir.register(current,
                ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
            watchKeyToPaths.put(key, dir);
        } catch (ClosedWatchServiceException e) {
            throw new IOException(
                "WatchService closed during directory registration", e);
        }
    }

    // ── Security helpers ──────────────────────────────────────────────────────

    /**
     * Returns {@code true} when {@code path} is within (or equal to)
     * {@code sourceDir} after normalizing both to absolute paths, preventing
     * {@code ..}-based path traversal attacks.
     *
     * <p>Uses {@code toAbsolutePath().normalize()} rather than
     * {@code toRealPath()} so it works for paths that do not yet exist on
     * disk (e.g. a CREATE event for a file not yet written).</p>
     */
    private boolean isWithinSourceDir(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path root       = sourceDir.toAbsolutePath().normalize();
        return normalized.startsWith(root);
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /** Called by the shutdown hook to break the event loop. */
    public void stop() {
        running = false;
        closeWatchService();
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Idempotent, thread-safe WatchService cleanup.
     *
     * <p>{@code AtomicReference.getAndSet(null)} ensures the WatchService is
     * closed exactly once even if {@code stop()}, the watcher thread's
     * {@code finally} block, and {@link #close()} race concurrently.</p>
     */
    private void closeWatchService() {
        WatchService ws = watchServiceRef.getAndSet(null);
        if (ws != null) {
            try { ws.close(); }
            catch (IOException ignored) { /* best-effort */ }
        }
    }
}
