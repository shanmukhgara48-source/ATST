package com.autosync;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SyncTask.java — A single unit of file-sync work: copy or delete one file.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Mutual Exclusion (Critical Section):</b>
 *       A per-file {@link ReentrantLock} serialises concurrent tasks for the
 *       same file while allowing tasks for different files to run in parallel.</li>
 *
 *   <li><b>Semaphore — I/O Concurrency Throttle (P/V operations):</b>
 *       Large-file copies acquire a semaphore permit (P) before starting and
 *       release it (V) on completion, limiting concurrent disk-intensive I/O.</li>
 *
 *   <li><b>Atomic Operations (lock-free retry counter):</b>
 *       {@link AtomicInteger#getAndIncrement()} is a single hardware CAS
 *       instruction — no mutex required for the retry counter.</li>
 *
 *   <li><b>Atomic I/O — Write-to-Temp-then-Rename (Journaling FS pattern):</b>
 *       ALL file copies write to a {@code .synctmp} file first, then perform
 *       an {@link StandardCopyOption#ATOMIC_MOVE} rename.  The destination is
 *       always either the previous complete file or the new complete file —
 *       never a partial write.  A JVM crash mid-copy leaves only the temp file
 *       incomplete; the real destination is untouched.</li>
 *
 *   <li><b>Error Classification (Retry Policy):</b>
 *       Every {@link IOException} is passed through
 *       {@link RetryManager#classifyError(Throwable)} before scheduling a
 *       retry.  Permanent errors ({@link java.nio.file.NoSuchFileException},
 *       {@link java.nio.file.AccessDeniedException}) are abandoned immediately.
 *       Disk-full errors activate a cooling-off pause in RetryManager.
 *       Only TRANSIENT errors follow the normal exponential-backoff path.</li>
 *
 *   <li><b>Disk-Full Pre-Check (Demand-Paging Analogue):</b>
 *       Before starting any copy, the task checks
 *       {@link RetryManager#isDiskFull()}.  If a disk-full pause is active
 *       (set by a previous ENOSPC event on any task), the copy is skipped and
 *       rescheduled for after the pause — preventing a stream of doomed writes
 *       that would each begin allocating space only to fail mid-transfer.</li>
 *
 *   <li><b>Idempotency (Crash-Safe Restartability):</b>
 *       The temp+rename copy pattern and StateRegistry mtime/size cache ensure
 *       re-running the same task after a crash never corrupts the destination.
 *       If the temp file already exists from a previous crashed attempt it is
 *       overwritten ({@code REPLACE_EXISTING}).</li>
 *
 *   <li><b>Content-Based Deduplication (Content-Addressable Storage):</b>
 *       Size comparison first (O(1)); SHA-256 only when sizes match.</li>
 *
 *   <li><b>Metadata Cache Fast Path ({@link StateRegistry}):</b>
 *       Registry hit on mtime+size skips the copy with zero I/O.</li>
 *
 *   <li><b>Zero-Copy I/O ({@link FileChannel#transferTo}):</b>
 *       Large files copied via {@code transferTo} — maps to {@code sendfile(2)}
 *       / {@code copy_file_range(2)} on Linux.</li>
 * </ol>
 */
public class SyncTask implements Runnable {

    // ── Constants ─────────────────────────────────────────────────────────────

    private static final int  BUFFER_SIZE             = 8 * 1024;
    private static final long PROGRESS_INTERVAL_BYTES = 10L * 1024 * 1024;
    private static final long STABILITY_POLL_MS       = 250L;
    private static final long STABILITY_TIMEOUT_MS    = 10_000L;

    /**
     * Suffix for in-progress temp files.
     *
     * <p>OS Concept: Atomic I/O / Journaling — the temp file is the "journal
     * entry"; the atomic rename is the "commit".  On JVM crash, only the
     * {@code .synctmp} file is incomplete; the real destination is untouched.</p>
     */
    private static final String TEMP_SUFFIX = ".synctmp";

    // ── Identity ──────────────────────────────────────────────────────────────

    private final Path   sourceDir;   // root of the source tree — for symlink validation
    private final Path   sourceFile;
    private final Path   destFile;
    private final String filename;
    private final String eventType;

    private boolean large;
    private long    fileSizeBytes;

    // OS Concept: Atomic Operations — lock-free retry counter
    private final AtomicInteger attempt = new AtomicInteger(0);

    // ── Dependencies ─────────────────────────────────────────────────────────

    private final ThreadPoolManager poolManager;
    private final SyncStats         stats;
    private final SyncLogger        logger;
    private final RetryManager      retryManager;
    private final FileFilter        fileFilter;
    private final StateRegistry     registry;

    /** Optional GUI observer — may be {@code null} in headless mode. */
    private final SyncObserver observer;

    // ── Constructor ───────────────────────────────────────────────────────────

    public SyncTask(Path sourceDir,
                    Path destDir,
                    Path relativePath,
                    String eventType,
                    ThreadPoolManager poolManager,
                    SyncStats stats,
                    SyncLogger logger,
                    RetryManager retryManager,
                    FileFilter fileFilter,
                    StateRegistry registry,
                    SyncObserver observer) {
        this.sourceDir    = sourceDir;
        this.filename     = relativePath.toString();
        this.sourceFile   = sourceDir.resolve(relativePath);
        this.destFile     = destDir.resolve(relativePath);
        this.eventType    = eventType;
        this.poolManager  = poolManager;
        this.stats        = stats;
        this.logger       = logger;
        this.retryManager = retryManager;
        this.fileFilter   = fileFilter;
        this.registry     = registry;
        this.observer     = observer;

        this.large = fileFilter.isLargeFile(sourceFile);

        long size = 0L;
        try {
            if (Files.exists(sourceFile)) size = Files.size(sourceFile);
        } catch (IOException ignored) { }
        this.fileSizeBytes = size;
    }

    // ── Runnable ──────────────────────────────────────────────────────────────

    @Override
    public void run() {
        String threadName = Thread.currentThread().getName();

        if (observer != null) observer.onTaskStarted(filename, eventType);

        ReentrantLock lock = poolManager.getFileLock(filename);
        lock.lock();

        long    bytesCopiedForObserver = 0L;
        boolean taskSucceeded          = false;
        boolean shouldReleaseFileLock   = false;

        try {
            if ("DELETE".equals(eventType)) {
                handleDelete(threadName);
                taskSucceeded = true;
                shouldReleaseFileLock = true;
            } else {
                bytesCopiedForObserver = handleCopy(threadName);
                taskSucceeded = true;
            }
        } catch (IOException e) {
            int currentAttempt = attempt.getAndIncrement();

            // OS Concept: Error Classification — determine retry policy before
            // deciding whether to re-queue.  Permanent errors are discarded;
            // disk-full errors trigger a system-wide write pause; transient
            // errors follow the standard exponential-backoff path.
            RetryManager.ErrorClass errorClass = RetryManager.classifyError(e);

            logger.log("ERROR",
                String.format(
                    "Operation failed for '%s' on attempt %d [%s]: %s",
                    filename, currentAttempt, errorClass.name(), e.getMessage()));

            retryManager.scheduleRetry(this, currentAttempt, errorClass);

        } finally {
            lock.unlock();
            if (shouldReleaseFileLock) {
                poolManager.releaseFileLock(filename);
            }

            if (observer != null) {
                observer.onTaskComplete(filename, taskSucceeded,
                    bytesCopiedForObserver);
            }
        }
    }

    // ── Copy ──────────────────────────────────────────────────────────────────

    private long handleCopy(String threadName) throws IOException {
        if (!Files.exists(sourceFile)) {
            logger.log("WATCHER",
                "Source file gone before copy: '" + filename + "' — skipping.");
            return 0L;
        }
        if (Files.isDirectory(sourceFile)) return 0L;

        // OS Concept: Fault Injection (Chaos Engineering) — when --chaos is
        // active, randomly throw a synthetic IOException so the retry path is
        // exercised on demand.  No-op when chaos mode is disabled.
        ChaosMonkey.maybeFail(filename);

        // SECURITY: reject symlinks that escape the source tree.
        validateSymlinkSafety(sourceFile, sourceDir);
        waitForStableSourceFile();
        this.large = fileFilter.isLargeFile(sourceFile);
        this.fileSizeBytes = Files.size(sourceFile);

        // OS Concept: Disk-Full Pre-Check — if a previous ENOSPC event has set
        // the disk-full pause flag, skip this write attempt entirely and
        // re-schedule for after the pause expires.  This prevents a sequence of
        // doomed partial writes that each allocate temp-file space before failing.
        if (retryManager.isDiskFull()) {
            throw new IOException(
                "Disk-full pause active — deferring copy for: " + filename);
        }

        // OS Concept: Metadata Cache Fast Path (StateRegistry)
        if (Files.exists(destFile)) {
            try {
                long mtime = Files.getLastModifiedTime(sourceFile).toMillis();
                long fsize = Files.size(sourceFile);
                if (registry.isUnchanged(filename, mtime, fsize)) {
                    logger.log("SKIP", "Registry hit (mtime+size unchanged): " + filename);
                    stats.incrementRegistryHits();
                    retryManager.markSuccess(filename);
                    return 0L;
                }
            } catch (IOException ignored) { }
        }

        // OS Concept: Content-Based Deduplication (SHA-256 only when sizes match)
        if ("MODIFY".equals(eventType) && Files.exists(destFile)) {
            try {
                if (Files.size(sourceFile) == Files.size(destFile)) {
                    String srcHash = calculateChecksum(sourceFile);
                    String dstHash = calculateChecksum(destFile);
                    if (srcHash.equals(dstHash)) {
                        logger.log("SKIP", "Identical content (SHA-256 match): " + filename);
                        stats.incrementFilesSkipped();
                        retryManager.markSuccess(filename);
                        return 0L;
                    }
                }
            } catch (IOException e) {
                logger.log("COPY",
                    "Checksum unavailable for '" + filename + "'; copying anyway.");
            }
        }

        // OS Concept: Read-Only Mount (mount -o ro) — when --dry-run is active,
        // every preceding step ran (filtering, debounce, registry, SHA-256) so
        // we can accurately predict what *would* happen, but we stop here
        // before any write syscall is issued.
        if (DryRunMode.isEnabled()) {
            long size = Files.size(sourceFile);
            logger.log("DRY-RUN",
                String.format("WOULD COPY: %s → %s  (%s)",
                    filename, destFile, SyncStats.formatBytes(size)));
            return 0L;
        }

        logger.log("COPY", "Copying: " + filename + " (" + threadName + ")");

        long startNs = System.nanoTime();
        Files.createDirectories(destFile.getParent());

        long bytesCopied;
        if (large) {
            Semaphore ioSemaphore = poolManager.getLargeFileIoSemaphore();
            try {
                ioSemaphore.acquire(); // P — throttle concurrent large-file I/O
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(
                    "Interrupted while waiting for I/O semaphore: " + filename, e);
            }
            try {
                bytesCopied = copyBuffered(threadName);
            } finally {
                ioSemaphore.release(); // V — release permit
            }
        } else {
            bytesCopied = copyAtomic();
        }

        long finalSourceSize = Files.size(sourceFile);
        long finalDestSize = Files.size(destFile);
        if (finalDestSize != finalSourceSize) {
            registry.remove(filename);
            throw new IOException(String.format(
                "Source changed during copy for '%s' (source=%d bytes, dest=%d bytes); retrying.",
                filename, finalSourceSize, finalDestSize));
        }

        double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;

        stats.addBytesTransferred(bytesCopied);
        if ("CREATE".equals(eventType)) {
            stats.incrementFilesCreated();
        } else {
            stats.incrementFilesModified();
        }
        retryManager.markSuccess(filename);

        try {
            long mtime = Files.getLastModifiedTime(sourceFile).toMillis();
            long fsize = Files.size(sourceFile);
            registry.update(filename, mtime, fsize);
        } catch (IOException ignored) { }

        logger.log("DONE",
            String.format("Copied: %s in %.2fs (%s) [%s]",
                filename, elapsedSec, threadName,
                SyncStats.formatBytes(bytesCopied)));
        return bytesCopied;
    }

    private void waitForStableSourceFile() throws IOException {
        long deadline = System.currentTimeMillis() + STABILITY_TIMEOUT_MS;
        long previousSize = -1L;
        long previousMtime = -1L;

        while (true) {
            long currentSize = Files.size(sourceFile);
            long currentMtime = Files.getLastModifiedTime(sourceFile).toMillis();

            if (currentSize == previousSize && currentMtime == previousMtime) {
                return;
            }

            if (System.currentTimeMillis() >= deadline) {
                logger.log("WATCHER",
                    "Source file still changing after stability wait; copying latest snapshot: "
                    + filename);
                return;
            }

            previousSize = currentSize;
            previousMtime = currentMtime;

            try {
                Thread.sleep(STABILITY_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(
                    "Interrupted while waiting for source file to settle: " + filename, e);
            }
        }
    }

    /**
     * Small-file atomic copy: write to temp file then rename.
     *
     * <p>OS Concept: Atomic I/O — temp file is the journal entry; atomic rename
     * is the commit.  A JVM crash between the two leaves only the temp file
     * incomplete; the real destination is untouched.  {@code NOFOLLOW_LINKS}
     * on the source prevents following a symlink to an out-of-tree file.</p>
     */
    private long copyAtomic() throws IOException {
        Path tempFile = destFile.resolveSibling(destFile.getFileName() + TEMP_SUFFIX);
        try {
            Files.copy(sourceFile, tempFile,
                StandardCopyOption.REPLACE_EXISTING,
                LinkOption.NOFOLLOW_LINKS);
            atomicMoveOrReplace(tempFile, destFile);
        } catch (IOException e) {
            deleteSilently(tempFile);
            throw e;
        }
        return Files.exists(destFile) ? Files.size(destFile) : 0L;
    }

    /**
     * Large-file zero-copy transfer via {@link FileChannel#transferTo}.
     *
     * <h4>OS Concept: Zero-Copy I/O (sendfile / copy_file_range)</h4>
     * <h4>OS Concept: Atomic I/O — Write-Ahead Log / Journaling Strategy</h4>
     *
     * <p>The transfer writes entirely to a {@code .synctmp} temp file.  Only
     * after a complete transfer does the atomic rename commit the result.
     * On partial transfer (detected by {@code written < totalSize}), the temp
     * file is deleted and an IOException is thrown — triggering the retry path
     * rather than leaving a truncated destination.</p>
     */
    private long copyBuffered(String threadName) throws IOException {
        long totalSize = Files.size(sourceFile);
        long written   = 0L;
        long nextLogAt = PROGRESS_INTERVAL_BYTES;

        Path tempFile = destFile.resolveSibling(destFile.getFileName() + TEMP_SUFFIX);

        try (FileChannel src = FileChannel.open(sourceFile, StandardOpenOption.READ);
             FileChannel dst = FileChannel.open(tempFile,
                     StandardOpenOption.CREATE,
                     StandardOpenOption.TRUNCATE_EXISTING,
                     StandardOpenOption.WRITE)) {

            while (written < totalSize) {
                long n = src.transferTo(written, totalSize - written, dst);
                if (n <= 0L) break;

                written += n;

                stats.updateLargeFileProgress(filename, written, totalSize);
                if (observer != null) observer.onBytesMoved(filename, written, totalSize);

                if (written >= nextLogAt) {
                    int pct = totalSize > 0
                            ? (int)(written * 100L / totalSize) : 0;
                    logger.log("COPY",
                        String.format("progress: %s / %s (%d%%) (%s)",
                            SyncStats.formatBytes(written),
                            SyncStats.formatBytes(totalSize),
                            pct, threadName));
                    nextLogAt += PROGRESS_INTERVAL_BYTES;
                }
            }

        } catch (IOException e) {
            stats.clearLargeFileProgress(filename);
            deleteSilently(tempFile);
            throw e;
        }

        if (written < totalSize) {
            deleteSilently(tempFile);
            throw new IOException(String.format(
                "Partial transfer: wrote %d of %d bytes for '%s' — discarding.",
                written, totalSize, filename));
        }

        stats.clearLargeFileProgress(filename);
        atomicMoveOrReplace(tempFile, destFile);
        return written;
    }

    /**
     * Attempts {@link StandardCopyOption#ATOMIC_MOVE}; falls back to
     * {@link StandardCopyOption#REPLACE_EXISTING} on cross-device moves.
     *
     * <p>OS Concept: {@code rename(2)} is atomic on POSIX — the directory entry
     * transitions in one syscall with no observable intermediate state.</p>
     */
    private static void atomicMoveOrReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // Cross-device move: ATOMIC_MOVE is not supported.
            // Fall back to REPLACE_EXISTING (copy+delete under the hood).
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteSilently(Path path) {
        try { Files.deleteIfExists(path); }
        catch (IOException ignored) { }
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    private void handleDelete(String threadName) throws IOException {
        if (!Files.exists(destFile)) {
            logger.log("WATCHER",
                "Delete event for '" + filename
                + "' but not found in dest — skipping.");
            return;
        }

        if (DryRunMode.isEnabled()) {
            logger.log("DRY-RUN", "WOULD DELETE: " + destFile);
            return;
        }

        logger.log("DELETE", "Removing: " + filename + " (" + threadName + ")");

        try {
            deletePath(destFile);
            stats.incrementFilesDeleted();
            retryManager.markSuccess(filename);
            registry.remove(filename);
            logger.log("DONE", "Deleted: " + filename + " from destination");
        } catch (IOException e) {
            logger.log("ERROR",
                "Failed to delete '" + filename + "': " + e.getMessage());
            throw e;
        }
    }

    private static void deletePath(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(
                        Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(
                        Path dir, IOException exc) throws IOException {
                    if (exc != null) throw exc;
                    Files.deleteIfExists(dir);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            return;
        }

        try {
            Files.deleteIfExists(path);
        } catch (DirectoryNotEmptyException e) {
            deletePath(path);
        }
    }

    // ── Security helpers ──────────────────────────────────────────────────────

    /**
     * Throws {@link IOException} if {@code file} is a symbolic link whose
     * resolved target escapes {@code rootDir}.
     *
     * <p>SECURITY: prevents a crafted symlink from causing the tool to read
     * and replicate arbitrary files outside the watched directory.</p>
     */
    private static void validateSymlinkSafety(Path file, Path rootDir) throws IOException {
        if (!Files.isSymbolicLink(file)) return;

        Path target;
        try {
            target = file.toRealPath(); // resolves entire symlink chain
        } catch (IOException e) {
            throw new IOException(
                "Cannot resolve symlink '" + file + "' — refusing to copy.", e);
        }

        Path root;
        try {
            root = rootDir.toRealPath();
        } catch (IOException e) {
            throw new IOException(
                "Cannot resolve source root '" + rootDir + "' — refusing to copy.", e);
        }

        if (!target.startsWith(root)) {
            throw new IOException(
                "SECURITY: Unsafe symlink '" + file + "' resolves to '"
                + target + "' which is outside source root '" + root + "'");
        }
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    public String  getFilename()      { return filename;      }
    public String  getEventType()     { return eventType;     }
    public boolean isLarge()          { return large;         }
    public long    getFileSizeBytes() { return fileSizeBytes; }
    public int     getAttempt()       { return attempt.get(); }

    // ── Checksum ──────────────────────────────────────────────────────────────

    /**
     * Computes the SHA-256 digest of {@code file} using a buffered stream.
     *
     * <h4>OS Concept: Content-Addressable Storage (CAS)</h4>
     */
    private static String calculateChecksum(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
        try (InputStream in =
                new BufferedInputStream(Files.newInputStream(file), BUFFER_SIZE)) {
            byte[] buf = new byte[BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        byte[] raw = digest.digest();
        StringBuilder hex = new StringBuilder(raw.length * 2);
        for (byte b : raw) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
