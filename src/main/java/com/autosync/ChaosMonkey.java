package com.autosync;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ChaosMonkey.java — Pedagogical fault-injection harness.
 *
 * <p>When enabled (via the {@code --chaos} CLI flag), every copy attempt has a
 * configurable probability of failing with a synthetic {@link IOException}.
 * The injected error is generic, so {@link RetryManager#classifyError} will
 * classify it as {@code TRANSIENT} and exercise the full exponential-backoff
 * retry path.  This makes the retry mechanism directly observable on the
 * dashboard — students see tasks fail, wait, retry, and either eventually
 * succeed or be classified as permanent.</p>
 *
 * <h3>OS Concept: Fault Injection (Chaos Engineering)</h3>
 * <p>Mirrors the kernel-testing technique of deliberately returning errors
 * from a syscall (e.g., Linux's {@code FAULT_INJECTION} framework, or
 * {@code dm-flakey} block device) to validate that higher layers cope
 * correctly.  Here we inject at the application's I/O boundary so the
 * behaviour of {@link RetryManager} can be exercised on demand.</p>
 *
 * <p>State is held in static fields because chaos is a global,
 * process-wide policy — there is exactly one decision point per run and
 * it is set once at start-up.</p>
 */
public final class ChaosMonkey {

    private ChaosMonkey() { }

    /** Off by default — enabled only when {@code --chaos} is passed on CLI. */
    private static volatile boolean enabled    = false;

    /** Probability of injecting a failure on each call. */
    private static volatile double  failureRate = 0.10;

    /** Counter of injected failures, exposed for stats. */
    private static final AtomicLong injectedCount = new AtomicLong(0);

    /** Enable chaos with the supplied failure rate (clamped to [0.0, 1.0]). */
    public static void enable(double rate) {
        enabled     = true;
        failureRate = Math.min(1.0, Math.max(0.0, rate));
    }

    public static boolean isEnabled()        { return enabled; }
    public static double  getFailureRate()   { return failureRate; }
    public static long    getInjectedCount() { return injectedCount.get(); }

    /**
     * Throws a synthetic {@link IOException} with probability
     * {@code failureRate} when chaos mode is enabled.  Otherwise returns
     * silently.  Callers should invoke this at the top of any I/O-bound
     * path they want to make chaos-aware.
     *
     * @param filename target filename — included in the exception message so
     *                 the failure log line identifies the affected file
     */
    public static void maybeFail(String filename) throws IOException {
        if (!enabled) return;
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            long n = injectedCount.incrementAndGet();
            throw new IOException(
                "[CHAOS] Injected synthetic transient failure #" + n
                + " for: " + filename);
        }
    }
}
