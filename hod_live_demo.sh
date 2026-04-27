#!/usr/bin/env bash
# =============================================================================
#  ATST  —  HOD Live Dashboard Demo
#  Opens the Electron dashboard, auto-starts sync, fires 13 real-world
#  file scenarios one by one so the HOD can watch the dashboard live.
#
#  Usage:  bash hod_live_demo.sh
# =============================================================================

DESKTOP_DIR="/Users/shanmukhsai/Documents/ATST-Desktop"
SRC="$HOME/Desktop/HOD_Demo"
DST="$HOME/Desktop/HOD_Backup"

BLD='\033[1m'; RST='\033[0m'
GRN='\033[0;32m'; RED='\033[0;31m'; YLW='\033[1;33m'
CYN='\033[0;36m'; MGN='\033[0;35m'; WHT='\033[1;37m'

step() {
  echo
  echo -e "${BLD}${MGN}━━━  STEP $1  —  $2  ${RST}"
}
info() { echo -e "  ${YLW}▶${RST}  $1"; }
ok()   { echo -e "  ${GRN}✔${RST}  $1"; }

# ── Pre-flight ───────────────────────────────────────────────────────────────
clear
echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║   ATST  —  HOD Live Dashboard Demo                      ║${RST}"
echo -e "${BLD}${CYN}║   Dashboard opens  →  auto-starts  →  watch it live!    ║${RST}"
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
echo

if [[ ! -d "$DESKTOP_DIR/node_modules" ]]; then
  echo -e "  ${RED}✘${RST}  node_modules missing — run: cd $DESKTOP_DIR && npm install"
  exit 1
fi

# ── Reset demo folders ───────────────────────────────────────────────────────
info "Resetting HOD_Demo and HOD_Backup..."
rm -rf "$SRC" "$DST"
mkdir -p "$SRC" "$DST"
ok "Folders ready"

# ── Launch Electron dashboard with auto-demo flag ────────────────────────────
info "Launching ATST dashboard (auto-sync will start in ~5 seconds)..."
cd "$DESKTOP_DIR" || exit 1
ATST_AUTO_DEMO=1 npm run dev > /tmp/atst_electron.log 2>&1 &
ELECTRON_PID=$!
cd - > /dev/null

echo -e "  ${GRN}✔${RST}  Dashboard launching... (PID $ELECTRON_PID)"
echo
echo -e "  ${WHT}Watch the Electron window — it will auto-start syncing!${RST}"
echo -e "  ${YLW}(Vite starts in ~3s, Electron window opens in ~5s)${RST}"
echo

# Wait for Electron to be up and sync to auto-start
sleep 9

# ── 13 Demo Steps ────────────────────────────────────────────────────────────

step 1 "Python Source Code (.py)"
info "Student submits bubble_sort.py..."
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
sleep 3

step 2 "C Source Code (.c)"
info "Student submits linked_list.c..."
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
sleep 3

step 3 "Java Source Code (.java)"
info "Student submits Student.java (OOP assignment)..."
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
sleep 3

step 4 "Department Report (.txt)"
info "HOD saves Annual_Report_2024.txt..."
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
sleep 3

step 5 "Live Edit — update propagation"
info "HOD appends budget data to the report..."
cat >> "$SRC/Annual_Report_2024.txt" << 'EOF'

BUDGET SUMMARY
==============
Q1 Allocation : 1,20,000
Q2 Allocation :   98,500
Q3 Allocation : 1,05,000
Status        : APPROVED
EOF
sleep 4

step 6 "CSV Spreadsheet (.csv)"
info "Faculty uploads student_marks.csv..."
cat > "$SRC/student_marks.csv" << 'EOF'
Roll No,Name,OS,DBMS,Networks,Maths,Total,Grade
21CS001,Arun Kumar,85,90,78,92,345,A+
21CS002,Priya Sharma,72,68,80,75,295,B+
21CS003,Rahul Verma,91,88,95,89,363,A+
21CS004,Sneha Patel,65,70,60,72,267,B
21CS005,Shanmukh Sai,95,92,98,96,381,A+
EOF
sleep 3

step 7 "HTML Web Page (.html)"
info "Student submits web assignment..."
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
sleep 3

step 8 "JSON Config File (.json)"
info "Developer saves config.json..."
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
sleep 3

step 9 "Nested Folders — PhD Thesis Chapters"
info "PhD student organises thesis..."
mkdir -p "$SRC/PhD_Thesis/Chapter1"
mkdir -p "$SRC/PhD_Thesis/Chapter2"
sleep 1
echo "Chapter 1: Introduction to Distributed File Sync Systems
This chapter introduces real-time file synchronisation using OS-level
primitives like inotify, kqueue, and thread pools." \
    > "$SRC/PhD_Thesis/Chapter1/chapter1.txt"
echo "Chapter 2: Literature Review
Survey of existing tools: rsync, inotifywait, watchdog.
ATST improves on these with priority scheduling and SHA-256 dedup." \
    > "$SRC/PhD_Thesis/Chapter2/chapter2.txt"
sleep 4

step 10 "Burst — 6 Students Submit Simultaneously"
info "6 students upload lab assignments at once..."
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
print("Top:", s.peek()); print("Popped:", s.pop())
EOF
done
info "6 files written simultaneously — watch Thread Pool tags on dashboard!"
sleep 5

step 11 "Sensitive Files — IGNORED by engine"
info "Writing .env, .tmp, .log, .lock — these must NOT appear in backup..."
echo "db_password=admin123"  > "$SRC/.env"
echo "temp build data"       > "$SRC/build.tmp"
echo "app crash trace"       > "$SRC/error.log"
echo "session token data"    > "$SRC/session.lock"
sleep 4
info "No entries for these files should appear in the dashboard log!"

step 12 "Debounce — 10 Rapid Saves in 1 Second"
info "10x Ctrl+S within 1 second — only the FINAL version syncs once..."
for v in 1 2 3 4 5 6 7 8 9 10; do
    echo "// Draft version $v — $(date +%T)" > "$SRC/notes.txt"
    sleep 0.1
done
info "Only ONE sync entry should appear in the dashboard for notes.txt!"
sleep 5

step 13 "Delete Propagation"
info "Deleting Annual_Report_2024.txt and bubble_sort.py from source..."
rm -f "$SRC/Annual_Report_2024.txt"
rm -f "$SRC/bubble_sort.py"
sleep 4
info "Delete events should appear in dashboard — files removed from backup too!"

# ── Done ─────────────────────────────────────────────────────────────────────
echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║   All 13 demo steps fired!                              ║${RST}"
echo -e "${BLD}${CYN}║   Check the ATST dashboard for live results.            ║${RST}"
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
echo
echo -e "  ${WHT}HOD_Backup is at:${RST}  $DST"
echo -e "  ${YLW}Press Ctrl+C here or close the dashboard window when done.${RST}"
echo

# Keep script alive so Electron keeps running until user quits
wait $ELECTRON_PID 2>/dev/null || true
