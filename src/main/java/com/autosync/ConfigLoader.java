package com.autosync;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

/**
 * ConfigLoader.java — Loads application settings from {@code sync.config}.
 *
 * <h3>OS Concept: System Configuration / Init Parameters</h3>
 * <p>Analogous to a kernel reading boot-time parameters (e.g., {@code /proc/cmdline}
 * or {@code sysctl.conf}) before launching any subsystem.  All values are
 * immutable after construction, so every thread can read this object without
 * synchronisation — the same guarantee an OS gives to read-only kernel
 * parameters after boot.</p>
 *
 * <p>If {@code sync.config} does not exist it is auto-created with built-in
 * defaults, then loaded, so the application always has a valid configuration.</p>
 */
public class ConfigLoader {

    // ── Constants ─────────────────────────────────────────────────────────────

    private static final String CONFIG_FILE = "sync.config";

    /** Written verbatim when no config file is found. */
    private static final String DEFAULT_CONFIG =
            "# Auto Backup & Sync Tool — default configuration\n"
          + "thread.pool.size=4\n"
          + "retry.max.attempts=3\n"
          + "debounce.ms=500\n"
          + "stats.interval.seconds=30\n"
          + "ignore.patterns=.*\\.log,.*\\.class\n"
          + "large.file.threshold.mb=10\n"
          + "max.file.size.gb=2\n"
          // OS Concept: Scheduling — comma-separated directory names that
          // receive CRITICAL priority, analogous to real-time process class.
          + "critical.directories=\n";

    // ── State ─────────────────────────────────────────────────────────────────

    // OS Concept: Immutable shared state — loaded once before any thread starts,
    // then read-only everywhere.  No synchronisation required.
    private final Properties props = new Properties();

    // ── Constructor ───────────────────────────────────────────────────────────

    public ConfigLoader() {
        Path configPath = Paths.get(CONFIG_FILE);

        if (!Files.exists(configPath)) {
            try {
                Files.writeString(configPath, DEFAULT_CONFIG);
                System.out.println("[CONFIG] sync.config not found — created with defaults.");
            } catch (IOException e) {
                System.err.println("[CONFIG] Warning: could not write default sync.config: "
                        + e.getMessage());
            }
        }

        try (InputStream in = Files.newInputStream(configPath)) {
            props.load(in);
        } catch (IOException e) {
            System.err.println("[CONFIG] Warning: could not read sync.config, using defaults. ("
                    + e.getMessage() + ")");
        }

        // Ensure every key has a value (guards against partially edited files)
        props.putIfAbsent("thread.pool.size",         "4");
        props.putIfAbsent("retry.max.attempts",       "3");
        props.putIfAbsent("debounce.ms",              "500");
        props.putIfAbsent("stats.interval.seconds",   "30");
        props.putIfAbsent("ignore.patterns",          ".*\\.log,.*\\.class");
        props.putIfAbsent("large.file.threshold.mb",  "10");
        props.putIfAbsent("max.file.size.gb",         "2");
        props.putIfAbsent("critical.directories",     "");
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Returns the raw string value for {@code key}, or empty string if absent. */
    public String get(String key) {
        return props.getProperty(key, "").trim();
    }

    /**
     * Returns the integer value for {@code key}, falling back to
     * {@code defaultValue} if absent or unparseable.
     */
    public int getInt(String key, int defaultValue) {
        String raw = props.getProperty(key);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            System.err.printf("[CONFIG] Invalid integer for key '%s' = '%s', using default %d%n",
                    key, raw.trim(), defaultValue);
            return defaultValue;
        }
    }

    /** Returns the long value for {@code key}, falling back to {@code defaultValue}. */
    public long getLong(String key, long defaultValue) {
        String raw = props.getProperty(key);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            System.err.printf("[CONFIG] Invalid long for key '%s' = '%s', using default %d%n",
                    key, raw.trim(), defaultValue);
            return defaultValue;
        }
    }

    /**
     * Returns the set of directory names that receive CRITICAL scheduling
     * priority, parsed from the {@code critical.directories} key.
     *
     * <p>Example config line: {@code critical.directories=secrets,keys,certs}</p>
     *
     * <p>OS Concept: Real-Time Process Class — files in these directories are
     * analogous to real-time (SCHED_FIFO) processes in Linux: they always jump
     * ahead of normal (SCHED_OTHER) work in the dispatch queue.</p>
     *
     * @return unmodifiable, iteration-ordered set of directory names (never null)
     */
    public Set<String> getCriticalDirectories() {
        String raw = get("critical.directories");
        if (raw.isBlank()) return Collections.emptySet();

        Set<String> dirs = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim().replace('\\', '/');
            if (!trimmed.isEmpty()) dirs.add(trimmed);
        }
        return Collections.unmodifiableSet(dirs);
    }

    /** One-line human-readable summary for the startup log. */
    public String summary() {
        String critDirs = get("critical.directories");
        String critPart = critDirs.isBlank() ? "none" : critDirs;
        return String.format(
            "Pool size: %s | Debounce: %sms | Max retries: %s | "
          + "Stats interval: %ss | Critical dirs: [%s]",
            get("thread.pool.size"),
            get("debounce.ms"),
            get("retry.max.attempts"),
            get("stats.interval.seconds"),
            critPart);
    }
}
