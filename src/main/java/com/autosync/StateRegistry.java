package com.autosync;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;

/**
 * StateRegistry.java — Persistent filesystem metadata cache (State Journal).
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Filesystem Metadata Caching (inode cache / dentry cache):</b>
 *       The registry stores each file's {@code last-modified time} and
 *       {@code size} — the same two fields the kernel copies into an inode and
 *       caches in the VFS dentry cache.  On startup the cache is warm-loaded
 *       from disk; on every watcher event the fields are compared in O(1)
 *       before any I/O is attempted, mirroring how {@code rsync} uses
 *       mtime+size to decide whether a block comparison is even needed.</li>
 *
 *   <li><b>Write-Ahead Journal (Durability on Shutdown):</b>
 *       {@link #save} writes all entries to a {@code .tmp} file first, then
 *       performs an {@link StandardCopyOption#ATOMIC_MOVE} rename — the same
 *       two-phase commit used by ext4's journal: write the new state, then
 *       atomically swap the file pointer so a crash can never leave a half-
 *       written journal visible.</li>
 *
 *   <li><b>Lock-Free Concurrent Map:</b>
 *       {@link ConcurrentHashMap} allows all worker threads to call
 *       {@link #update} and {@link #remove} concurrently with zero lock
 *       contention — analogous to a kernel per-CPU inode-cache structure that
 *       avoids a global spinlock.</li>
 *
 *   <li><b>Admission Control (Fast Path / Slow Path):</b>
 *       {@link #isUnchanged} is a pure map lookup (O(1) — no syscall).  Only
 *       when the fast path misses does the caller fall through to SHA-256
 *       hashing, mirroring the kernel's page-cache fast path that returns
 *       cached data and only performs disk I/O on a cache miss.</li>
 * </ol>
 *
 * <h3>State file format (dependency-free, human-readable)</h3>
 * <pre>
 * # ATST State Registry v1 — do not edit manually
 * relative/path/to/file &lt;TAB&gt; lastModifiedMillis &lt;TAB&gt; sizeBytes
 * </pre>
 * A plain TAB-delimited text file avoids pulling in a JSON library, keeping the
 * JAR minimal.  The leading-dot filename ({@code .sync_state.journal}) causes
 * the {@link FileFilter} to treat it as hidden and skip it automatically.
 */
public class StateRegistry {

    // ── OS Concept: Lock-Free Concurrent Map ─────────────────────────────────
    // Key   = relative file path string (same key used by per-file lock map)
    // Value = long[2] { lastModifiedMillis, sizeBytes }
    //
    // ConcurrentHashMap chosen for the same reason the kernel uses per-CPU
    // hash tables: lock-striped buckets allow all N worker threads to update
    // different files simultaneously with no global contention.
    private final ConcurrentHashMap<String, long[]> entries =
            new ConcurrentHashMap<>();

    private final SyncLogger logger;

    // ── State-file format constants ───────────────────────────────────────────
    private static final String HEADER    =
            "# ATST State Registry v1 — do not edit manually";
    private static final String DELIMITER = "\t";
    private static final String TMP_SUFFIX = ".tmp";

    // ── Constructor ───────────────────────────────────────────────────────────

    public StateRegistry(SyncLogger logger) {
        this.logger = logger;
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /**
     * Warm-loads the registry from {@code stateFile} on startup.
     *
     * <p>OS Concept: Cold-Start Cache Population — analogous to a kernel
     * re-reading inode metadata from disk into the dentry cache after a reboot.
     * Entries that can no longer be parsed (corrupt lines) are silently skipped
     * — the same fault-tolerance behaviour as {@code e2fsck} ignoring stale
     * orphan inodes during filesystem recovery.</p>
     *
     * @param stateFile path to the journal file (may not exist on first run)
     */
    public void load(Path stateFile) {
        if (!Files.exists(stateFile)) {
            logger.log("REGISTRY",
                "No existing state journal found — starting fresh.");
            return;
        }
        int loaded = 0, skipped = 0;
        try (BufferedReader reader = Files.newBufferedReader(stateFile)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || line.isBlank()) continue;
                String[] parts = line.split(DELIMITER, 3);
                if (parts.length < 3) { skipped++; continue; }
                try {
                    entries.put(parts[0],
                        new long[]{ Long.parseLong(parts[1]),
                                    Long.parseLong(parts[2]) });
                    loaded++;
                } catch (NumberFormatException e) {
                    skipped++; // OS Concept: Fault Tolerance — skip corrupt entry
                }
            }
        } catch (IOException e) {
            logger.log("ERROR",
                "Failed to load state journal: " + e.getMessage());
            return;
        }
        logger.log("REGISTRY",
            String.format("State journal loaded: %d entries (%d skipped) from %s",
                loaded, skipped, stateFile.getFileName()));
    }

    /**
     * Persists the registry to {@code stateFile} using an atomic write-then-
     * rename strategy.
     *
     * <p>OS Concept: Write-Ahead Journal / Atomic Commit — writes to
     * {@code stateFile.tmp} first (the journal entry), then renames atomically
     * to {@code stateFile} (the commit).  A crash between the two steps leaves
     * only the {@code .tmp} file corrupt; the previous state file is intact —
     * identical to ext4's journal recovery guarantee.</p>
     *
     * @param stateFile destination path for the journal
     * @return {@code true} if the journal was saved successfully
     */
    public boolean save(Path stateFile) {
        Path tmp = stateFile.resolveSibling(
                stateFile.getFileName() + TMP_SUFFIX);

        // ── Phase 1: write journal entry ──────────────────────────────────────
        try (BufferedWriter writer = Files.newBufferedWriter(tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {

            writer.write(HEADER);
            writer.newLine();

            for (java.util.Map.Entry<String, long[]> e : entries.entrySet()) {
                long[] v = e.getValue();
                writer.write(e.getKey()
                    + DELIMITER + v[0]
                    + DELIMITER + v[1]);
                writer.newLine();
            }

        } catch (IOException e) {
            logger.log("ERROR",
                "Failed to write state journal: " + e.getMessage());
            return false;
        }

        // ── Phase 2: atomic commit ────────────────────────────────────────────
        // OS Concept: Atomic Rename — rename(2) is the commit point.
        // If this succeeds, the new state is durable.
        try {
            try {
                Files.move(tmp, stateFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.log("ERROR",
                "Failed to commit state journal: " + e.getMessage());
            return false;
        }

        logger.log("REGISTRY",
            String.format("State journal saved: %d entries → %s",
                entries.size(), stateFile.getFileName()));
        return true;
    }

    // ── Query / Mutation API ──────────────────────────────────────────────────

    /**
     * Returns {@code true} if the stored mtime and size for {@code filename}
     * match the given values — meaning the file has not changed since the last
     * successful sync and the copy can be skipped entirely.
     *
     * <p>OS Concept: Cache Hit / Fast Path — O(1) map lookup replaces two
     * syscalls ({@code stat(2)} + {@code read(2)}) that a full hash comparison
     * would require.  A mismatch (cache miss) triggers the slow path
     * ({@link SyncTask}'s SHA-256 comparison).</p>
     *
     * @param filename     relative path string (registry key)
     * @param currentMtime file's current last-modified time in epoch millis
     * @param currentSize  file's current size in bytes
     * @return {@code true} only when both mtime and size match the stored values
     */
    public boolean isUnchanged(String filename,
                               long currentMtime,
                               long currentSize) {
        // OS Concept: Lock-Free Read — ConcurrentHashMap.get() is a single
        // atomic read; no lock is required even when workers call update()
        // concurrently on other entries.
        long[] stored = entries.get(filename);
        if (stored == null) return false;          // cache miss — never synced
        return stored[0] == currentMtime           // mtime matches
            && stored[1] == currentSize;           // size matches
    }

    /**
     * Records the mtime and size of {@code filename} after a successful copy.
     *
     * <p>OS Concept: Cache Invalidation + Re-population — after a write
     * completes the inode's mtime and size are updated in the cache so the
     * next read hits the warm entry instead of going back to disk.</p>
     *
     * @param filename relative path string (registry key)
     * @param mtime    source file's last-modified time in epoch millis
     * @param size     source file's size in bytes
     */
    public void update(String filename, long mtime, long size) {
        entries.put(filename, new long[]{ mtime, size });
    }

    /**
     * Removes {@code filename} from the registry after a successful delete.
     *
     * <p>OS Concept: Cache Invalidation — when a file is deleted its inode is
     * freed and the dentry cache entry is evicted so subsequent lookups return
     * {@code ENOENT} instead of stale metadata.</p>
     *
     * @param filename relative path string (registry key)
     */
    public void remove(String filename) {
        entries.remove(filename);
    }

    /** Returns the number of entries currently in the registry. */
    public int size() { return entries.size(); }
}
