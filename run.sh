#!/usr/bin/env bash
# =============================================================================
#  ATST Run — starts the Auto Backup & Sync Tool with default demo folders.
#  Usage:  bash run.sh
#          bash run.sh --source /my/folder --dest /my/backup
# =============================================================================

BLD='\033[1m'; GRN='\033[0;32m'; RED='\033[0;31m'
CYN='\033[0;36m'; YLW='\033[1;33m'; RST='\033[0m'

JAR="$(dirname "$0")/target/auto-backup-sync-tool.jar"
SRC=/Users/shanmukhsai/Desktop/HOD_Demo
DST=/Users/shanmukhsai/Desktop/HOD_Backup

# Allow custom source/dest via --source / --dest flags
EXTRA_ARGS=()
while [[ $# -gt 0 ]]; do
    case $1 in
        --source) SRC="$2"; shift 2 ;;
        --dest)   DST="$2";  shift 2 ;;
        *) EXTRA_ARGS+=("$1"); shift ;;
    esac
done

# ── Check jar ─────────────────────────────────────────────────────────────────
if [[ ! -f "$JAR" ]]; then
    echo -e "${RED}✘  JAR not found. Run 'bash setup.sh' first!${RST}"
    exit 1
fi

# ── Create dirs if missing ────────────────────────────────────────────────────
mkdir -p "$SRC" "$DST"

echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║   ATST  —  Auto Backup & Sync Tool v3.0.0   ║${RST}"
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════╝${RST}"
echo
echo -e "  ${GRN}Source${RST} (watch folder) : $SRC"
echo -e "  ${GRN}Dest${RST}   (backup folder): $DST"
echo
echo -e "  ${YLW}TIP:${RST} Open a second terminal and run:  bash demo_hod.sh"
echo -e "  ${YLW}TIP:${RST} Press Ctrl+C to stop cleanly."
echo

java -jar "$JAR" --source "$SRC" --dest "$DST" "${EXTRA_ARGS[@]}"
