# ATST — Quick Start Guide for Students

## What is this?

**Auto Backup & Sync Tool** — drop a file into a "source" folder and it
instantly appears in a "backup" folder, even inside sub-folders.  
It demonstrates core OS concepts: thread pools, semaphores, file-system
interrupts, SHA-256 deduplication, debouncing, and write-ahead journaling.

---

## 3-Step Setup (do this once)

### Step 1 — Build the project
```bash
bash setup.sh
```
This checks for Java/Maven, compiles the code, and creates the demo folders.

### Step 2 — Start the tool
```bash
bash run.sh
```
A Swing dashboard opens. Keep this terminal running.

### Step 3 — Run the demo (open a second terminal)
```bash
bash demo_hod.sh
```
Runs 10 real-world scenarios and shows you the live results.

---

## Folder Layout

| Folder | Purpose |
|--------|---------|
| `/tmp/atst-source` | **Drop files here** — the tool watches this folder |
| `/tmp/atst-dest`   | **Backups appear here** automatically |

---

## How to Use It Manually

With the tool running (`bash run.sh`), open another terminal and try:

```bash
# Create a file — watch it appear in /tmp/atst-dest
echo "hello world" > /tmp/atst-source/test.txt

# Edit a file — the backup updates instantly
echo "updated content" > /tmp/atst-source/test.txt

# Delete a file — it's removed from the backup too
rm /tmp/atst-source/test.txt

# Create a subfolder — files inside sync automatically
mkdir /tmp/atst-source/myproject
echo "main code" > /tmp/atst-source/myproject/main.py
```

---

## Reset Between Demos

```bash
bash reset.sh
```
Clears both folders. Re-run `bash run.sh` to start fresh.

---

## What Gets Ignored (by design)

The tool skips files that shouldn't be backed up:

| Pattern | Reason |
|---------|--------|
| `.env`, `.hidden` (dot-files) | May contain secrets |
| `*.tmp` | Temporary files |
| `*.log` | Log files (configurable) |
| `*.lock` | Lock files |

---

## Change Settings

Edit [`sync.config`](sync.config) — no recompile needed, just restart `run.sh`:

```properties
thread.pool.size=4        # how many files sync in parallel
debounce.ms=500           # ms to wait before syncing a rapid-edit file
large.file.threshold.mb=10  # files above this size use buffered copy
```

---

## Use Custom Folders

```bash
bash run.sh --source /path/to/your/folder --dest /path/to/backup
```

---

## Stop the Tool

Press **Ctrl+C** in the `run.sh` terminal.  
The tool saves a state journal so the next run skips files that haven't changed.

---

## Troubleshooting

| Problem | Fix |
|---------|-----|
| `JAR not found` | Run `bash setup.sh` first |
| `Java not found` | Install Java 11+: `brew install openjdk` (Mac) |
| `Maven not found` | Install Maven: `brew install maven` (Mac) |
| File didn't sync | Check the file isn't ignored (see table above) |
| Dashboard didn't open | Tool still works — check terminal for log output |
| Want a clean slate | Run `bash reset.sh` |

---

## Files in This Project

```
run.sh          ← START HERE  (runs the tool)
setup.sh        ← Build the project (run once)
reset.sh        ← Wipe demo folders
demo_hod.sh     ← 10-scenario demo for presentation
run_tests.sh    ← Full 20-test automated test suite
sync.config     ← Tweak settings here
src/            ← Java source code
```

---

## OS Concepts Demonstrated

| Concept | Where |
|---------|-------|
| **Thread Pool** | `ThreadPoolManager.java` — 4 worker threads |
| **Semaphore (I/O throttle)** | `ThreadPoolManager.java` — limits concurrent large-file copies |
| **Priority Scheduling** | `SyncTask.java` — CRITICAL / NORMAL / BULK tiers |
| **NIO WatchService (inotify/kqueue)** | `DirectoryWatcher.java` — interrupt-driven, not polling |
| **Event Debouncing** | `DirectoryWatcher.java` — collapses rapid saves into one sync |
| **SHA-256 Deduplication** | `SyncTask.java` — skips re-copy if content unchanged |
| **Write-Ahead Journal** | `StateRegistry.java` — atomic commit, crash-safe |
| **Signal Handler (SIGINT)** | `Main.java` — graceful shutdown on Ctrl+C |
