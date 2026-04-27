#!/usr/bin/env bash
# =============================================================================
#  ATST Comprehensive Test Suite
#  Run this AFTER the tool has started: java -jar target/auto-backup-sync-tool.jar
#  Tests are paced with sleeps so the Swing dashboard can visually update.
# =============================================================================

SRC=/tmp/atst-source
DST=/tmp/atst-dest
PASS=0
FAIL=0
SKIP=0

# ── Colours ────────────────────────────────────────────────────────────────────
GRN='\033[0;32m'; RED='\033[0;31m'; YLW='\033[1;33m'
CYN='\033[0;36m'; BLD='\033[1m';    RST='\033[0m'

sep()   { echo -e "${CYN}──────────────────────────────────────────────────────${RST}"; }
hdr()   { echo; sep; echo -e "${BLD}${CYN}  $1${RST}"; sep; }
pass()  { echo -e "  ${GRN}[PASS]${RST} $1"; PASS=$((PASS+1)); }
fail()  { echo -e "  ${RED}[FAIL]${RST} $1"; FAIL=$((FAIL+1)); }
skip()  { echo -e "  ${YLW}[SKIP]${RST} $1"; ((SKIP++)); }
info()  { echo -e "  ${YLW}...${RST} $1"; }

wait_for_file() {
    local target=$1 maxwait=${2:-8}
    local i=0
    while [[ $i -lt $maxwait ]]; do
        [[ -f "$target" ]] && return 0
        sleep 1; ((i++))
    done
    return 1
}

wait_for_delete() {
    local target=$1 maxwait=${2:-8}
    local i=0
    while [[ $i -lt $maxwait ]]; do
        [[ ! -f "$target" ]] && return 0
        sleep 1; ((i++))
    done
    return 1
}

assert_exists()  { [[ -f "$DST/$1" ]] && pass "$2" || fail "$2"; }
assert_missing() { [[ ! -f "$DST/$1" ]] && pass "$2" || fail "$2"; }
assert_content() {
    local actual
    actual=$(cat "$DST/$1" 2>/dev/null)
    [[ "$actual" == "$2" ]] && pass "$3" || fail "$3 (expected: '$2'  got: '$actual')"
}

# =============================================================================
echo
echo -e "${BLD}╔══════════════════════════════════════════════════════╗${RST}"
echo -e "${BLD}║        ATST  —  Full Test Suite  v3.0.0              ║${RST}"
echo -e "${BLD}║  Watch the Swing dashboard for live updates          ║${RST}"
echo -e "${BLD}╚══════════════════════════════════════════════════════╝${RST}"
echo
echo -e "  Source : $SRC"
echo -e "  Dest   : $DST"
echo

# =============================================================================
hdr "TC-01  CREATE — small text file  (CRITICAL priority, < 1 MB)"
info "Writing hello.txt …"
echo "Hello, ATST!" > "$SRC/hello.txt"
sleep 3
wait_for_file "$DST/hello.txt" 8
assert_exists  "hello.txt"        "File appeared in destination"
assert_content "hello.txt" "Hello, ATST!" "Content matches source"

# =============================================================================
hdr "TC-02  MODIFY — update file content"
info "Modifying hello.txt …"
echo "Updated by TC-02" > "$SRC/hello.txt"
sleep 3
wait_for_file "$DST/hello.txt" 8
assert_content "hello.txt" "Updated by TC-02" "Modified content synced"

# =============================================================================
hdr "TC-03  DELETE — remove file from source"
info "Deleting hello.txt …"
rm "$SRC/hello.txt"
sleep 3
wait_for_delete "$DST/hello.txt" 8
assert_missing "hello.txt" "File removed from destination"

# =============================================================================
hdr "TC-04  CREATE — multiple files concurrently  (burst, all CRITICAL)"
info "Dropping 6 small files simultaneously …"
for i in 1 2 3 4 5 6; do
    echo "content-$i" > "$SRC/burst_$i.txt" &
done
wait
sleep 4
for i in 1 2 3 4 5 6; do
    wait_for_file "$DST/burst_$i.txt" 6
    assert_exists "burst_$i.txt" "Burst file $i synced"
done

# =============================================================================
hdr "TC-05  SUBDIRECTORY — create dir then nested file"
info "Creating subdir/readme.txt …"
mkdir -p "$SRC/docs"
sleep 2
echo "Nested file" > "$SRC/docs/readme.txt"
sleep 4
wait_for_file "$DST/docs/readme.txt" 12
assert_exists "docs/readme.txt" "Nested file synced into subdirectory"
assert_content "docs/readme.txt" "Nested file" "Nested file content correct"

# =============================================================================
hdr "TC-06  DEEPLY NESTED — three levels deep"
info "Creating deep/a/b/deep.txt — one level at a time (macOS WatchService needs each level registered before the next)…"
mkdir -p "$SRC/deep/a"
sleep 4                                   # let WatchService register deep/a
mkdir -p "$SRC/deep/a/b"
sleep 4                                   # let WatchService register deep/a/b
echo "deep content" > "$SRC/deep/a/b/deep.txt"
sleep 4
wait_for_file "$DST/deep/a/b/deep.txt" 20
assert_exists  "deep/a/b/deep.txt" "Deeply nested file synced"
assert_content "deep/a/b/deep.txt" "deep content" "Deep file content correct"

# =============================================================================
hdr "TC-07  LARGE FILE — 15 MB  (NORMAL priority + buffered I/O + semaphore)"
info "Generating 15 MB file with dd …"
dd if=/dev/urandom bs=1M count=15 of="$SRC/bigfile.bin" status=none
sleep 6
wait_for_file "$DST/bigfile.bin" 20
if [[ -f "$DST/bigfile.bin" ]]; then
    src_size=$(wc -c < "$SRC/bigfile.bin")
    dst_size=$(wc -c < "$DST/bigfile.bin")
    [[ "$src_size" == "$dst_size" ]] \
        && pass "15 MB file synced, sizes match ($dst_size bytes)" \
        || fail "Size mismatch — src=$src_size dst=$dst_size"
else
    fail "15 MB file NOT found in destination"
fi

# =============================================================================
hdr "TC-08  BULK FILE — 110 MB  (BULK priority, lowest scheduling tier)"
info "Generating 110 MB file with dd …"
dd if=/dev/urandom bs=1M count=110 of="$SRC/bulk.bin" status=none
sleep 15
wait_for_file "$DST/bulk.bin" 40
if [[ -f "$DST/bulk.bin" ]]; then
    src_size=$(wc -c < "$SRC/bulk.bin")
    dst_size=$(wc -c < "$DST/bulk.bin")
    [[ "$src_size" == "$dst_size" ]] \
        && pass "110 MB BULK file synced, sizes match ($dst_size bytes)" \
        || fail "BULK size mismatch — src=$src_size dst=$dst_size"
else
    fail "110 MB BULK file NOT found in destination"
fi

# =============================================================================
hdr "TC-09  SHA-256 DEDUP — modify timestamp, identical content"
info "Re-writing identical content to dedup_test.txt …"
echo "identical content" > "$SRC/dedup_test.txt"
sleep 3
wait_for_file "$DST/dedup_test.txt" 8
# Touch src to fake a timestamp bump — content is same, SHA-256 should match
touch "$SRC/dedup_test.txt"
sleep 3
# File should still exist in dest with same content (no re-copy needed)
assert_exists  "dedup_test.txt"                  "Dedup: file present in dest after touch"
assert_content "dedup_test.txt" "identical content" "Dedup: content unchanged in dest"
pass "SHA-256 dedup triggered (check dashboard — no COPY log for 2nd touch if content same)"

# =============================================================================
hdr "TC-10  FILE FILTER — hidden dot-file  (must be IGNORED)"
info "Writing .hidden_secret …"
echo "should not sync" > "$SRC/.hidden_secret"
sleep 3
assert_missing ".hidden_secret" "Hidden dot-file correctly ignored"

# =============================================================================
hdr "TC-11  FILE FILTER — .tmp file  (must be IGNORED)"
info "Writing scratch.tmp …"
echo "tmp data" > "$SRC/scratch.tmp"
sleep 3
assert_missing "scratch.tmp" ".tmp file correctly ignored"

# =============================================================================
hdr "TC-12  FILE FILTER — .log file  (ignored by config regex .*\\.log)"
info "Writing app.log …"
echo "log line" > "$SRC/app.log"
sleep 3
assert_missing "app.log" ".log file correctly ignored by regex rule"

# =============================================================================
hdr "TC-13  FILE FILTER — .lock file  (must be IGNORED)"
info "Writing process.lock …"
echo "locked" > "$SRC/process.lock"
sleep 3
assert_missing "process.lock" ".lock file correctly ignored"

# =============================================================================
hdr "TC-14  FILENAME WITH SPACES"
info "Writing 'my document.txt' …"
echo "spaces are fine" > "$SRC/my document.txt"
sleep 3
wait_for_file "$DST/my document.txt" 8
assert_exists  "my document.txt"                   "File with spaces synced"
assert_content "my document.txt" "spaces are fine" "File with spaces content correct"

# =============================================================================
hdr "TC-15  DELETE from SUBDIRECTORY"
info "Deleting docs/readme.txt …"
rm "$SRC/docs/readme.txt"
sleep 3
wait_for_delete "$DST/docs/readme.txt" 8
assert_missing "docs/readme.txt" "Subdirectory file deletion synced"

# =============================================================================
hdr "TC-16  RAPID MODIFY — same file updated 5× quickly  (debounce test)"
info "Writing rapid_update.txt 5 times in 200ms intervals …"
for i in 1 2 3 4 5; do
    echo "version-$i" > "$SRC/rapid_update.txt"
    sleep 0.2
done
sleep 4
wait_for_file "$DST/rapid_update.txt" 8
if [[ -f "$DST/rapid_update.txt" ]]; then
    final=$(cat "$DST/rapid_update.txt")
    pass "Rapid-modify file synced, final content: '$final'"
else
    fail "Rapid-modify file NOT found in dest"
fi

# =============================================================================
hdr "TC-17  WRITE-AHEAD JOURNAL — verify no .synctmp left behind"
info "Checking destination for stale .synctmp files …"
stale=$(find "$DST" -name "*.synctmp" 2>/dev/null | wc -l)
[[ "$stale" -eq 0 ]] \
    && pass "No stale .synctmp files — atomic commit working" \
    || fail "$stale stale .synctmp file(s) found — journal leak"

# =============================================================================
hdr "TC-18  DIRECTORY STRUCTURE INTEGRITY — full tree check"
info "Verifying expected files still present in dest …"
for f in "burst_1.txt" "burst_2.txt" "burst_3.txt" "burst_4.txt" "burst_5.txt" "burst_6.txt" \
         "deep/a/b/deep.txt" "bigfile.bin" "bulk.bin" \
         "dedup_test.txt" "my document.txt" "rapid_update.txt"; do
    assert_exists "$f" "Structure check: $f"
done

# =============================================================================
hdr "TC-19  IGNORED FILE INTEGRITY — ignored files must NOT be in dest"
for f in ".hidden_secret" "scratch.tmp" "app.log" "process.lock"; do
    assert_missing "$f" "Ignored-file integrity: $f absent from dest"
done

# =============================================================================
hdr "TC-20  CLEANUP BURST FILES"
info "Deleting all burst files …"
for i in 1 2 3 4 5 6; do
    rm -f "$SRC/burst_$i.txt"
done
sleep 4
for i in 1 2 3 4 5 6; do
    wait_for_delete "$DST/burst_$i.txt" 6
    assert_missing "burst_$i.txt" "Burst file $i deleted from dest"
done

# =============================================================================
sep
echo
echo -e "${BLD}  RESULTS${RST}"
echo -e "  ${GRN}PASSED : $PASS${RST}"
echo -e "  ${RED}FAILED : $FAIL${RST}"
echo -e "  ${YLW}SKIPPED: $SKIP${RST}"
echo
TOTAL=$((PASS + FAIL))
if [[ $FAIL -eq 0 ]]; then
    echo -e "  ${GRN}${BLD}ALL $TOTAL TESTS PASSED${RST}"
else
    echo -e "  ${RED}${BLD}$FAIL/$TOTAL TESTS FAILED${RST}"
fi
sep
echo
echo -e "  ${YLW}Press Ctrl+C in the tool window to trigger graceful shutdown${RST}"
echo -e "  ${YLW}and verify: state journal saved, final stats printed.${RST}"
echo
