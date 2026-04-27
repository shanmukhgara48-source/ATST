package com.autosync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * FileFilter.java — Single source of truth for every file-exclusion decision.
 *
 * <h3>OS Concepts applied in this class</h3>
 * <ol>
 *   <li><b>Kernel File-System Namespace Filter (VFS Layer):</b>
 *       Every modern OS VFS implementation has a layer that decides which
 *       namespace entries to expose or hide (e.g., {@code hidepid=} mount
 *       option on {@code /proc}, {@code noexec} flags, or the {@code .gitignore}
 *       semantics implemented by Git's own VFS shim).  This class is the
 *       application-level equivalent: it intercepts every path before it enters
 *       the sync pipeline and applies a policy chain that mirrors how a kernel
 *       applies security and attribute checks in sequence.</li>
 *
 *   <li><b>Policy-Chain / Access-Control List (Short-Circuit Evaluation):</b>
 *       Rules are applied in priority order and return immediately on the first
 *       match ("first match wins"), identical to an OS ACL or firewall
 *       rule chain (e.g., {@code iptables} processes rules top-down and stops
 *       at the first matching rule).</li>
 *
 *   <li><b>Immutable Read-Only State after Initialisation:</b>
 *       All fields are set during construction and never mutated afterwards.
 *       Any thread can call {@link #isIgnored} or {@link #isLargeFile}
 *       concurrently without synchronisation — equivalent to the kernel
 *       treating read-only memory-mapped regions as safe for concurrent
 *       access without a lock.</li>
 *
 *   <li><b>OS-Level Hidden-File Attribute:</b>
 *       {@link Files#isHidden} delegates to the OS attribute check
 *       ({@code stat(2)} + {@code st_flags} on macOS/BSD,
 *       {@code GetFileAttributes} on Windows, leading-dot convention on POSIX).
 *       This makes the filter aware of OS-native visibility rules, not just
 *       application-level naming conventions.</li>
 *
 *   <li><b>File-Size Admission Control:</b>
 *       Files exceeding {@code max.file.size.gb} are silently dropped at the
 *       filter level — analogous to the kernel's {@code RLIMIT_FSIZE} resource
 *       limit that prevents a process from writing a file larger than the
 *       administrator's policy allows.</li>
 * </ol>
 *
 * <h3>Filter rules applied in order (first match → ignore)</h3>
 * <ol>
 *   <li>Filename prefix: {@code .} (hidden), {@code ~} (editor lock),
 *       {@code #} (Emacs backup)</li>
 *   <li>Filename suffix: {@code .tmp .part .swp .lock .DS_Store}</li>
 *   <li>OS hidden attribute ({@link Files#isHidden})</li>
 *   <li>File size &gt; {@code max.file.size.gb} (log warning and skip)</li>
 *   <li>User-defined regex patterns from {@code sync.config ignore.patterns}</li>
 * </ol>
 */
public class FileFilter {

    // ── OS Concept: Immutable Policy Tables ──────────────────────────────────
    // Analogous to read-only kernel tables (syscall dispatch table, ACL
    // defaults) that are fixed at boot time and never mutated at runtime.

    /** Filename prefixes that unconditionally skip a file. */
    private static final List<String> IGNORED_PREFIXES =
            Arrays.asList(".", "~", "#");

    /** Filename suffixes that unconditionally skip a file. */
    private static final List<String> IGNORED_SUFFIXES =
            Arrays.asList(".tmp", ".part", ".swp", ".lock", ".DS_Store", ".synctmp");

    // ── Config-driven thresholds ──────────────────────────────────────────────

    // OS Concept: Resource Limit (RLIMIT_FSIZE analogue) — files larger than
    // this are refused entry into the sync pipeline.
    private final long maxFileSizeBytes;
    private final long maxFileSizeGb;

    // Files larger than this threshold use the buffered copy path (+ semaphore).
    private final long largeFileThresholdBytes;

    // OS Concept: Pattern-Match Filter (eBPF / seccomp analogue) — user-defined
    // regex rules loaded from config, applied after the built-in prefix/suffix
    // checks, mirroring how seccomp-BPF applies user-supplied filter programs
    // on top of the kernel's default syscall allow-list.
    private final List<Pattern> ignorePatterns = new ArrayList<>();

    // ── Dependencies ──────────────────────────────────────────────────────────

    private final SyncLogger logger;

    // ── Constructor ───────────────────────────────────────────────────────────

    public FileFilter(ConfigLoader config, SyncLogger logger) {
        this.logger = logger;

        // OS Concept: Resource Limit — bytes equivalent of max.file.size.gb
        maxFileSizeGb        = config.getLong("max.file.size.gb", 2L);
        maxFileSizeBytes     = maxFileSizeGb * 1024L * 1024L * 1024L;

        long threshMb        = config.getLong("large.file.threshold.mb", 10L);
        largeFileThresholdBytes = threshMb * 1024L * 1024L;

        // OS Concept: Policy Compilation — compile regex strings once at init
        // (analogous to seccomp compiling a BPF program at process launch),
        // so each isIgnored() call only executes the compiled pattern.
        String raw = config.get("ignore.patterns");
        if (!raw.isBlank()) {
            for (String part : raw.split(",")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    ignorePatterns.add(Pattern.compile(trimmed));
                } catch (PatternSyntaxException e) {
                    logger.log("ERROR",
                        "Invalid ignore pattern '" + trimmed + "': " + e.getMessage());
                }
            }
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns {@code true} if the file should be silently skipped.
     *
     * <h4>OS Concept: VFS Policy Chain (ACL / Firewall Rule List)</h4>
     * <p>Rules are evaluated top-down.  The first matching rule causes an
     * immediate return of {@code true} (short-circuit, identical to an
     * {@code iptables} chain that stops at the first {@code ACCEPT/DROP}
     * match).  This ordering also means cheap checks (string prefix/suffix)
     * always run before expensive ones (syscall to read hidden attribute or
     * file size), minimising average evaluation cost — the same heuristic
     * an OS applies when ordering ACL entries.</p>
     *
     * @param file full path to the file as it appears in the source directory
     */
    public boolean isIgnored(Path file) {
        String name = file.getFileName().toString();

        // ── Rule 1: Prefix check (O(1) string operation) ──────────────────────
        // OS Concept: Fast-Path Filter — cheap check first; if it matches we
        // never hit the syscall in Rule 3.
        for (String prefix : IGNORED_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }

        // ── Rule 2: Suffix check (O(1) string operation) ──────────────────────
        for (String suffix : IGNORED_SUFFIXES) {
            if (name.endsWith(suffix)) return true;
        }

        // ── Rule 3: OS hidden attribute (syscall — deferred until needed) ─────
        // OS Concept: OS-Native Attribute Check — delegates to the kernel's
        // file attribute API so platform-specific "hidden" semantics are
        // respected (macOS UF_HIDDEN flag, Windows FILE_ATTRIBUTE_HIDDEN, etc.)
        try {
            if (Files.isHidden(file)) return true;
        } catch (IOException ignored) {
            // Cannot determine hidden status — allow through rather than
            // silently dropping a file the user may need synced.
        }

        // ── Rule 4: File-size admission control ───────────────────────────────
        // OS Concept: RLIMIT_FSIZE analogue — refuse to sync files that exceed
        // the configured maximum, logging a warning so the user can adjust.
        if (Files.exists(file)) {
            try {
                long size = Files.size(file);
                if (size > maxFileSizeBytes) {
                    logger.log("WATCHER",
                        String.format("Skipping '%s' — size %s exceeds %d GB limit.",
                            name, SyncStats.formatBytes(size), maxFileSizeGb));
                    return true;
                }
            } catch (IOException ignored) {
                // Cannot read size — let the copy attempt fail naturally and be
                // handled by the retry mechanism.
            }
        }

        // ── Rule 5: User-defined regex patterns ───────────────────────────────
        // OS Concept: User-Space Policy (seccomp-BPF analogue) — user-supplied
        // rules compiled at startup; evaluated last because regex matching is
        // more expensive than string prefix/suffix comparisons.
        for (Pattern p : ignorePatterns) {
            if (p.matcher(name).matches()) return true;
        }

        return false; // no rule matched — allow the file through
    }

    /**
     * Returns {@code true} if the file exceeds the large-file threshold,
     * meaning it should use the buffered copy path with I/O semaphore.
     *
     * <p>OS Concept: I/O Path Selection — the kernel similarly switches between
     * fast-path (page-cache read) and slow-path (DMA direct I/O) based on a
     * size threshold ({@code O_DIRECT} alignment requirements).</p>
     *
     * @param file full path to the source file
     */
    public boolean isLargeFile(Path file) {
        if (!Files.exists(file)) return false;
        try {
            return Files.size(file) > largeFileThresholdBytes;
        } catch (IOException e) {
            // Cannot determine size — default to small-file path (safer choice:
            // small-file copy doesn't hold the I/O semaphore so it can't deadlock)
            return false;
        }
    }
}
