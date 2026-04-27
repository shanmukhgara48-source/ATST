#!/usr/bin/env python3
"""
ATST Chaos Engineering Suite
=============================
Comprehensive destructive test battery for the Java Auto-Sync Tool.

Usage:
  python3 chaos_test.py --source /tmp/atst_src --dest /tmp/atst_dst [--tests 1,2,3,...,9]

Tests:
  Part 1 — Performance & Resource Stress
    1. Metadata Storm    : 2,000 × 1 KB files in < 5 s → DirectoryWatcher queue depth
    2. Zero-Copy Scale   : 5,000 empty files + multi-GB files → JVM heap stays flat
    3. Deep Tree         : 20-level directory tree with max-length UTF-8 / emoji filenames

  Part 2 — OS Edge-Case Matrix
    4. EACCES            : chmod 000 file → thread pool must not crash
    5. Symlink Loop      : circular symlink → watcher must not recurse infinitely
    6. High-Freq Updates : 10 overwrites in 1 s → debounce + FileLock contention
    7. Clock Skew        : mtime set 1 hour in future → StateRegistry must not panic

  Part 3 — Consistency & Durability Audit
    8. SIGKILL Mid-Copy  : kill -9 during a 5 GB transfer → no partial/corrupt dest file
    9. Post-Kill Audit   : restart ATST and validate journal + binary diff

Pass / Fail guidance is printed after each test.

Requirements:
  - Python 3.8+
  - ATST must already be running before tests 1–8 (test 9 restarts it).
  - Run as a user with permission to chmod, create symlinks, and send signals.
  - For test 8/9 set --java-cmd to the exact command used to start ATST
    (e.g. 'java -jar target/autosync-3.0.0.jar --source /tmp/atst_src --dest /tmp/atst_dst').
"""

import argparse
import filecmp
import os
import random
import shutil
import signal
import string
import subprocess
import sys
import time

# ── ANSI colours ──────────────────────────────────────────────────────────────
RED    = "\033[91m"
GREEN  = "\033[92m"
YELLOW = "\033[93m"
CYAN   = "\033[96m"
RESET  = "\033[0m"
BOLD   = "\033[1m"

# ── Output helpers ────────────────────────────────────────────────────────────

def banner(title: str):
    width = 64
    print()
    print(f"{CYAN}{'═' * width}{RESET}")
    print(f"{CYAN}  {BOLD}{title}{RESET}")
    print(f"{CYAN}{'═' * width}{RESET}")

def status(msg: str):
    print(f"  {CYAN}[*]{RESET} {msg}")

def ok(msg: str):
    print(f"  {GREEN}[✓] PASS{RESET} — {msg}")

def fail(msg: str):
    print(f"  {RED}[✗] FAIL{RESET} — {msg}")

def warn(msg: str):
    print(f"  {YELLOW}[!]{RESET} {msg}")

def dashboard_tip(expected: str):
    print(f"  {YELLOW}[DASH]{RESET} Expected dashboard behaviour: {expected}")

def rand_str(n: int = 8) -> str:
    return "".join(random.choices(string.ascii_lowercase + string.digits, k=n))

# ── Process utilities ─────────────────────────────────────────────────────────

def find_atst_pid() -> int | None:
    """Returns PID of the running ATST JVM process, or None."""
    try:
        # jps lists all JVMs; fall back to pgrep for fat JARs
        out = subprocess.check_output(["jps", "-l"], text=True, stderr=subprocess.DEVNULL)
        for line in out.splitlines():
            if "autosync" in line.lower() or "Main" in line:
                return int(line.split()[0])
    except (FileNotFoundError, subprocess.CalledProcessError):
        pass
    try:
        out = subprocess.check_output(
            ["pgrep", "-f", "autosync"], text=True, stderr=subprocess.DEVNULL)
        return int(out.strip().splitlines()[0])
    except (FileNotFoundError, subprocess.CalledProcessError, ValueError):
        return None

def jvm_heap_mb(pid: int) -> float | None:
    """Returns current JVM heap used (MB) via jstat, or None if unavailable."""
    try:
        # jstat -gc <pid>: columns S0U S1U EU OU ... (in KB)
        out = subprocess.check_output(
            ["jstat", "-gc", str(pid)], text=True, stderr=subprocess.DEVNULL)
        header, values = out.strip().splitlines()
        cols = header.split()
        vals = values.split()
        d = dict(zip(cols, vals))
        heap_kb = (float(d.get("EU", 0)) + float(d.get("OU", 0))
                   + float(d.get("S0U", 0)) + float(d.get("S1U", 0)))
        return heap_kb / 1024
    except Exception:
        return None

def process_rss_mb(pid: int) -> float | None:
    """Fallback: RSS in MB from /proc or ps."""
    try:
        out = subprocess.check_output(
            ["ps", "-o", "rss=", "-p", str(pid)], text=True, stderr=subprocess.DEVNULL)
        return float(out.strip()) / 1024
    except Exception:
        return None

# ── Test helpers ──────────────────────────────────────────────────────────────

def wait_for_queue_drain(dest_dir: str, expected_count: int,
                         timeout: float = 60.0, poll: float = 1.0) -> bool:
    """
    Polls dest_dir every `poll` seconds until the file count reaches at least
    `expected_count` or `timeout` seconds elapse.
    Returns True if fully drained, False on timeout.
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        count = sum(len(fs) for _, _, fs in os.walk(dest_dir))
        if count >= expected_count:
            return True
        time.sleep(poll)
    return False

def count_files(path: str) -> int:
    return sum(len(fs) for _, _, fs in os.walk(path))

def find_synctmp(root: str) -> list[str]:
    orphans = []
    for dirpath, _, files in os.walk(root):
        for f in files:
            if f.endswith(".synctmp"):
                orphans.append(os.path.join(dirpath, f))
    return orphans

def read_journal_lines(dest_dir: str) -> list[str] | None:
    """Returns journal lines or None if file is missing/unreadable."""
    journal = os.path.join(dest_dir, ".sync_state.journal")
    if not os.path.exists(journal):
        return None
    try:
        with open(journal) as f:
            return f.readlines()
    except OSError:
        return None

# ══════════════════════════════════════════════════════════════════════════════
# PART 1 — PERFORMANCE & RESOURCE STRESS
# ══════════════════════════════════════════════════════════════════════════════

# ── Test 1: Metadata Storm ────────────────────────────────────────────────────

def test_metadata_storm(source_dir: str, dest_dir: str, count: int = 2000):
    """
    Creates `count` × 1 KB files as fast as possible.

    Pass criteria:
      - All files created in < 5 s (measures your OS + Python overhead).
      - After 60 s drain window, file count in dest_dir ≥ count.
      - No OVERFLOW log line (check ATST output manually).

    Fail indicators:
      - Dashboard shows "OVERFLOW event" in WATCHER log.
      - File count in dest < count after drain window.
    """
    banner(f"TEST 1 — METADATA STORM: {count} × 1 KB files")
    storm_dir = os.path.join(source_dir, "metadata_storm")
    os.makedirs(storm_dir, exist_ok=True)
    dest_storm = os.path.join(dest_dir, "metadata_storm")

    status(f"Creating {count} files …")
    t0 = time.time()
    for i in range(count):
        p = os.path.join(storm_dir, f"storm_{i:05d}.txt")
        with open(p, "wb") as f:
            # 1 KB, unique content so SHA-256 dedup doesn't collapse them
            f.write(os.urandom(512))
            f.write(f"idx={i:05d} {rand_str(512 - 20)}".encode()[:512])
    elapsed = time.time() - t0

    if elapsed < 5.0:
        ok(f"All {count} files created in {elapsed:.2f}s — under 5s budget.")
    else:
        fail(f"File creation took {elapsed:.2f}s (> 5s). OS I/O is the bottleneck here, "
             "not ATST — but check if ATST's queue backed up.")

    status("Waiting up to 60 s for ATST to drain the queue …")
    drained = wait_for_queue_drain(dest_storm, count, timeout=60)
    dest_count = count_files(dest_storm) if os.path.isdir(dest_storm) else 0

    if drained:
        ok(f"All {count} files present in destination after drain.")
    else:
        fail(f"Only {dest_count}/{count} files in destination after 60 s. "
             "Queue may be backed up — check dashboard 'Pending' counter.")

    dashboard_tip("Queue depth spikes to ~2000 then drains to 0. "
                  "No OVERFLOW line in WATCHER log.")

# ── Test 2: Large-Scale Zero-Copy + JVM Heap Monitor ─────────────────────────

def test_zero_copy_scale(source_dir: str, dest_dir: str,
                         empty_count: int = 5000,
                         large_sizes_mb: list[int] | None = None):
    """
    Mixes a flood of empty files with several large binary files.

    JVM heap is sampled before and after; heap growth > 128 MB signals that
    Zero-Copy is not working (data is being buffered in the Java heap).

    Pass criteria:
      - All files reach destination.
      - JVM heap growth ≤ 128 MB across the large-file transfers.
    """
    if large_sizes_mb is None:
        large_sizes_mb = [256, 512, 1024]  # MB; 1 GB max to keep test reasonable

    banner(f"TEST 2 — ZERO-COPY SCALE: {empty_count} empty + "
           f"{len(large_sizes_mb)} large files "
           f"({sum(large_sizes_mb)} MB total)")

    scale_dir = os.path.join(source_dir, "zero_copy_scale")
    os.makedirs(scale_dir, exist_ok=True)

    pid = find_atst_pid()
    heap_before = jvm_heap_mb(pid) or process_rss_mb(pid)
    if heap_before:
        status(f"JVM memory before: {heap_before:.1f} MB")
    else:
        warn("Cannot read JVM memory (jstat / ps unavailable). Skipping heap check.")

    # Empty files
    status(f"Creating {empty_count} empty files …")
    for i in range(empty_count):
        open(os.path.join(scale_dir, f"empty_{i:05d}"), "wb").close()

    # Large binary files
    for size_mb in large_sizes_mb:
        fname = os.path.join(scale_dir, f"large_{size_mb}mb.bin")
        status(f"Writing {size_mb} MB binary file …")
        chunk = os.urandom(4 * 1024 * 1024)  # 4 MB chunk
        with open(fname, "wb") as f:
            for _ in range(size_mb // 4):
                f.write(chunk)

    status("Waiting 90 s for ATST to complete large transfers …")
    time.sleep(90)

    heap_after = jvm_heap_mb(pid) or process_rss_mb(pid)
    if heap_before and heap_after:
        delta = heap_after - heap_before
        if delta <= 128:
            ok(f"JVM heap delta: {delta:+.1f} MB — Zero-Copy working (≤128 MB growth).")
        else:
            fail(f"JVM heap delta: {delta:+.1f} MB — possible heap buffering. "
                 "Verify transferTo() path is active.")

    # Count destination files
    dest_scale = os.path.join(dest_dir, "zero_copy_scale")
    expected = empty_count + len(large_sizes_mb)
    actual = count_files(dest_scale) if os.path.isdir(dest_scale) else 0
    if actual >= expected:
        ok(f"All {expected} files present in destination.")
    else:
        fail(f"Only {actual}/{expected} files in destination. "
             "Some large files may still be transferring — check dashboard.")

    dashboard_tip("Bytes/sec counter should be high during large transfers. "
                  "Heap gauge on JVM VisualVM should stay flat (zero-copy).")

# ── Test 3: Deep Directory Tree with UTF-8 / Emoji Filenames ─────────────────

def test_deep_tree(source_dir: str, dest_dir: str, depth: int = 20):
    """
    Creates a directory tree `depth` levels deep.  Each level has one file
    with a name composed of multi-byte UTF-8 characters (emojis + CJK + RTL).

    Pass criteria:
      - ATST registers subdirectory watch at each new level (WATCHER log lines).
      - All files reach destination with exact filenames preserved.
      - No UnsupportedOperationException / charset errors in ATST log.
    """
    banner(f"TEST 3 — DEEP TREE: {depth} levels, UTF-8 max-length filenames")

    # Long filename: 255 UTF-8 codepoints (OS limit is 255 bytes on most FSes;
    # multi-byte chars will hit the byte limit faster than the codepoint limit)
    utf8_chars = "🦊🐼🎉" * 30 + "漢字テスト" * 10 + "مرحبا" * 5
    # Truncate to a safe length for the OS (keep well under 255 bytes)
    safe_name = (utf8_chars[:60]).strip() + ".txt"

    deep_root = os.path.join(source_dir, "deep_tree")
    current   = deep_root

    status(f"Building {depth}-level tree with name: {safe_name[:20]}…")
    for level in range(depth):
        current = os.path.join(current, f"level_{level:02d}")
        os.makedirs(current, exist_ok=True)
        fpath = os.path.join(current, safe_name)
        with open(fpath, "w", encoding="utf-8") as f:
            f.write(f"depth={level} {utf8_chars}\n")

    ok(f"Tree created: {depth} levels, leaf at {current}")

    status("Waiting 20 s for ATST to register and sync all subdirectories …")
    time.sleep(20)

    # Verify deepest file reached destination
    dest_leaf = os.path.join(dest_dir, "deep_tree",
                             *[f"level_{i:02d}" for i in range(depth)], safe_name)
    if os.path.exists(dest_leaf):
        ok(f"Deepest file found in destination — recursive watch is working.")
    else:
        fail(f"Deepest file NOT in destination: {dest_leaf}")
        fail("Check WATCHER log for missing 'Registered new subdirectory' lines.")

    dashboard_tip("WATCHER log should show 20 'Registered new subdirectory' entries. "
                  "No charset/encoding errors in the INFO/ERROR stream.")


# ══════════════════════════════════════════════════════════════════════════════
# PART 2 — OS EDGE-CASE MATRIX
# ══════════════════════════════════════════════════════════════════════════════

# ── Test 4: Permission Denied (EACCES) ────────────────────────────────────────

def test_eacces(source_dir: str):
    """
    Creates a file then removes all permissions (chmod 000).

    Pass criteria:
      - SyncTask logs an ERROR / IOException for the inaccessible file.
      - The thread that handled the file is returned to the pool and accepts
        new tasks immediately (pool not poisoned).
      - No JVM crash / thread dump.
    """
    banner("TEST 4 — EACCES: chmod 000 file")
    perm_dir = os.path.join(source_dir, "perm_test")
    os.makedirs(perm_dir, exist_ok=True)

    # First create a normal file so ATST has the directory registered
    normal = os.path.join(perm_dir, "normal.txt")
    with open(normal, "w") as f:
        f.write("visible file\n")
    time.sleep(1)

    # Now create the unreadable file
    locked = os.path.join(perm_dir, "locked.bin")
    with open(locked, "wb") as f:
        f.write(os.urandom(1024))
    os.chmod(locked, 0o000)
    ok("chmod 000 applied to locked.bin — ATST will attempt to read it.")

    status("Waiting 3 s for ATST to attempt the copy …")
    time.sleep(3)

    # Create a follow-up file to prove the pool is still alive
    followup = os.path.join(perm_dir, "after_locked.txt")
    with open(followup, "w") as f:
        f.write("pool still works\n")

    status("Waiting 5 s for follow-up file to sync …")
    time.sleep(5)

    # Restore permissions for cleanup
    try:
        os.chmod(locked, 0o644)
    except OSError:
        pass

    dashboard_tip("ERROR log should show PermissionDenied / AccessDenied for locked.bin. "
                  "after_locked.txt MUST appear in destination (pool not poisoned).")
    warn("Manually verify after_locked.txt is in dest/perm_test/. "
         "If missing, the worker thread was killed by the exception.")

# ── Test 5: Symlink Loop ──────────────────────────────────────────────────────

def test_symlink_loop(source_dir: str):
    """
    Creates: source/symloop/real_dir/link_back → source/symloop
    If ATST's watcher follows symlinks recursively it will try to register
    an infinite chain of directories (stack overflow / FD exhaustion).

    Pass criteria:
      - ATST does NOT crash or emit 'Too many open files' errors.
      - WatchService registers the real directory but stops at the symlink.
    """
    if os.name == "nt":
        warn("Symlink loop test skipped on Windows (requires admin privileges).")
        return

    banner("TEST 5 — SYMLINK LOOP: circular symbolic link")
    loop_root = os.path.join(source_dir, "symloop")
    real_dir  = os.path.join(loop_root, "real_dir")
    os.makedirs(real_dir, exist_ok=True)

    link_path = os.path.join(real_dir, "link_back")
    try:
        os.symlink(loop_root, link_path)
        ok(f"Symlink created: {link_path} → {loop_root}")
    except OSError as e:
        warn(f"Could not create symlink: {e}. Test skipped.")
        return

    status("Waiting 10 s — watch for ATST CPU spike or crash …")
    time.sleep(10)

    pid = find_atst_pid()
    if pid:
        ok(f"ATST still running (PID {pid}) after symlink injection.")
    else:
        fail("ATST process is gone — possible crash caused by symlink loop!")

    dashboard_tip("WATCHER log should NOT show a rapidly growing list of 'Registered' lines. "
                  "CPU usage should be ≤ normal. No 'Too many open files' in ERROR log.")

# ── Test 6: High-Frequency Updates (Debounce + FileLock) ─────────────────────

def test_high_freq_updates(source_dir: str, dest_dir: str,
                           overwrites: int = 10, interval_s: float = 0.1):
    """
    Overwrites the same file 10 times in 1 second.

    Pass criteria:
      - Destination file eventually matches the LAST write (debounce converges).
      - No FileLock deadlock (ATST doesn't hang on the file indefinitely).
      - Dashboard shows ≤ a handful of copy tasks for this file (debounce working).
    """
    banner(f"TEST 6 — HIGH-FREQ UPDATES: {overwrites} writes, {interval_s}s apart")
    hfu_dir = os.path.join(source_dir, "hfu_test")
    os.makedirs(hfu_dir, exist_ok=True)
    target = os.path.join(hfu_dir, "hot.txt")

    last_content = ""
    status(f"Writing {overwrites} times …")
    for i in range(overwrites):
        last_content = f"write #{i:04d} ts={time.time():.6f} rand={rand_str(32)}\n"
        with open(target, "w") as f:
            f.write(last_content)
        time.sleep(interval_s)

    ok(f"Last written content: {last_content.strip()!r}")

    status("Waiting 10 s for ATST to settle …")
    time.sleep(10)

    dest_target = os.path.join(dest_dir, "hfu_test", "hot.txt")
    if os.path.exists(dest_target):
        with open(dest_target) as f:
            dest_content = f.read()
        if dest_content == last_content:
            ok("Destination matches LAST write — debounce converged correctly.")
        else:
            fail("Destination does NOT match last write. "
                 "ATST may have copied an intermediate version.")
            warn(f"  Expected: {last_content.strip()!r}")
            warn(f"  Got:      {dest_content.strip()!r}")
    else:
        fail(f"File not found in destination: {dest_target}")

    dashboard_tip("Copy count for hot.txt should be much less than 10 (debounce). "
                  "FileLock contention counter should be 0 or very low.")

# ── Test 7: Clock Skew (Future mtime) ────────────────────────────────────────

def test_clock_skew(source_dir: str, dest_dir: str, skew_hours: int = 1):
    """
    Sets a file's mtime to `skew_hours` hours in the FUTURE.

    StateRegistry stores mtime as a plain long (epoch ms).  A future mtime
    will cause a registry MISS on the next run (mtime ≠ stored value), but
    ATST should not panic, divide-by-zero, or produce a negative delta.

    Pass criteria:
      - File is copied successfully on first encounter.
      - On a second run (simulate by touching with same future mtime),
        ATST sees registry HIT and logs 'SKIP' — future mtime stored cleanly.
    """
    banner(f"TEST 7 — CLOCK SKEW: mtime set {skew_hours}h in the future")
    skew_dir = os.path.join(source_dir, "clock_skew")
    os.makedirs(skew_dir, exist_ok=True)
    skew_file = os.path.join(skew_dir, "future_file.txt")

    with open(skew_file, "w") as f:
        f.write("content with future timestamp\n" * 10)

    future_ts = time.time() + (skew_hours * 3600)
    os.utime(skew_file, (future_ts, future_ts))
    ok(f"mtime set to {skew_hours}h ahead: {time.ctime(future_ts)}")

    status("Waiting 5 s for ATST to copy the file …")
    time.sleep(5)

    dest_skew = os.path.join(dest_dir, "clock_skew", "future_file.txt")
    if os.path.exists(dest_skew):
        ok("File copied successfully — no crash on future mtime.")
    else:
        fail("File NOT in destination — ATST may have rejected/skipped the future mtime.")

    # Second touch with same future mtime → should be registry HIT
    status("Re-applying same future mtime (registry hit check) …")
    os.utime(skew_file, (future_ts, future_ts))
    time.sleep(3)

    dashboard_tip("First encounter: COPY logged. "
                  "Second touch (same future mtime): SKIP 'Registry hit'. "
                  "No ArithmeticException / negative-time errors in log.")


# ══════════════════════════════════════════════════════════════════════════════
# PART 3 — CONSISTENCY & DURABILITY AUDIT
# ══════════════════════════════════════════════════════════════════════════════

# ── Test 8: SIGKILL During Transfer ──────────────────────────────────────────

def test_sigkill(source_dir: str, dest_dir: str, size_mb: int = 512):
    """
    Starts a large transfer then delivers SIGKILL to the JVM mid-copy.

    Steps:
      1. Write a `size_mb` MB file to source.
      2. Poll dest until ATST starts writing the .synctmp file.
      3. SIGKILL the JVM.
      4. Verify:
         (a) No .synctmp orphan in dest.
         (b) Destination file is either absent or matches source exactly
             (not a truncated partial file — the Partial-Transfer Guard must
             have discarded the temp file before the commit point was reached).

    Note: SIGKILL cannot be intercepted — the JVM is killed before the shutdown
    hook runs.  This tests OS-level atomicity: does the in-progress rename()
    leave a partial file?  Answer: no — rename() is atomic on POSIX systems;
    only the .synctmp will be left if SIGKILL lands before the rename() call.
    """
    banner(f"TEST 8 — SIGKILL MID-COPY: {size_mb} MB transfer")

    pid = find_atst_pid()
    if pid is None:
        fail("ATST process not found — cannot run SIGKILL test. "
             "Start ATST and re-run.")
        return

    kill_dir = os.path.join(source_dir, "sigkill_test")
    os.makedirs(kill_dir, exist_ok=True)
    big_file = os.path.join(kill_dir, f"big_{size_mb}mb.bin")

    status(f"Writing {size_mb} MB source file …")
    chunk = os.urandom(4 * 1024 * 1024)
    with open(big_file, "wb") as f:
        for _ in range(size_mb // 4):
            f.write(chunk)
    ok(f"Source file written: {os.path.getsize(big_file):,} bytes")

    # Poll until .synctmp appears in dest (ATST has started copying)
    dest_kill_dir = os.path.join(dest_dir, "sigkill_test")
    status("Polling dest for .synctmp file (ATST starting copy) …")
    deadline = time.time() + 30
    synctmp_found = False
    while time.time() < deadline:
        if os.path.isdir(dest_kill_dir):
            for fname in os.listdir(dest_kill_dir):
                if fname.endswith(".synctmp"):
                    synctmp_found = True
                    break
        if synctmp_found:
            break
        time.sleep(0.2)

    if synctmp_found:
        status(f"Detected .synctmp in dest — delivering SIGKILL to PID {pid} …")
    else:
        warn(f"No .synctmp detected after 30s. Sending SIGKILL now anyway (PID {pid}).")

    try:
        os.kill(pid, signal.SIGKILL)
        ok(f"SIGKILL delivered to PID {pid}.")
    except ProcessLookupError:
        fail("ATST process already gone before SIGKILL could be delivered.")
        return
    except PermissionError:
        fail("Permission denied sending SIGKILL. Run as the same user as ATST.")
        return

    time.sleep(2)  # let OS clean up process resources

    # Audit
    orphans = find_synctmp(dest_dir)
    if orphans:
        fail(f"Found {len(orphans)} .synctmp orphan(s) after SIGKILL:")
        for o in orphans:
            warn(f"  {o}")
        warn("This is expected if SIGKILL lands AFTER transferTo() starts but "
             "BEFORE rename().  The OS cannot run shutdown hooks on SIGKILL. "
             "The Partial-Transfer Guard prevents corrupt commits but cannot "
             "delete .synctmp files that were not yet renamed.")
    else:
        ok("No .synctmp orphan files found after SIGKILL.")

    dest_file = os.path.join(dest_kill_dir, f"big_{size_mb}mb.bin")
    if os.path.exists(dest_file):
        src_size  = os.path.getsize(big_file)
        dest_size = os.path.getsize(dest_file)
        if src_size == dest_size:
            ok("Destination file size matches source — atomic rename succeeded "
               "(SIGKILL landed after rename, lucky race outcome).")
        else:
            fail(f"Destination file is PARTIAL: {dest_size:,} / {src_size:,} bytes. "
                 "This means ATST committed the .synctmp before the SIGKILL. "
                 "Verify the Partial-Transfer Guard is active in copyBuffered().")
    else:
        ok("No (partial) destination file found — rename was not yet executed. "
           "Source file is intact; next ATST run will copy cleanly from scratch.")

    dashboard_tip("[After restart] ATST should detect the .synctmp orphan as a stale "
                  "temp file and the source file will be re-copied. "
                  "Inspect dest/ manually for truncated .bin files.")

# ── Test 9: Post-Kill Consistency Audit ──────────────────────────────────────

def test_post_kill_audit(source_dir: str, dest_dir: str, java_cmd: str | None = None):
    """
    Restarts ATST (if --java-cmd is provided) and performs a full consistency audit:

      (a) Journal readability   — .sync_state.journal must parse without errors.
      (b) Binary diff           — filecmp.dircmp between source and dest.
      (c) No .synctmp orphans   — temp files left by SIGKILL are stale, not corrupt.

    This test is standalone: it can be run without test 8 having run first.
    """
    banner("TEST 9 — POST-KILL CONSISTENCY AUDIT")

    # (a) Journal readability
    status("Checking .sync_state.journal …")
    lines = read_journal_lines(dest_dir)
    if lines is None:
        warn("Journal file not found — ATST may not have persisted state yet, "
             "or SIGKILL hit before shutdown hook ran (expected after SIGKILL).")
    else:
        corrupt = 0
        for i, line in enumerate(lines, 1):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split("|")
            if len(parts) != 3:
                corrupt += 1
                warn(f"  Line {i}: unexpected format: {line!r}")
                continue
            try:
                int(parts[1]); int(parts[2])
            except ValueError:
                corrupt += 1
                warn(f"  Line {i}: non-integer mtime/size: {line!r}")
        if corrupt == 0:
            ok(f"Journal is clean ({len(lines)} lines, 0 corrupt entries).")
        else:
            fail(f"Journal has {corrupt} corrupt line(s). "
                 "StateRegistry.load() will skip these (fault-tolerant), "
                 "but they indicate a torn write during shutdown.")

    # (b) Binary diff (files that exist in both trees)
    status("Running binary diff (filecmp.dircmp) …")
    if not os.path.isdir(source_dir) or not os.path.isdir(dest_dir):
        warn("Source or dest directory missing — skipping diff.")
    else:
        dcmp = filecmp.dircmp(source_dir, dest_dir)
        mismatches = _collect_mismatches(dcmp)
        source_only_count = _count_source_only(dcmp)

        if not mismatches:
            ok("Binary diff: all common files are byte-identical (no corruption).")
        else:
            fail(f"Binary diff: {len(mismatches)} file(s) differ between source and dest:")
            for m in mismatches[:10]:
                warn(f"  {m}")
            if len(mismatches) > 10:
                warn(f"  … and {len(mismatches) - 10} more.")

        if source_only_count:
            warn(f"{source_only_count} file(s) exist in source but not in dest "
                 "(mid-copy or SIGKILL victim — will be re-synced on next run).")
        else:
            ok("All source files are present in destination.")

    # (c) Orphan .synctmp files
    status("Scanning for .synctmp orphans …")
    orphans = find_synctmp(dest_dir)
    if orphans:
        warn(f"Found {len(orphans)} .synctmp orphan(s) (expected after SIGKILL):")
        for o in orphans:
            warn(f"  {o}")
        warn("These are harmless stale temp files — delete manually or let "
             "ATST's next startup clean them up if that logic is implemented.")
    else:
        ok("No .synctmp orphan files found.")

    # (d) Restart ATST if command supplied
    if java_cmd:
        status(f"Restarting ATST: {java_cmd}")
        try:
            proc = subprocess.Popen(java_cmd, shell=True)
            time.sleep(5)
            if proc.poll() is None:
                ok(f"ATST restarted successfully (PID {proc.pid}).")
            else:
                fail("ATST exited immediately after restart — check logs.")
        except OSError as e:
            fail(f"Could not start ATST: {e}")
    else:
        warn("--java-cmd not provided — ATST not restarted automatically.")
        warn("Start ATST manually to re-sync any missing/partial files.")

    dashboard_tip("[On restart] ATST loads the journal; files already in dest get "
                  "registry hits and are skipped. Missing files are queued as CREATE tasks.")

def cleanup_test_dirs(source_dir: str, dest_dir: str):
    """
    Removes every subdirectory created by chaos_test.py from both source and dest.
    Safe to run at any time — skips directories that don't exist.
    """
    banner("CLEANUP — Removing all chaos-test artefacts")
    test_dirs = [
        "metadata_storm",
        "zero_copy_scale",
        "deep_tree",
        "perm_test",
        "symloop",
        "hfu_test",
        "clock_skew",
        "sigkill_test",
    ]
    for root in (source_dir, dest_dir):
        for d in test_dirs:
            path = os.path.join(root, d)
            if not os.path.exists(path):
                continue
            # chmod 000 files (from test 4) must be restored before removal
            for dirpath, dirnames, filenames in os.walk(path):
                for fname in filenames:
                    fp = os.path.join(dirpath, fname)
                    try:
                        os.chmod(fp, 0o644)
                    except OSError:
                        pass
            try:
                shutil.rmtree(path)
                ok(f"Removed {path}")
            except OSError as e:
                warn(f"Could not remove {path}: {e}")

    # Remove stale .synctmp files anywhere in dest
    orphans = find_synctmp(dest_dir)
    for o in orphans:
        try:
            os.remove(o)
            ok(f"Removed orphan: {o}")
        except OSError as e:
            warn(f"Could not remove orphan {o}: {e}")

    ok("Cleanup complete.")


def _collect_mismatches(dcmp: filecmp.dircmp, prefix: str = "") -> list[str]:
    """Recursively collect files that differ (content mismatch, not just missing)."""
    result = []
    for f in dcmp.diff_files:
        result.append(os.path.join(prefix, f))
    for sub, sub_dcmp in dcmp.subdirs.items():
        result.extend(_collect_mismatches(sub_dcmp, os.path.join(prefix, sub)))
    return result

def _count_source_only(dcmp: filecmp.dircmp) -> int:
    """Count files that exist in source but not dest."""
    count = len(dcmp.left_only)
    for sub_dcmp in dcmp.subdirs.values():
        count += _count_source_only(sub_dcmp)
    return count


# ══════════════════════════════════════════════════════════════════════════════
# MAIN
# ══════════════════════════════════════════════════════════════════════════════

def main():
    parser = argparse.ArgumentParser(
        description="ATST Chaos Engineering Suite",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__)
    parser.add_argument("--source",   required=True,
                        help="SOURCE directory ATST is monitoring")
    parser.add_argument("--dest",     required=True,
                        help="DESTINATION directory ATST syncs to")
    parser.add_argument("--tests",    default="1,2,3,4,5,6,7,8,9",
                        help="Comma-separated test IDs (default: all)")
    parser.add_argument("--java-cmd", default=None,
                        help="Command to (re)start ATST for test 9, e.g. "
                             "'java -jar target/autosync-3.0.0.jar "
                             "--source /tmp/src --dest /tmp/dst'")
    parser.add_argument("--large-sizes", default="256,512,1024",
                        help="Comma-separated large file sizes in MB for test 2 "
                             "(default: 256,512,1024). Use smaller values on low-disk machines.")
    parser.add_argument("--sigkill-size", type=int, default=512,
                        help="Size in MB of the file used for SIGKILL test (default: 512).")
    parser.add_argument("--cleanup", action="store_true",
                        help="Remove all chaos-test artefacts from source and dest, then exit.")
    args = parser.parse_args()

    source_dir  = os.path.abspath(args.source)
    dest_dir    = os.path.abspath(args.dest)
    large_sizes = [int(x.strip()) for x in args.large_sizes.split(",")]

    if not os.path.isdir(source_dir):
        sys.exit(f"ERROR: source directory does not exist: {source_dir}")
    os.makedirs(dest_dir, exist_ok=True)

    if args.cleanup:
        cleanup_test_dirs(source_dir, dest_dir)
        sys.exit(0)

    tests_to_run = {int(x.strip()) for x in args.tests.split(",")}

    print()
    print(f"{BOLD}╔══════════════════════════════════════════════════════════════╗{RESET}")
    print(f"{BOLD}║   ATST Chaos Engineering Suite                              ║{RESET}")
    print(f"{BOLD}╠══════════════════════════════════════════════════════════════╣{RESET}")
    print(f"{BOLD}║{RESET}   Source  : {source_dir:<49}{BOLD}║{RESET}")
    print(f"{BOLD}║{RESET}   Dest    : {dest_dir:<49}{BOLD}║{RESET}")
    tests_str = ", ".join(str(t) for t in sorted(tests_to_run))
    print(f"{BOLD}║{RESET}   Tests   : {tests_str:<49}{BOLD}║{RESET}")
    print(f"{BOLD}╚══════════════════════════════════════════════════════════════╝{RESET}")
    print()

    warn("DESTRUCTIVE: this script creates, modifies, and deletes files.")
    warn("SIGKILL test (8) will terminate the running ATST JVM process!")
    warn("Run in a dedicated test environment only.")
    print()
    input("  Press ENTER to begin, Ctrl+C to abort …")

    # ── Part 1 ────────────────────────────────────────────────────────────────
    if 1 in tests_to_run:
        test_metadata_storm(source_dir, dest_dir)
    if 2 in tests_to_run:
        test_zero_copy_scale(source_dir, dest_dir, large_sizes_mb=large_sizes)
    if 3 in tests_to_run:
        test_deep_tree(source_dir, dest_dir)

    # ── Part 2 ────────────────────────────────────────────────────────────────
    if 4 in tests_to_run:
        test_eacces(source_dir)
    if 5 in tests_to_run:
        test_symlink_loop(source_dir)
    if 6 in tests_to_run:
        test_high_freq_updates(source_dir, dest_dir)
    if 7 in tests_to_run:
        test_clock_skew(source_dir, dest_dir)

    # ── Part 3 ────────────────────────────────────────────────────────────────
    if 8 in tests_to_run:
        warn("TEST 8 will SIGKILL the live ATST process. The tool will stop.")
        confirm = input("  Type 'kill' to confirm, or ENTER to skip: ").strip()
        if confirm == "kill":
            test_sigkill(source_dir, dest_dir, size_mb=args.sigkill_size)
        else:
            warn("TEST 8 skipped.")
    if 9 in tests_to_run:
        test_post_kill_audit(source_dir, dest_dir, java_cmd=args.java_cmd)

    # ── Summary ───────────────────────────────────────────────────────────────
    banner("ALL SELECTED TESTS COMPLETE")
    print("  Manual verification checklist:")
    print("    □  ATST dashboard shows 0 pending tasks after all tests drain")
    print("    □  No .synctmp files in source or dest tree")
    print("    □  WATCHER log: no OVERFLOW events (tests 1 & 2)")
    print("    □  ERROR log:   PermissionDenied for locked.bin (test 4), no crash")
    print("    □  WATCHER log: no rapid-fire 'Registered subdirectory' spiral (test 5)")
    print("    □  Copy count for hot.txt ≤ ~3 (debounce — test 6)")
    print("    □  No negative-time / ArithmeticException in log (test 7)")
    print("    □  dest/ has no truncated .bin files after SIGKILL (test 8)")
    print("    □  Journal is clean and ATST re-syncs only missing files (test 9)")
    print()


if __name__ == "__main__":
    main()
