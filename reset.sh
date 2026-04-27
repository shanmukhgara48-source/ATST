#!/usr/bin/env bash
# =============================================================================
#  ATST Reset — wipes the demo folders so you can run a clean demo again.
#  Safe to run any time the tool is NOT running.
# =============================================================================

GRN='\033[0;32m'; YLW='\033[1;33m'; BLD='\033[1m'; RST='\033[0m'

echo
echo -e "${YLW}Clearing /tmp/atst-source and /tmp/atst-dest ...${RST}"
rm -rf /tmp/atst-source /tmp/atst-dest
mkdir -p /tmp/atst-source /tmp/atst-dest
echo -e "${GRN}${BLD}✔  Done — both folders are empty and ready.${RST}"
echo
echo -e "  Now start the tool again:  ${BLD}bash run.sh${RST}"
echo
