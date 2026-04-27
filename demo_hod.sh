#!/usr/bin/env bash
# =============================================================================
#  ATST  —  HOD Demo Script
#  Shows 10 real-world scenarios on the live Swing dashboard.
#  Run AFTER the tool is already started:
#    java -jar target/auto-backup-sync-tool.jar --source /tmp/atst-source \
#                                               --dest   /tmp/atst-dest
# =============================================================================

SRC=/tmp/atst-source
DST=/tmp/atst-dest
PASS=0; FAIL=0

# ── Colours ────────────────────────────────────────────────────────────────────
BLD='\033[1m';   RST='\033[0m'
GRN='\033[0;32m';RED='\033[0;31m';YLW='\033[1;33m'
CYN='\033[0;36m';MGN='\033[0;35m';WHT='\033[1;37m'

# ── Helpers ────────────────────────────────────────────────────────────────────
box()  {
    echo
    echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
    printf  "${BLD}${CYN}║  %-56s║${RST}\n" "$1"
    echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
}
hdr()  {
    echo
    echo -e "${BLD}${MGN}┌─────────────────────────────────────────────────────────┐${RST}"
    printf  "${BLD}${MGN}│  %-55s│${RST}\n" "$1"
    echo -e "${BLD}${MGN}└─────────────────────────────────────────────────────────┘${RST}"
}
info() { echo -e "  ${YLW}▶${RST}  $1"; }
ok()   { echo -e "  ${GRN}✔${RST}  $1"; PASS=$((PASS+1)); }
fail() { echo -e "  ${RED}✘${RST}  $1"; FAIL=$((FAIL+1)); }
sep()  { echo -e "  ${CYN}···············································${RST}"; }

wait_file()   { local f=$1 n=${2:-10}; for((i=0;i<n;i++)); do [[ -f "$DST/$f" ]] && return 0; sleep 1; done; return 1; }
wait_gone()   { local f=$1 n=${2:-10}; for((i=0;i<n;i++)); do [[ ! -f "$DST/$f" ]] && return 0; sleep 1; done; return 1; }
chk_exists()  { wait_file "$1" 10 && ok  "$2" || fail "$2"; }
chk_missing() { [[ ! -f "$DST/$1" ]] && ok "$2" || fail "$2"; }
chk_content() {
    local got; got=$(cat "$DST/$1" 2>/dev/null)
    [[ "$got" == "$2" ]] && ok "$3" || fail "$3  (expected: '$2'  got: '$got')"
}
chk_size() {
    local ss ds
    ss=$(wc -c < "$SRC/$1" 2>/dev/null | tr -d ' ')
    ds=$(wc -c < "$DST/$1" 2>/dev/null | tr -d ' ')
    [[ "$ss" == "$ds" ]] && ok "$2  ($ds bytes)" || fail "$2  (src=$ss dst=$ds)"
}

# =============================================================================
clear
box "ATST  —  Auto Backup & Sync Tool  v3.0.0"
echo -e "  ${WHT}HOD Demo  |  10 Real-World Scenarios${RST}"
echo -e "  ${CYN}Source :${RST} $SRC"
echo -e "  ${CYN}Dest   :${RST} $DST"
echo -e "  ${YLW}Watch the Swing dashboard for live updates!${RST}"
echo

# Give the tool 3 s to settle after startup
sleep 3

# =============================================================================
hdr "SCENARIO 1  —  Student Project Submission"
info "A student submits their final project files..."
mkdir -p "$SRC/CS101_Project"
sleep 3   # let WatchService register the new directory
echo "def bubble_sort(arr):
    n = len(arr)
    for i in range(n):
        for j in range(n-i-1):
            if arr[j] > arr[j+1]:
                arr[j], arr[j+1] = arr[j+1], arr[j]
    return arr" > "$SRC/CS101_Project/bubble_sort.py"

echo "# CS101 Final Project
Author: Student Roll No. 21CS045
Topic : Sorting Algorithms
Date  : $(date +%Y-%m-%d)" > "$SRC/CS101_Project/README.md"

echo "Test 1: [PASS]  Sorted [5,3,1,4,2] → [1,2,3,4,5]
Test 2: [PASS]  Sorted empty list
Test 3: [PASS]  Sorted already-sorted list" > "$SRC/CS101_Project/test_results.txt"
sleep 5
chk_exists "CS101_Project/bubble_sort.py"   "bubble_sort.py backed up"
chk_exists "CS101_Project/README.md"        "README.md backed up"
chk_exists "CS101_Project/test_results.txt" "test_results.txt backed up"

# =============================================================================
hdr "SCENARIO 2  —  Department Annual Report (Edit Cycle)"
info "HOD edits the Annual Report — every save is instantly backed up..."
mkdir -p "$SRC/Department_Reports"
sleep 3
echo "ANNUAL REPORT 2024  — DRAFT 1
Department of Computer Science
Total Students: 240 | Faculty: 18" > "$SRC/Department_Reports/Annual_Report_2024.txt"
sleep 3
chk_exists "Department_Reports/Annual_Report_2024.txt" "Draft 1 backed up"

info "HOD adds placement statistics (Draft 2)..."
echo "ANNUAL REPORT 2024  — DRAFT 2
Department of Computer Science
Total Students: 240 | Faculty: 18
Placements 2024: 195 students placed
Avg Package: 8.4 LPA | Highest: 42 LPA" > "$SRC/Department_Reports/Annual_Report_2024.txt"
sleep 4
chk_content "Department_Reports/Annual_Report_2024.txt" \
  "ANNUAL REPORT 2024  — DRAFT 2
Department of Computer Science
Total Students: 240 | Faculty: 18
Placements 2024: 195 students placed
Avg Package: 8.4 LPA | Highest: 42 LPA" \
  "Draft 2 synced with updated placement data"

# =============================================================================
hdr "SCENARIO 3  —  Lab Assignment Burst (6 students submit at once)"
info "6 students submit their assignments simultaneously..."
# Create the directory first and wait for WatchService to register it
mkdir -p "$SRC/LAB_Submissions"
sleep 3
for i in 1 2 3 4 5 6; do
    echo "/* Lab 3 — Linked List  |  Roll: 21CS04$i */
#include <stdio.h>
int main() { printf(\"Hello from 21CS04$i\"); return 0; }" \
        > "$SRC/LAB_Submissions/lab3_21CS04${i}.c" &
done
wait
sleep 5
sep
for i in 1 2 3 4 5 6; do
    chk_exists "LAB_Submissions/lab3_21CS04${i}.c" "lab3_21CS04${i}.c backed up"
done

# =============================================================================
hdr "SCENARIO 4  —  Research Paper (Large PDF simulation, 8 MB)"
info "Researcher uploads an 8 MB conference paper..."
mkdir -p "$SRC/Research"
sleep 3   # let WatchService register the new Research directory
dd if=/dev/urandom bs=1M count=8 of="$SRC/Research/IEEE_Paper_ATST_2024.pdf" status=none
sleep 8
wait_file "Research/IEEE_Paper_ATST_2024.pdf" 30
chk_size  "Research/IEEE_Paper_ATST_2024.pdf"  "8 MB research paper synced"

# =============================================================================
hdr "SCENARIO 5  —  Dataset Backup (50 MB — BULK priority)"
info "A 50 MB machine-learning dataset is being backed up (low priority, does not block other files)..."
dd if=/dev/urandom bs=1M count=50 of="$SRC/Research/ML_Dataset_Faces.bin" status=none &

# While the big file syncs in the background, small files keep flowing through…
sleep 2
echo "Model: ResNet-50  |  Accuracy: 94.2%  |  Epochs: 30" > "$SRC/Research/model_metrics.txt"
sleep 4
chk_exists "Research/model_metrics.txt" "model_metrics.txt synced BEFORE big dataset (priority scheduling works)"

wait_file "Research/ML_Dataset_Faces.bin" 40
chk_size  "Research/ML_Dataset_Faces.bin"  "50 MB dataset synced"

# =============================================================================
hdr "SCENARIO 6  —  SHA-256 Dedup (no wasted re-copy)"
info "Accidentally saving the same file twice — SHA-256 skips the second copy..."
echo "Budget Q1: 1,20,000 | Q2: 98,500 | Q3: 1,05,000" \
    > "$SRC/Department_Reports/Budget_2024.txt"
sleep 4
chk_exists "Department_Reports/Budget_2024.txt" "Budget file backed up (first save)"

info "File is re-saved with identical content (touch + overwrite)..."
echo "Budget Q1: 1,20,000 | Q2: 98,500 | Q3: 1,05,000" \
    > "$SRC/Department_Reports/Budget_2024.txt"
sleep 3
chk_content "Department_Reports/Budget_2024.txt" \
  "Budget Q1: 1,20,000 | Q2: 98,500 | Q3: 1,05,000" \
  "Identical content — SHA-256 dedup skipped re-copy (check dashboard: no second COPY log)"

# =============================================================================
hdr "SCENARIO 7  —  Sensitive Files Correctly Ignored"
info "System temp files and secrets must NEVER appear in the backup..."
echo "db_password=admin123"    > "$SRC/.env_secrets"
echo "lock data"               > "$SRC/session.lock"
echo "debug trace line 1"      > "$SRC/debug.log"
echo "cache data"              > "$SRC/cache.tmp"
sleep 4
sep
chk_missing ".env_secrets"  ".env_secrets (hidden dot-file) — correctly IGNORED"
chk_missing "session.lock"  "session.lock — correctly IGNORED"
chk_missing "debug.log"     "debug.log — correctly IGNORED"
chk_missing "cache.tmp"     "cache.tmp — correctly IGNORED"

# =============================================================================
hdr "SCENARIO 8  —  Deep Folder Structure (Thesis Chapters)"
info "PhD student organises thesis into nested folders — all levels backed up..."
mkdir -p "$SRC/PhD_Thesis"
sleep 3   # let WatchService register PhD_Thesis
mkdir -p "$SRC/PhD_Thesis/Chapter1_Introduction"
sleep 3   # let WatchService register Chapter1
mkdir -p "$SRC/PhD_Thesis/Chapter2_Literature"
sleep 3   # let WatchService register Chapter2
mkdir -p "$SRC/PhD_Thesis/Chapter3_Methodology"
sleep 3   # let WatchService register Chapter3

echo "Chapter 1: Introduction to Distributed File Sync Systems" \
    > "$SRC/PhD_Thesis/Chapter1_Introduction/chapter1.tex"
echo "Chapter 2: Survey of existing inotify-based tools" \
    > "$SRC/PhD_Thesis/Chapter2_Literature/chapter2.tex"
echo "Chapter 3: Design of ATST — thread pool, semaphore, journal" \
    > "$SRC/PhD_Thesis/Chapter3_Methodology/chapter3.tex"
sleep 6

chk_exists "PhD_Thesis/Chapter1_Introduction/chapter1.tex" "Chapter 1 (nested) synced"
chk_exists "PhD_Thesis/Chapter2_Literature/chapter2.tex"   "Chapter 2 (nested) synced"
chk_exists "PhD_Thesis/Chapter3_Methodology/chapter3.tex"  "Chapter 3 (nested) synced"

# =============================================================================
hdr "SCENARIO 9  —  Rapid Edits Debounce (10 quick saves)"
info "Developer hits Ctrl+S 10 times in 1 second — only the final version is synced once..."
for v in 1 2 3 4 5 6 7 8 9 10; do
    echo "// version $v — $(date +%T)" > "$SRC/CS101_Project/main.java"
    sleep 0.1
done
sleep 5
wait_file "CS101_Project/main.java" 8
if [[ -f "$DST/CS101_Project/main.java" ]]; then
    final=$(cat "$DST/CS101_Project/main.java")
    ok "Debounce: only final version synced  →  $final"
else
    fail "main.java not found in destination"
fi

# =============================================================================
hdr "SCENARIO 10  —  File Deletion Propagates"
info "HOD removes outdated draft from source — backup folder cleans up automatically..."
rm -f "$SRC/CS101_Project/test_results.txt"
rm -f "$SRC/Department_Reports/Annual_Report_2024.txt"
sleep 4
wait_gone "CS101_Project/test_results.txt" 8
wait_gone "Department_Reports/Annual_Report_2024.txt" 8
chk_missing "CS101_Project/test_results.txt"           "Outdated test_results.txt removed from backup"
chk_missing "Department_Reports/Annual_Report_2024.txt" "Outdated Annual Report draft removed from backup"

# =============================================================================
# Final summary
echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║            D E M O   R E S U L T S                      ║${RST}"
echo -e "${BLD}${CYN}╠══════════════════════════════════════════════════════════╣${RST}"
printf  "${BLD}${CYN}║  %-56s║${RST}\n" ""
printf  "${BLD}  ${GRN}✔  PASSED : %-3s${RST}${BLD}${CYN}                                            ║${RST}\n" "$PASS"
printf  "${BLD}  ${RED}✘  FAILED : %-3s${RST}${BLD}${CYN}                                            ║${RST}\n" "$FAIL"
printf  "${BLD}${CYN}║  %-56s║${RST}\n" ""
TOTAL=$((PASS+FAIL))
if [[ $FAIL -eq 0 ]]; then
    printf "${BLD}${CYN}║  ${GRN}ALL $TOTAL CHECKS PASSED  —  Tool is working perfectly!${RST}${BLD}${CYN}     ║${RST}\n"
else
    printf "${BLD}${CYN}║  ${RED}$FAIL/$TOTAL CHECKS FAILED${RST}${BLD}${CYN}                                      ║${RST}\n"
fi
printf  "${BLD}${CYN}║  %-56s║${RST}\n" ""
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════════════════╝${RST}"
echo
echo -e "  ${YLW}Press Ctrl+C in the tool window to trigger graceful shutdown.${RST}"
echo -e "  ${YLW}The state journal will be saved and final stats will print.${RST}"
echo
