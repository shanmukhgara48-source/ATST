package com.autosync;

/**
 * SyncObserver.java — Observer interface for real-time GUI feedback.
 *
 * <p>Any class that wants to receive live updates from {@link SyncTask}
 * implements this interface. The {@link SyncDashboard} is the primary
 * implementation, but you can also create a test stub or a second
 * observer that writes to a different output target.</p>
 *
 * <h3>Design Pattern</h3>
 * <p>This is the standard Gang-of-Four <b>Observer</b> pattern.
 * {@link SyncTask} is the "Subject" (it produces events); anything that
 * implements {@code SyncObserver} is a "Concrete Observer" (it reacts to them).
 * Decoupling them through this interface means {@link SyncTask} has zero
 * dependency on Swing — it only knows about this three-method contract.</p>
 *
 * <h3>Thread Safety Contract</h3>
 * <p>All three methods are called from worker threads inside the
 * {@link ThreadPoolManager} executor — <strong>not</strong> on the Swing
 * Event Dispatch Thread (EDT). Every implementation <em>must</em> marshal
 * UI updates onto the EDT via {@code SwingUtilities.invokeLater()}.
 * {@link SyncDashboard} handles this internally, so callers of these methods
 * need not think about it.</p>
 */
public interface SyncObserver {

    /**
     * Called when a worker thread begins copying or deleting a file.
     *
     * @param filename the relative path of the file being processed
     *                 (e.g., {@code "subdir/report.pdf"})
     * @param eventType the operation type: {@code "CREATE"}, {@code "MODIFY"},
     *                  or {@code "DELETE"}
     */
    void onTaskStarted(String filename, String eventType);

    /**
     * Called periodically during a large-file transfer as bytes are written.
     *
     * <p>For small files this method is never called — the transfer finishes
     * before a progress update is meaningful. For large files it is called
     * after every {@code PROGRESS_INTERVAL_BYTES} (10 MB by default) are
     * written to the temp file.</p>
     *
     * @param filename the relative path of the file in progress
     * @param current  bytes written to the temp file so far
     * @param total    total file size in bytes
     */
    void onBytesMoved(String filename, long current, long total);

    /**
     * Called when a task finishes — either successfully copied/deleted,
     * or permanently failed (all retries exhausted).
     *
     * @param filename  the relative path of the file
     * @param success   {@code true} if the operation completed successfully,
     *                  {@code false} if it was abandoned after max retries
     * @param bytesMoved bytes transferred (0 for deletes or failures)
     */
    void onTaskComplete(String filename, boolean success, long bytesMoved);
}
