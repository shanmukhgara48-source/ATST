package com.autosync;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;
import javax.swing.SwingUtilities;

/**
 * Main.java — Application entry point and dependency-wiring root.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>System Boot / Init Process:</b> Components are started in strict
 *       dependency order (config → logger → stats → filter → pool → retry →
 *       watcher), mirroring how a UNIX init system (systemd/SysVinit) brings
 *       up services in topological order before the first user process runs.</li>
 *
 *   <li><b>Kernel Thread / Long-Lived Monitor Thread:</b> The
 *       "directory-watcher" thread is a long-lived daemon-equivalent whose sole
 *       job is to relay kernel file-system events — analogous to a kernel
 *       kthread (e.g., {@code kworker}) that spins waiting for hardware
 *       interrupts and delegates work to a thread pool.</li>
 *
 *   <li><b>Signal Handler (SIGTERM / SIGINT — Graceful Shutdown):</b> The JVM
 *       shutdown hook is the Java equivalent of installing a POSIX signal
 *       handler via {@code sigaction(2)}.  When the OS delivers SIGTERM
 *       (kill) or SIGINT (Ctrl+C), the hook runs on a dedicated JVM thread and
 *       tears down components in reverse-startup order — the same discipline a
 *       well-written daemon follows before exiting.</li>
 *
 *   <li><b>Process Join / Wait-for-Child:</b> {@code watcherThread.join()}
 *       blocks the main thread until the watcher exits, mirroring the
 *       {@code waitpid(2)} syscall a parent process uses to wait for a child
 *       to terminate before cleaning up.</li>
 * </ol>
 *
 * <h3>Startup sequence (order matters — each component depends on the previous)</h3>
 * <ol>
 *   <li>{@link ConfigLoader}      — read config; no threads started yet</li>
 *   <li>{@link SyncLogger}        — start async logger thread</li>
 *   <li>{@link SyncStats}         — start stats-scheduler thread</li>
 *   <li>{@link FileFilter}        — pure utility; no threads</li>
 *   <li>{@link ThreadPoolManager} — start worker pool + I/O semaphore</li>
 *   <li>{@link RetryManager}      — start retry-scheduler thread</li>
 *   <li>Paths resolved &amp; destination created</li>
 *   <li>{@link DirectoryWatcher}  — created but not yet started</li>
 *   <li>JVM shutdown hook         — registered before watcher starts</li>
 *   <li>Watcher thread            — starts last; triggers all sync work</li>
 * </ol>
 */
public class Main {

    public static void main(String[] args) {
        printBanner();
        validateArgs(args);

        // ── OS Concept: System Boot — Init Phase ──────────────────────────────
        // Components boot in dependency order; no thread except the logger
        // thread starts until all read-only state is fully initialised.

        // 1. Configuration (immutable after this point — safe for all threads)
        ConfigLoader config = new ConfigLoader();

        // 2. Async logger — must start before any component that logs
        SyncLogger logger = new SyncLogger();
        logger.log("CONFIG", config.summary());

        // 3. Statistics accumulator + periodic dashboard scheduler
        SyncStats stats = new SyncStats(logger, config);

        // 3a. State Registry — persistent mtime+size cache (warm-loaded below,
        //     after source/dest paths are resolved)
        // OS Concept: Filesystem Metadata Cache — survives restarts so the tool
        //     never re-copies files whose content hasn't changed since last run.
        StateRegistry registry = new StateRegistry(logger);

        // 4. File-exclusion rules (stateless, thread-safe)
        FileFilter fileFilter = new FileFilter(config, logger);

        // 5. Thread pool + priority scheduler + I/O semaphore
        //    OS Concept: Thread Pool — caps active OS threads to prevent
        //    resource exhaustion (analogous to ulimit -u on Linux)
        ThreadPoolManager poolManager = new ThreadPoolManager(config, stats, logger);

        // 6. Retry scheduler (exponential back-off)
        RetryManager retryManager = new RetryManager(config, poolManager, stats, logger);

        // ── Resolve and validate source / destination paths ───────────────────
        Path sourcePath = resolveSource(args, logger);
        Path destPath   = resolveDest(args, logger);

        // ── Load state journal (now that destPath is known) ───────────────────
        // Journal lives in the destination dir so the source tree is untouched.
        // The leading dot makes it invisible to FileFilter's hidden-file rule.
        Path stateFile = destPath.resolve(".sync_state.journal");
        registry.load(stateFile);

        // Auto-create destination if absent
        if (!Files.exists(destPath)) {
            try {
                Files.createDirectories(destPath);
                logger.log("INFO",
                    "Created destination directory: " + destPath.toAbsolutePath());
            } catch (Exception e) {
                logger.log("ERROR",
                    "Cannot create destination directory: " + e.getMessage());
                logger.shutdown();
                System.exit(1);
            }
        }

        // 7. Swing GUI Dashboard — launched on the Event Dispatch Thread (EDT).
        //    SwingUtilities.invokeAndWait blocks until the window is fully built
        //    before we proceed, guaranteeing the observer reference is non-null
        //    when the first file event arrives.
        //    Pass `null` instead of `dashboard` below to run fully headless.
        SyncDashboard[] dashboardHolder = new SyncDashboard[1]; // array trick: lambda needs effectively-final ref
        try {
            SwingUtilities.invokeAndWait(() -> {
                dashboardHolder[0] = new SyncDashboard();
            });
        } catch (Exception e) {
            logger.log("WARN", "Could not launch GUI dashboard: " + e.getMessage()
                + " — running headless.");
        }
        SyncObserver observer = dashboardHolder[0]; // null if GUI failed to start
        if (observer != null) stats.setGuiMode(true); // suppress ANSI dashboard when GUI is active
        if (dashboardHolder[0] != null) dashboardHolder[0].setWatchedPaths(sourcePath, destPath);

        // 8. Directory watcher (constructed but not yet running)
        DirectoryWatcher watcher = new DirectoryWatcher(
            sourcePath, destPath, poolManager, fileFilter,
            config, logger, stats, retryManager, registry,
            observer); // null = headless; SyncDashboard instance = GUI mode

        // ── OS Concept: Signal Handler (SIGTERM / SIGINT) ─────────────────────
        // The JVM invokes this hook on a new thread when it receives SIGTERM
        // (System.exit, kill) or SIGINT (Ctrl+C).  Components are stopped in
        // the REVERSE of their startup order so that each component's
        // dependencies are still alive when it tries to use them during shutdown.
        //
        // Shutdown sequence:
        //   (a) watcher.stop()         — stop queuing new events
        //   (b) poolManager.shutdown() — drain in-flight copy/delete tasks
        //   (c) retryManager.shutdown()— cancel pending retry timers
        //   (d) stats.shutdown()       — stop periodic dashboard
        //   (e) stats.printDashboard() — final stats snapshot before logger dies
        //   (f) logger.shutdown()      — flush log queue + close file — LAST
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.log("INFO", "Shutdown signal received — draining components…");

            // (a) OS Concept: Signal Handler — stop new events from entering the queue
            watcher.stop();

            // (b) OS Concept: SIGTERM → SIGKILL pattern — wait for workers,
            //     then force-kill stragglers
            poolManager.shutdown();

            // (c) Cancel scheduled retry futures
            retryManager.shutdown();

            // (d) Stop the periodic stats printer
            stats.shutdown();

            // (e) Persist state journal — must happen after pool drains so all
            //     registry.update() calls from worker threads have completed.
            // OS Concept: Write-Ahead Journal Commit — the journal is flushed to
            //     disk atomically (write-then-rename) so a crash here cannot
            //     corrupt the previous on-disk state.
            boolean journalSaved = registry.save(stateFile);

            // (f) Final stats — must happen before logger shuts down
            logger.log("INFO",
                "─── Final statistics ───────────────────────────────");
            stats.printDashboard();
            logger.log("INFO", stats.getSummary());

            // Graceful exit confirmation (visible on the terminal)
            System.out.println();
            if (journalSaved) {
                System.out.println("  \u2714 State Journal saved \u2192 " + stateFile);
                System.out.println("    Next run will skip unchanged files instantly.");
            } else {
                System.out.println("  \u2716 State Journal FAILED to save.");
                System.out.println("    Next run will start fresh (no registry hits).");
            }
            System.out.println();

            // (g) OS Concept: Ordered Resource Release — logger is the very
            //     last component to shut down so no log message is lost
            logger.shutdown();

        }, "shutdown-hook")); // named thread — visible in thread dumps

        // ── OS Concept: Kernel Thread — long-lived filesystem monitor ─────────
        // setDaemon(false) tells the JVM it MUST wait for this thread before
        // exiting — equivalent to a kernel kthread that keeps the kernel alive.
        Thread watcherThread = new Thread(watcher, "directory-watcher");
        watcherThread.setDaemon(false);
        watcherThread.start();

        // Print runtime info
        System.out.println();
        logger.log("INFO", "Monitoring  : " + sourcePath.toAbsolutePath());
        logger.log("INFO", "Syncing to  : " + destPath.toAbsolutePath());
        logger.log("INFO",
            "Workers     : " + config.getInt("thread.pool.size", 4) + " threads");
        logger.log("INFO", "Press Ctrl+C to stop.");
        System.out.println();

        // OS Concept: Process Join (waitpid analogue) — block the main thread
        // until the watcher thread exits.  The shutdown hook (above) sets the
        // volatile 'running' flag to false, causing the watcher's poll loop to
        // break, which unblocks this join.
        try {
            watcherThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Path resolution ───────────────────────────────────────────────────────

    private static void validateArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--source".equals(arg) || "--dest".equals(arg)
                    || "--chaos-rate".equals(arg)) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    System.err.println("Missing value for " + arg);
                    printUsageAndExit();
                }
                i++;
                continue;
            }
            if ("--chaos".equals(arg) || "--dry-run".equals(arg)) continue;
            System.err.println("Unknown argument: " + arg);
            printUsageAndExit();
        }
        if (hasFlag(args, "--dry-run")) {
            DryRunMode.enable();
            System.out.println("  ⓘ  DRY-RUN MODE — no writes or deletes will be performed.\n");
        }
        // Activate chaos mode if requested.
        if (hasFlag(args, "--chaos")) {
            String rateStr = parseArg(args, "--chaos-rate");
            double rate = 0.10;
            if (rateStr != null) {
                try { rate = Double.parseDouble(rateStr); }
                catch (NumberFormatException e) {
                    System.err.println("Invalid --chaos-rate: " + rateStr);
                    printUsageAndExit();
                }
            }
            ChaosMonkey.enable(rate);
            System.out.printf("  ⚠  CHAOS MODE ENABLED — %.0f%% of copies will fail synthetically.%n%n",
                rate * 100);
        }
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String a : args) if (flag.equals(a)) return true;
        return false;
    }

    private static Path resolveSource(String[] args, SyncLogger logger) {
        String fromArgs = parseArg(args, "--source");
        if (fromArgs != null) {
            Path p = validateDirectory(Paths.get(fromArgs));
            if (p != null) return p;
            logger.log("ERROR", "--source path invalid: " + fromArgs);
            System.exit(1);
        }
        return promptForDirectory(new Scanner(System.in),
            "Enter SOURCE directory path: ");
    }

    private static Path resolveDest(String[] args, SyncLogger logger) {
        String fromArgs = parseArg(args, "--dest");
        if (fromArgs != null) {
            Path dest = Paths.get(fromArgs);
            if (Files.exists(dest) && !Files.isDirectory(dest)) {
                logger.log("ERROR",
                    "--dest path exists but is not a directory: " + fromArgs);
                System.exit(1);
            }
            return dest;
        }
        return promptForDestDirectory(new Scanner(System.in));
    }

    // Bug 3 fix: destination may be non-existent (auto-created below); only
    // reject paths that exist but are files — same rule as the CLI --dest path.
    private static Path promptForDestDirectory(Scanner scanner) {
        while (true) {
            System.out.print("Enter DESTINATION directory path: ");
            String input = scanner.nextLine().trim();
            if (input.isEmpty()) { System.out.println("  [!] Path cannot be empty."); continue; }
            Path p = Paths.get(input);
            if (Files.exists(p) && !Files.isDirectory(p)) {
                System.out.println("  [!] Path exists but is not a directory: " + p);
                continue;
            }
            return p; // non-existent paths are valid — auto-created below
        }
    }

    private static String parseArg(String[] args, String key) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) return args[i + 1];
        }
        return null;
    }

    private static void printUsageAndExit() {
        System.err.println("Usage: java -jar auto-backup-sync-tool.jar --source <dir> --dest <dir>");
        System.err.println("       java -jar auto-backup-sync-tool.jar [--dry-run] [--chaos] [--chaos-rate 0.0-1.0]");
        System.err.println("       java -jar auto-backup-sync-tool.jar");
        System.exit(2);
    }

    private static Path promptForDirectory(Scanner scanner, String prompt) {
        while (true) {
            System.out.print(prompt);
            String input = scanner.nextLine().trim();
            if (input.isEmpty()) { System.out.println("  [!] Path cannot be empty."); continue; }
            Path p = validateDirectory(Paths.get(input));
            if (p != null) return p;
        }
    }

    private static Path validateDirectory(Path path) {
        if (!Files.exists(path)) {
            System.out.println("  [!] Path does not exist: " + path);
            return null;
        }
        if (!Files.isDirectory(path)) {
            System.out.println("  [!] Path is not a directory: " + path);
            return null;
        }
        return path;
    }

    // ── Banner ────────────────────────────────────────────────────────────────

    private static void printBanner() {
        System.out.println("╔══════════════════════════════════════════════════════════════╗");
        System.out.println("║   Auto Backup & Sync Tool  —  v3.0.0                        ║");
        System.out.println("║   Thread Pool │ Priority Scheduling │ Semaphore I/O Throttle ║");
        System.out.println("║   Zero-Copy I/O │ State Journal │ SHA-256 Dedup             ║");
        System.out.println("╚══════════════════════════════════════════════════════════════╝");
        System.out.println();
    }
}
