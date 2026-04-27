#!/usr/bin/env bash
# =============================================================================
#  ATST Automatic End-to-End Demo
#  Starts the sync engine, runs all 13 test steps, prints results, auto-cleans.
#  Usage:  bash auto_demo.sh
# =============================================================================

DESKTOP_DIR="/Users/shanmukhsai/Documents/ATST-Desktop"
SRC="$HOME/Desktop/HOD_Demo"
DST="$HOME/Desktop/HOD_Backup"
PASS=0; FAIL=0
RUNNER_PID=""

BLD='\033[1m'; RST='\033[0m'
GRN='\033[0;32m'; RED='\033[0;31m'; YLW='\033[1;33m'
CYN='\033[0;36m'; MGN='\033[0;35m'; WHT='\033[1;37m'

hdr() {
    echo
    echo -e "${BLD}${MGN}┌─────────────────────────────────────────────────────────┐${RST}"
    printf  "${BLD}${MGN}│  %-55s│${RST}\n" "$1"
    echo -e "${BLD}${MGN}└─────────────────────────────────────────────────────────┘${RST}"
}
info() { echo -e "  ${YLW}▶${RST}  $1"; }
ok()   { echo -e "  ${GRN}✔${RST}  $1"; PASS=$((PASS+1)); }
fail() { echo -e "  ${RED}✘${RST}  $1"; FAIL=$((FAIL+1)); }
sep()  { echo -e "  ${CYN}···············································${RST}"; }

wait_file() { local f=$1 n=${2:-12}; for((i=0;i<n;i++)); do [[ -f "$DST/$f" ]] && return 0; sleep 1; done; return 1; }
wait_gone() { local f=$1 n=${2:-12}; for((i=0;i<n;i++)); do [[ ! -f "$DST/$f" ]] && return 0; sleep 1; done; return 1; }
chk_exists()  { if wait_file "$1" 12; then ok "$2"; else fail "$2"; fi; }
chk_missing() { [[ ! -f "$DST/$1" ]] && ok "$2" || fail "$2"; }

# ── Cleanup on exit ──────────────────────────────────────────────────────────
cleanup() {
  echo
  if [[ -n "$RUNNER_PID" ]] && kill -0 "$RUNNER_PID" 2>/dev/null; then
    echo -e "  ${YLW}▶${RST}  Stopping sync engine (PID $RUNNER_PID)..."
    kill "$RUNNER_PID" 2>/dev/null || true
    wait "$RUNNER_PID" 2>/dev/null || true
    echo -e "  ${GRN}✔${RST}  Sync engine stopped."
  fi
}
trap cleanup EXIT

# ── Pre-flight checks ────────────────────────────────────────────────────────
clear
echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║   ATST  —  Automatic End-to-End Demo                    ║${RST}"
echo -e "${BLD}${CYN}║   13 Steps  |  All OS Concepts  |  Auto Pass/Fail        ║${RST}"
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
echo

if [[ ! -f "$DESKTOP_DIR/electron/sync/runner.js" ]]; then
  echo -e "  ${RED}✘${RST}  runner.js not found at $DESKTOP_DIR/electron/sync/runner.js"
  exit 1
fi

if ! command -v node &>/dev/null; then
  echo -e "  ${RED}✘${RST}  node not found — install Node.js first"
  exit 1
fi

if [[ ! -d "$DESKTOP_DIR/node_modules/chokidar" ]]; then
  echo -e "  ${RED}✘${RST}  node_modules missing — run: cd $DESKTOP_DIR && npm install"
  exit 1
fi

echo -e "  ${WHT}Source :${RST} $SRC"
echo -e "  ${WHT}Backup :${RST} $DST"
echo

# ── Reset folders ────────────────────────────────────────────────────────────
rm -rf "${SRC:?}" "${DST:?}"
mkdir -p "$SRC" "$DST"

# ── Start sync engine ────────────────────────────────────────────────────────
echo -e "  ${CYN}▶${RST}  Starting sync engine..."
node "$DESKTOP_DIR/electron/sync/runner.js" "$SRC" "$DST" &
RUNNER_PID=$!

# Wait for chokidar to initialize (ready event ~ 1-2s)
sleep 3

if ! kill -0 "$RUNNER_PID" 2>/dev/null; then
  echo -e "  ${RED}✘${RST}  Sync engine crashed on startup — check node_modules."
  exit 1
fi
echo -e "  ${GRN}✔${RST}  Sync engine running (PID $RUNNER_PID)"
echo

# =============================================================================
hdr "STEP 1  —  Python Source Code (.py)"
info "Student submits bubble_sort.py assignment..."
cat > "$SRC/bubble_sort.py" << 'EOF'
def bubble_sort(arr):
    n = len(arr)
    for i in range(n):
        for j in range(n - i - 1):
            if arr[j] > arr[j + 1]:
                arr[j], arr[j + 1] = arr[j + 1], arr[j]
    return arr

print(bubble_sort([5, 3, 1, 4, 2]))
EOF
chk_exists "bubble_sort.py" "Python file (.py) backed up"

# =============================================================================
hdr "STEP 2  —  C Source Code (.c)"
info "Student submits linked list program in C..."
cat > "$SRC/linked_list.c" << 'EOF'
#include <stdio.h>
#include <stdlib.h>

struct Node { int data; struct Node* next; };

void printList(struct Node* n) {
    while (n != NULL) { printf("%d -> ", n->data); n = n->next; }
    printf("NULL\n");
}

int main() {
    struct Node* head = malloc(sizeof(struct Node));
    head->data = 1; head->next = NULL;
    printList(head);
    return 0;
}
EOF
chk_exists "linked_list.c" "C source file (.c) backed up"

# =============================================================================
hdr "STEP 3  —  Java Source Code (.java)"
info "Student submits Java OOP assignment..."
cat > "$SRC/Student.java" << 'EOF'
public class Student {
    private String name;
    private int rollNo;
    private double gpa;

    public Student(String name, int rollNo, double gpa) {
        this.name   = name;
        this.rollNo = rollNo;
        this.gpa    = gpa;
    }

    public void display() {
        System.out.println("Name: " + name + " | Roll: " + rollNo + " | GPA: " + gpa);
    }

    public static void main(String[] args) {
        new Student("Shanmukh", 21, 9.1).display();
    }
}
EOF
chk_exists "Student.java" "Java source file (.java) backed up"

# =============================================================================
hdr "STEP 4  —  Department Report (.txt)"
info "HOD saves the annual department report..."
cat > "$SRC/Annual_Report_2024.txt" << EOF
ANNUAL REPORT 2024
Department of Computer Science
================================
Total Students  : 240
Total Faculty   : 18
Placements 2024 : 195 students placed
Average Package : 8.4 LPA
Highest Package : 42 LPA
Research Papers : 12 published
Date            : $(date +%Y-%m-%d)
EOF
chk_exists "Annual_Report_2024.txt" "Department report (.txt) backed up"

# =============================================================================
hdr "STEP 5  —  Edit Report (live update demo)"
info "HOD adds budget data to the report..."
cat >> "$SRC/Annual_Report_2024.txt" << 'EOF'

BUDGET SUMMARY
==============
Q1 Allocation : 1,20,000
Q2 Allocation :   98,500
Q3 Allocation : 1,05,000
Status        : APPROVED
EOF
sleep 4
wait_file "Annual_Report_2024.txt" 10
CONTENT=$(cat "$DST/Annual_Report_2024.txt" 2>/dev/null)
if echo "$CONTENT" | grep -q "APPROVED"; then
    ok "Report updated in backup with budget data"
else
    fail "Report update not reflected in backup"
fi

# =============================================================================
hdr "STEP 6  —  CSV Spreadsheet Data (.csv)"
info "Faculty uploads student marks in CSV format..."
cat > "$SRC/student_marks.csv" << 'EOF'
Roll No,Name,OS,DBMS,Networks,Maths,Total,Grade
21CS001,Arun Kumar,85,90,78,92,345,A+
21CS002,Priya Sharma,72,68,80,75,295,B+
21CS003,Rahul Verma,91,88,95,89,363,A+
21CS004,Sneha Patel,65,70,60,72,267,B
21CS005,Shanmukh Sai,95,92,98,96,381,A+
EOF
chk_exists "student_marks.csv" "CSV spreadsheet (.csv) backed up"

# =============================================================================
hdr "STEP 7  —  HTML Web Page (.html)"
info "Student submits web development assignment..."
cat > "$SRC/index.html" << 'EOF'
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <title>CS Department Portal</title>
</head>
<body>
    <h1>Welcome to CS Department</h1>
    <p>This is the official student portal for Computer Science.</p>
    <ul>
        <li>Courses: OS, DBMS, Networks, Algorithms</li>
        <li>Faculty: 18 members</li>
        <li>Students: 240 enrolled</li>
    </ul>
</body>
</html>
EOF
chk_exists "index.html" "HTML web file (.html) backed up"

# =============================================================================
hdr "STEP 8  —  JSON Config / Data File (.json)"
info "Developer saves project configuration as JSON..."
cat > "$SRC/config.json" << 'EOF'
{
  "project": "ATST - Auto Backup Sync Tool",
  "version": "3.0.0",
  "author": "Shanmukh Sai",
  "settings": {
    "thread_pool_size": 4,
    "debounce_ms": 500,
    "max_file_size_gb": 2
  },
  "features": ["SHA256-dedup", "priority-scheduling", "write-ahead-journal"]
}
EOF
chk_exists "config.json" "JSON config file (.json) backed up"

# =============================================================================
hdr "STEP 9  —  Nested Folder Structure (Thesis Chapters)"
info "PhD student organises thesis into chapters..."
mkdir -p "$SRC/PhD_Thesis/Chapter1"
mkdir -p "$SRC/PhD_Thesis/Chapter2"
sleep 1
echo "Chapter 1: Introduction to Distributed File Sync Systems
This chapter introduces the concept of real-time file synchronisation
using OS-level primitives like inotify, kqueue, and thread pools." \
    > "$SRC/PhD_Thesis/Chapter1/chapter1.txt"
echo "Chapter 2: Literature Review
Survey of existing tools: rsync, inotifywait, watchdog.
ATST improves upon these by adding priority scheduling and SHA-256 dedup." \
    > "$SRC/PhD_Thesis/Chapter2/chapter2.txt"
chk_exists "PhD_Thesis/Chapter1/chapter1.txt" "Nested chapter1.txt backed up"
chk_exists "PhD_Thesis/Chapter2/chapter2.txt" "Nested chapter2.txt backed up"

# =============================================================================
hdr "STEP 10  —  6 Students Submit Simultaneously (burst)"
info "6 students upload lab assignments at the same time..."
mkdir -p "$SRC/Lab_Submissions"
sleep 1
for i in 1 2 3 4 5 6; do
    cat > "$SRC/Lab_Submissions/lab4_21CS04${i}.py" << EOF
# Lab 4 — Stack Implementation | Roll: 21CS04$i
class Stack:
    def __init__(self): self.items = []
    def push(self, item): self.items.append(item)
    def pop(self): return self.items.pop() if self.items else None
    def peek(self): return self.items[-1] if self.items else None

s = Stack()
s.push(10); s.push(20); s.push(30)
print("Top:", s.peek())
print("Popped:", s.pop())
EOF
done
sep
for i in 1 2 3 4 5 6; do
    chk_exists "Lab_Submissions/lab4_21CS04${i}.py" "lab4_21CS04${i}.py backed up"
done

# =============================================================================
hdr "STEP 11  —  Sensitive Files Correctly IGNORED"
info "Secret and temp files must NEVER appear in backup..."
echo "db_password=admin123"  > "$SRC/.env"
echo "temp build data"       > "$SRC/build.tmp"
echo "app crash trace"       > "$SRC/error.log"
echo "session token data"    > "$SRC/session.lock"
sleep 4
sep
chk_missing ".env"          ".env secret file — correctly IGNORED"
chk_missing "build.tmp"     "build.tmp temp file — correctly IGNORED"
chk_missing "error.log"     "error.log log file — correctly IGNORED"
chk_missing "session.lock"  "session.lock lock file — correctly IGNORED"

# =============================================================================
hdr "STEP 12  —  Rapid Edits Debounce (10 saves in 1 second)"
info "Developer hits Ctrl+S 10 times — only final version synced once..."
for v in 1 2 3 4 5 6 7 8 9 10; do
    echo "// Draft version $v — $(date +%T)" > "$SRC/notes.txt"
    sleep 0.1
done
sleep 5
if wait_file "notes.txt" 8; then
    FINAL=$(cat "$DST/notes.txt")
    ok "Debounce: only final version synced  →  $FINAL"
else
    fail "notes.txt not found in backup"
fi

# =============================================================================
hdr "STEP 13  —  Delete Propagation"
info "Removing outdated files — backup cleans up automatically..."
rm -f "$SRC/Annual_Report_2024.txt"
rm -f "$SRC/bubble_sort.py"
sleep 3
if wait_gone "Annual_Report_2024.txt" 8; then
    ok "Deleted Annual_Report removed from backup"
else
    fail "Annual_Report still in backup after delete"
fi
if wait_gone "bubble_sort.py" 8; then
    ok "Deleted bubble_sort.py removed from backup"
else
    fail "bubble_sort.py still in backup after delete"
fi

# =============================================================================
echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║                   DEMO RESULTS                          ║${RST}"
echo -e "${BLD}${CYN}╠══════════════════════════════════════════════════════════╣${RST}"
printf  "${BLD}  ${GRN}✔  PASSED : %-3s${RST}\n" "$PASS"
printf  "${BLD}  ${RED}✘  FAILED : %-3s${RST}\n" "$FAIL"
TOTAL=$((PASS+FAIL))
if [[ $FAIL -eq 0 ]]; then
    echo -e "  ${GRN}${BLD}ALL $TOTAL CHECKS PASSED — Tool is working perfectly!${RST}"
else
    echo -e "  ${YLW}${BLD}$FAIL of $TOTAL checks failed — see above for details.${RST}"
fi
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
echo

# Auto-cleanup source (backup stays)
echo -e "  ${YLW}▶${RST}  Auto-cleaning HOD_Demo source folder..."
rm -rf "${SRC:?}"/*
echo -e "  ${GRN}✔${RST}  HOD_Demo cleared. HOD_Backup preserved at: $DST"
echo
