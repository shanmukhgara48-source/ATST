#!/usr/bin/env bash
# =============================================================================
#  ATST Setup — Run this ONCE before first use.
#  Builds the project and creates the source/dest folders.
# =============================================================================

set -e  # stop on first error

BLD='\033[1m'; GRN='\033[0;32m'; RED='\033[0;31m'
CYN='\033[0;36m'; YLW='\033[1;33m'; RST='\033[0m'

echo
echo -e "${BLD}${CYN}╔══════════════════════════════════════════════╗${RST}"
echo -e "${BLD}${CYN}║   ATST  —  Setup Script                      ║${RST}"
echo -e "${BLD}${CYN}╚══════════════════════════════════════════════╝${RST}"
echo

# ── 1. Check Java ─────────────────────────────────────────────────────────────
echo -e "  ${YLW}▶${RST}  Checking Java..."
if ! command -v java &>/dev/null; then
    echo -e "  ${RED}✘  Java not found!${RST}"
    echo -e "     Install Java 11+: https://adoptium.net"
    exit 1
fi
JAVA_VER=$(java -version 2>&1 | awk -F '"' '/version/ {print $2}')
echo -e "  ${GRN}✔${RST}  Java found: $JAVA_VER"

# ── 2. Check Maven ────────────────────────────────────────────────────────────
echo -e "  ${YLW}▶${RST}  Checking Maven..."
if ! command -v mvn &>/dev/null; then
    echo -e "  ${RED}✘  Maven not found!${RST}"
    echo -e "     Install with:  brew install maven   (Mac)"
    echo -e "                    sudo apt install maven  (Linux)"
    exit 1
fi
MVN_VER=$(mvn -version 2>&1 | head -1)
echo -e "  ${GRN}✔${RST}  Maven found: $MVN_VER"

# ── 3. Build ──────────────────────────────────────────────────────────────────
echo
echo -e "  ${YLW}▶${RST}  Building project (this may take ~30 seconds)..."
if mvn clean package -q 2>/dev/null; then
    echo -e "  ${GRN}✔${RST}  Build successful → target/auto-backup-sync-tool.jar"
else
    echo -e "  ${RED}✘  Build failed. Run 'mvn clean package' to see errors.${RST}"
    exit 1
fi

# ── 4. Create demo folders ────────────────────────────────────────────────────
echo
echo -e "  ${YLW}▶${RST}  Creating demo folders..."
mkdir -p /tmp/atst-source /tmp/atst-dest
echo -e "  ${GRN}✔${RST}  Source folder : /tmp/atst-source  (drop files here)"
echo -e "  ${GRN}✔${RST}  Dest folder   : /tmp/atst-dest   (backups appear here)"

# ── Done ──────────────────────────────────────────────────────────────────────
echo
echo -e "${BLD}${GRN}  ✔  Setup complete!${RST}"
echo
echo -e "  Next steps:"
echo -e "  ${CYN}1.${RST}  Start the tool :  ${BLD}bash run.sh${RST}"
echo -e "  ${CYN}2.${RST}  Run the demo   :  ${BLD}bash demo_hod.sh${RST}  (in a second terminal)"
echo -e "  ${CYN}3.${RST}  Reset everything: ${BLD}bash reset.sh${RST}"
echo
