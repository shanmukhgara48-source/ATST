# ATST — Auto Backup & Sync Tool

A real-time, intelligent file backup system that demonstrates core Operating Systems concepts through a live Electron dashboard. Files are detected, prioritised, deduplicated, and synced automatically the moment they change.

---

## Architecture Overview

ATST is split into two layers:

| Layer | Location | Role |
|-------|----------|------|
| **Java Core Engine** | `/src/main/java/com/autosync/` | OS-level sync engine — NIO WatchService, thread pool, priority queue, retry manager, SHA-256 dedup, write-ahead journal |
| **Electron Dashboard** | `/ATST-Desktop/` | Live React UI — visualises every sync event with OS concept annotations in real time |

---

## OS Concepts Demonstrated

| Concept | Where |
|---------|-------|
| **Interrupt-Driven I/O** | `DirectoryWatcher.java` — NIO WatchService (kqueue/inotify) fires events; no polling loop |
| **Thread Pool** | `ThreadPoolManager.java` — fixed worker pool; main watcher thread stays unblocked |
| **Priority Scheduling** | `SyncTask.java` — CRITICAL (<1 MB) → NORMAL (1–100 MB) → BULK (>100 MB) |
| **Event Debouncing** | `syncEngine.js` — rapid saves within 500 ms window collapsed into one operation |
| **Write-Ahead Journal** | `atomicCopy()` — writes to `.synctmp` first, then renames atomically; crash-safe |
| **SHA-256 Deduplication** | `StateRegistry.java` — hash stored in journal; identical files never re-copied |
| **Exponential Back-off** | `RetryManager.java` — failed ops retry at 1 s → 2 s → 4 s before permanent error |
| **Signal Handling** | `Main.java` — JVM shutdown hook mirrors `sigaction(SIGTERM)` for graceful teardown |

---

## Project Structure

```
ATST/
├── src/main/java/com/autosync/
│   ├── Main.java               # Entry point — init + shutdown hook
│   ├── DirectoryWatcher.java   # NIO WatchService loop + event dispatch
│   ├── ThreadPoolManager.java  # Fixed thread pool + priority queue + I/O semaphore
│   ├── SyncTask.java           # Per-file task with priority classification
│   ├── RetryManager.java       # Exponential back-off retry scheduler
│   ├── StateRegistry.java      # SHA-256 hash journal (mtime + size cache)
│   ├── FileFilter.java         # Regex-based ignore rules
│   ├── ConfigLoader.java       # sync.config parser
│   ├── SyncLogger.java         # Async file + console logger
│   ├── SyncStats.java          # Stats accumulator + periodic printer
│   ├── SyncDashboard.java      # Swing terminal dashboard (headless fallback)
│   └── SyncObserver.java       # Observer interface for GUI updates
├── sync.config                 # Tunable config (thread count, debounce, ignores)
├── pom.xml                     # Maven build
├── run.sh                      # Build + run the Java engine
├── auto_demo.sh                # Automated 13-step test (pass/fail report)
├── hod_live_demo.sh            # Opens Electron dashboard + fires all 13 scenarios
└── logs/                       # Daily rotating sync logs

ATST-Desktop/
├── electron/
│   ├── main.js                 # Electron main process + IPC handlers
│   ├── preload.js              # contextBridge — secure IPC bridge
│   └── sync/
│       ├── syncEngine.js       # Node.js sync engine (chokidar + priority queue)
│       └── runner.js           # Standalone runner (no UI — used by auto_demo.sh)
├── src/
│   ├── App.jsx                 # Root component — IPC listeners + auto-start
│   ├── store/useStore.js       # Zustand global state
│   └── components/
│       ├── NavBar.jsx          # Status bar (IDLE / SYNCING / PAUSED)
│       ├── StatCards.jsx       # Files backed up, currently syncing, uptime
│       ├── ActivityLog.jsx     # Live log with OS concept explanations
│       ├── PathBar.jsx         # Source / destination path display
│       ├── SettingsPanel.jsx   # Config editor (thread count, debounce, etc.)
│       └── QuickActions.jsx    # Start / Pause / Stop buttons
└── package.json
```

---

## Prerequisites

**Java Engine**
- Java 17+
- Maven 3.8+

**Electron Dashboard**
- Node.js 18+
- npm 9+

---

## Quick Start

### Option A — Live Dashboard (recommended for demos)

```bash
# Opens the Electron window and auto-fires all 13 demo scenarios
bash /Users/shanmukhsai/Documents/ATST/hod_live_demo.sh
```

The dashboard auto-starts syncing ~5 seconds after the window opens. Watch file events appear in real time with OS concept annotations.

### Option B — Automated Terminal Test

```bash
# Runs all 13 steps headless and prints a PASS/FAIL report
bash /Users/shanmukhsai/Documents/ATST/auto_demo.sh
```

Expected output: **23/23 PASSED**

### Option C — Java Engine Only

```bash
cd /Users/shanmukhsai/Documents/ATST
bash run.sh
# Then enter source and destination paths when prompted
# Or: java -jar target/auto-backup-sync-tool.jar --source /path/src --dest /path/dst
```

### Option D — Manual Testing with Live Dashboard

1. Start the dashboard:
   ```bash
   bash /Users/shanmukhsai/Documents/ATST/hod_live_demo.sh
   ```
2. Wait for the window to open and status to show **SYNCING**
3. Drop files into `~/Desktop/HOD_Demo/` — changes appear on the dashboard instantly
4. Check the backup at `~/Desktop/HOD_Backup/`

---

## Configuration

Edit `sync.config` and restart to apply:

```properties
thread.pool.size=4          # Worker threads (recommend 2–8)
retry.max.attempts=3        # Max retries before permanent error
debounce.ms=500             # Collapse rapid saves within this window (ms)
stats.interval.seconds=30   # How often to print the stats dashboard
ignore.patterns=.*\.log,.*\.class   # Regex patterns — matched files are skipped
large.file.threshold.mb=10  # Files above this use chunked buffered copy
max.file.size.gb=2          # Files above this are skipped entirely
```

**Files always ignored** (hardcoded): `.env`, `.tmp`, `.log`, `.lock`, `.DS_Store`, `Thumbs.db`, hidden files (dot-prefix)

---

## Demo Scenarios

All 13 scenarios are fired automatically by `hod_live_demo.sh` and `auto_demo.sh`:

| Step | Scenario | OS Concepts Shown |
|------|----------|-------------------|
| 1 | Python file created | Interrupt I/O, Thread Pool, Priority Scheduling |
| 2 | C file created | Interrupt I/O, Thread Pool, Priority Scheduling |
| 3 | Java file created | Interrupt I/O, Thread Pool, Priority Scheduling |
| 4 | Text report created | Interrupt I/O, Thread Pool, Priority Scheduling |
| 5 | Report edited | Event Debouncing, Write-Ahead Journal, SHA-256 Dedup |
| 6 | CSV spreadsheet | Interrupt I/O, Thread Pool, Priority Scheduling |
| 7 | HTML file | Interrupt I/O, Thread Pool, Priority Scheduling |
| 8 | JSON config | Interrupt I/O, Thread Pool, Priority Scheduling |
| 9 | Nested folders (PhD thesis) | Recursive directory sync |
| 10 | 6 files simultaneously | Thread Pool burst handling |
| 11 | Sensitive files (.env, .tmp, .log, .lock) | FileFilter — correctly IGNORED |
| 12 | 10 rapid saves in 1 second | Event Debouncing — only final version synced |
| 13 | File deletion | File System Ops — backup cleaned up automatically |

---

## How the Activity Log Works

Each sync operation generates two log entries:

**Action entry** (file being processed):
```
→  bubble_sort.py  Backing up new file
   Interrupt-Driven I/O — WatchService fired CREATE event
   Thread Pool — task handed to free worker thread
   Priority Scheduling — <1 MB = CRITICAL priority
```

**Success entry** (sync complete):
```
✓  bubble_sort.py  backed up successfully · 312 B
   Write-Ahead Journal — written atomically via .synctmp rename
   SHA-256 Deduplication — hash stored; re-copy skipped if unchanged
```

---

## Tech Stack

| Component | Technology |
|-----------|-----------|
| Core sync engine | Java 17, NIO WatchService, ExecutorService |
| Desktop UI | Electron 31, React 18, Tailwind CSS |
| File watching (Node layer) | chokidar 3 (wraps kqueue/FSEvents/inotify) |
| State management | Zustand 4 |
| Build tools | Maven 3, Vite 5 |
| Hashing | SHA-256 (Java `MessageDigest` / Node `crypto`) |

---

## Author

**Shanmukh Sai** — Department of Computer Science
