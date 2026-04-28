package com.autosync;

/**
 * DryRunMode.java — Read-only "what-would-happen" simulation.
 *
 * <p>When enabled via the {@code --dry-run} CLI flag, the engine performs
 * every step of its normal pipeline (event detection, filtering, debouncing,
 * priority classification, registry lookup, hashing) but stops short of any
 * write or delete on the destination filesystem.  Each task that would have
 * caused a mutation logs a {@code DRY-RUN} line instead.</p>
 *
 * <p>Use it to validate ignore patterns and predict sync behaviour before
 * committing to a real copy run.</p>
 *
 * <h3>OS Concept: Read-Only Filesystem Mount (mount -o ro)</h3>
 * <p>The pattern is identical to mounting a filesystem read-only: the kernel
 * still serves reads, walks directories, and consults metadata, but every
 * write syscall is rejected at the boundary.  Here we enforce the same rule
 * at the application layer — sync logic runs end-to-end except for the final
 * mutating syscall.</p>
 */
public final class DryRunMode {

    private DryRunMode() { }

    private static volatile boolean enabled = false;

    public static void enable()           { enabled = true; }
    public static boolean isEnabled()     { return enabled; }
}
