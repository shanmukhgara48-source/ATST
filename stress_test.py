#!/usr/bin/env python3
"""
ATST Stress Test Suite
======================
Run this while ATST is monitoring SOURCE_DIR → DEST_DIR.

Usage:
  python3 stress_test.py --source /tmp/atst_src --dest /tmp/atst_dst

Tests:
  1. Flood:   1 000 tiny files created rapidly to overwhelm DirectoryWatcher
  2. Crash:   large file written incrementally; script is killed mid-write
              (simulated by truncating a partial file into the source dir)
  3. Touch:   mtime bumped without content change — forces SHA-256 fallback
              to prove the registry doesn't incorrectly skip the copy
"""

import argparse
import os
import random
import shutil
import string
import subprocess
import sys
import tempfile
import time

# ── Helpers ───────────────────────────────────────────────────────────────────

def banner(title):
    print()
    print("=" * 60)
    print(f"  {title}")
    print("=" * 60)

def status(msg):
    print(f"  [*] {msg}")

def ok(msg):
    print(f"  [✓] {msg}")

def warn(msg):
    print(f"  [!] {msg}")

def rand_name(prefix="", ext=".txt"):
    suffix = "".join(random.choices(string.ascii_lowercase, k=8))
    return f"{prefix}{suffix}{ext}"

# ── Test 1: Flood ─────────────────────────────────────────────────────────────

def test_flood(source_dir, count=1000, burst_size=50, delay_between_bursts=0.05):
    """
    Creates `count` tiny files in rapid bursts.

    Expected ATST behaviour:
      - DirectoryWatcher should process all CREATE events (possibly debounced
        for files that arrive within 500 ms of each other with the same name).
      - No events should be lost (no OVERFLOW under 1 000 files).
      - Worker queue depth should spike then drain.
    """
    banner(f"TEST 1 — FLOOD: {count} files in bursts of {burst_size}")
    flood_dir = os.path.join(source_dir, "flood")
    os.makedirs(flood_dir, exist_ok=True)
    status(f"Writing to: {flood_dir}")

    created = 0
    start = time.time()
    for i in range(0, count, burst_size):
        for j in range(burst_size):
            name = os.path.join(flood_dir, f"flood_{i+j:05d}.txt")
            with open(name, "w") as f:
                # Small random content so SHA-256 dedup doesn't collapse them
                f.write(f"file {i+j} content " + "".join(
                    random.choices(string.ascii_letters, k=32)))
            created += 1
        time.sleep(delay_between_bursts)   # tiny pause to let OS deliver events

    elapsed = time.time() - start
    ok(f"Created {created} files in {elapsed:.2f}s "
       f"({created / elapsed:.0f} files/sec)")
    ok("Watch ATST dashboard — queue depth should spike then reach 0.")

# ── Test 2: Simulated Crash / Partial File ────────────────────────────────────

def test_partial_file(source_dir, size_mb=50):
    """
    Simulates a crash mid-transfer:
      1. Writes a full file (source) → ATST copies it normally.
      2. Waits for ATST to finish.
      3. Replaces the source with a TRUNCATED version of the same name.
         ATST receives a MODIFY event and must detect the partial content
         (mtime changed → registry miss; size changed → SHA-256 skipped;
         copy is performed, overwriting destination with partial file).

    Then check:
      - No .synctmp orphan files in dest dir.
      - Destination file matches the truncated source, not old full file.
    """
    banner(f"TEST 2 — CRASH SIMULATION: {size_mb} MB file, then truncated")
    crash_file = os.path.join(source_dir, "crash_test.bin")

    # Step 1: write the full file
    full_size = size_mb * 1024 * 1024
    status(f"Writing {size_mb} MB source file …")
    with open(crash_file, "wb") as f:
        f.write(os.urandom(full_size))
    ok(f"Full file written ({full_size:,} bytes). Waiting 3s for ATST to copy …")
    time.sleep(3)

    # Step 2: truncate to half — simulates a crash that produced a partial file
    half_size = full_size // 2
    status(f"Truncating source to {half_size:,} bytes (half) to simulate crash …")
    with open(crash_file, "r+b") as f:
        f.truncate(half_size)
    ok("Truncated. ATST should detect MODIFY and re-copy (no .synctmp orphan).")
    time.sleep(2)

    # Step 3: look for orphan temp files in dest
    dest_dir_path = os.path.join(source_dir, "..", "atst_dst")  # rough guess
    orphans = []
    for root, _, files in os.walk(source_dir):
        orphans += [f for f in files if f.endswith(".synctmp")]
    if orphans:
        warn(f"FOUND {len(orphans)} orphan .synctmp file(s): {orphans}")
        warn("This means ATST's rollback did not clean up after a failed copy!")
    else:
        ok("No .synctmp orphan files found in source tree.")

# ── Test 3: mtime Touch (SHA-256 Fallback) ────────────────────────────────────

def test_mtime_touch(source_dir, dest_dir):
    """
    Touches a file (bumps mtime, zero content change).

    Expected ATST behaviour:
      - Registry lookup: mtime changed → cache MISS (correct).
      - SHA-256 of source == SHA-256 of dest → SKIP logged.
      - Destination file NOT overwritten (bytes-transferred unchanged).

    If ATST incorrectly treats a mtime-only change as a content change and
    overwrites the file, the bytes-transferred counter will increment
    unnecessarily — check the dashboard.
    """
    banner("TEST 3 — MTIME TOUCH: bump mtime, no content change")
    touch_dir = os.path.join(source_dir, "touch_test")
    os.makedirs(touch_dir, exist_ok=True)

    # Create a stable file
    touch_file = os.path.join(touch_dir, "stable.txt")
    content = "This content will never change. " * 64   # ~2 KB
    with open(touch_file, "w") as f:
        f.write(content)
    status("Created stable file. Waiting 2s for ATST to copy it …")
    time.sleep(2)

    # Now just touch (update mtime only)
    status("Touching file (mtime only, content unchanged) …")
    os.utime(touch_file, None)   # sets atime+mtime to now
    ok("Touch done. ATST should log 'SKIP Identical content (SHA-256 match)'.")
    ok("Bytes-transferred should NOT increase on the dashboard.")
    time.sleep(1)

    # Second touch — verify registry re-checks correctly after a skip
    status("Second touch …")
    os.utime(touch_file, None)
    ok("Second touch done. Expect another SKIP entry, no copy.")

# ── Test 4: Rapid Modify Churn (Debounce Validation) ─────────────────────────

def test_debounce_churn(source_dir, cycles=20, interval_ms=100):
    """
    Writes to the same file rapidly within the debounce window.

    Expected ATST behaviour:
      - Multiple MODIFY events for the same file within 500 ms are debounced
        to a single copy task.
      - Final destination content matches the LAST write.
    """
    banner(f"TEST 4 — DEBOUNCE CHURN: {cycles} rapid writes, {interval_ms}ms apart")
    churn_file = os.path.join(source_dir, "churn.txt")
    last_content = None
    for i in range(cycles):
        last_content = f"write #{i:04d} at {time.time():.3f}\n"
        with open(churn_file, "w") as f:
            f.write(last_content)
        time.sleep(interval_ms / 1000)

    ok(f"Done with {cycles} writes. Last content: {last_content.strip()!r}")
    ok("Destination should eventually converge to this value (verify manually).")

# ── Test 5: Large-Directory Delete Storm ──────────────────────────────────────

def test_delete_storm(source_dir):
    """
    Creates 200 files then deletes them all at once.

    Expected ATST behaviour:
      - All DELETE events processed (HIGH priority — always dequeued first).
      - StateRegistry entries evicted for each deleted file (cache invalidation).
      - No ghost files left in destination.
    """
    banner("TEST 5 — DELETE STORM: create 200 files, then delete all")
    del_dir = os.path.join(source_dir, "delete_storm")
    os.makedirs(del_dir, exist_ok=True)

    status("Creating 200 files …")
    for i in range(200):
        p = os.path.join(del_dir, f"del_{i:03d}.dat")
        with open(p, "wb") as f:
            f.write(os.urandom(512))   # 512 B each
    ok("200 files created. Waiting 2s for ATST to sync them …")
    time.sleep(2)

    status("Deleting entire directory …")
    shutil.rmtree(del_dir)
    ok("Deleted. ATST should log 200 DELETE events at HIGH priority.")
    ok("Check: no files should remain in dest/delete_storm after drain.")

# ── Main ──────────────────────────────────────────────────────────────────────

def main():
    parser = argparse.ArgumentParser(description="ATST Stress Test Suite")
    parser.add_argument("--source", required=True,
                        help="SOURCE directory ATST is monitoring")
    parser.add_argument("--dest",   required=True,
                        help="DESTINATION directory ATST syncs to")
    parser.add_argument("--tests",  default="1,2,3,4,5",
                        help="Comma-separated test IDs to run (default: all)")
    args = parser.parse_args()

    source_dir = os.path.abspath(args.source)
    dest_dir   = os.path.abspath(args.dest)

    if not os.path.isdir(source_dir):
        sys.exit(f"ERROR: source dir does not exist: {source_dir}")

    tests_to_run = {int(x.strip()) for x in args.tests.split(",")}

    print()
    print("╔══════════════════════════════════════════════════╗")
    print("║   ATST Stress Test Suite                        ║")
    print(f"║   Source : {source_dir:<37}║")
    print(f"║   Dest   : {dest_dir:<37}║")
    print("╚══════════════════════════════════════════════════╝")
    print()
    warn("Make sure ATST is already running before starting tests.")
    input("  Press ENTER to begin …")

    if 1 in tests_to_run:
        test_flood(source_dir)
    if 2 in tests_to_run:
        test_partial_file(source_dir)
    if 3 in tests_to_run:
        test_mtime_touch(source_dir, dest_dir)
    if 4 in tests_to_run:
        test_debounce_churn(source_dir)
    if 5 in tests_to_run:
        test_delete_storm(source_dir)

    banner("ALL SELECTED TESTS COMPLETE")
    print("  Manual checks:")
    print("    □ Dashboard shows 0 pending tasks after drain")
    print("    □ No .synctmp files in source or dest tree")
    print("    □ SHA-256 SKIP logged for Test 3")
    print("    □ Debounce SKIP for Test 4 (single copy per churn burst)")
    print("    □ dest/delete_storm directory is gone (Test 5)")
    print()

if __name__ == "__main__":
    main()
