#!/bin/bash
# Mutiny OS kiosk: shows the dashboard full-screen on the Pi's display.
#
# Ways back to the Raspberry Pi desktop:
#   * Settings → Wi-Fi & updates → "Exit to Raspberry Pi desktop"
#   * plug in a keyboard and press Alt+F4
#   * put a file called  mutiny-safe-mode  on the SD card's boot partition (readable from any computer):
#     the Pi then starts to the desktop instead (delete the file to go back to normal)
#   * if the dashboard's browser crashes 3 times in 2 minutes, it stops trying and stays on the desktop
# The "Mutiny OS" icon on the desktop (or a restart) starts the dashboard again.

M="$HOME/mutiny"
if [ "$1" = "--boot" ] && { [ -e /boot/firmware/mutiny-safe-mode ] || [ -e /boot/mutiny-safe-mode ]; }; then
  echo "safe mode: staying on the desktop"; exit 0
fi
rm -f "$M/stay-on-desktop"

exec 9>"$M/kiosk.lock"
flock -n 9 || exit 0            # already running

BROWSER=$(command -v chromium-browser || command -v chromium)
[ -n "$BROWSER" ] || { echo "Chromium is not installed"; exit 1; }

# wait for the Mutiny host (it starts at boot)
for i in $(seq 1 40); do
  curl -s -o /dev/null http://127.0.0.1:8737/api/status && break
  sleep 1
done

crashes=()
while true; do
  rm -f "$M/restart-kiosk"
  "$BROWSER" --kiosk "http://127.0.0.1:8737/?embed" \
    --user-data-dir="$M/mutiny-chromium" \
    --noerrdialogs --disable-infobars --no-first-run --disable-session-crashed-bubble --hide-crash-restore-bubble \
    --disable-features=Translate --check-for-update-interval=31536000 \
    --overscroll-history-navigation=0 --disable-pinch --password-store=basic \
    >>"$M/kiosk.log" 2>&1
  code=$?
  [ -e "$M/stay-on-desktop" ] && exit 0      # "Exit to Raspberry Pi desktop"
  [ -e "$M/restart-kiosk" ] && continue       # the host switched versions: start again
  [ $code -eq 0 ] && exit 0                   # closed on purpose (Alt+F4)
  now=$(date +%s); recent=()
  for t in "${crashes[@]}"; do [ $((now - t)) -lt 120 ] && recent+=("$t"); done
  crashes=("${recent[@]}" "$now")
  if [ ${#crashes[@]} -ge 3 ]; then
    echo "$(date): browser crashed 3 times in 2 minutes; staying on the desktop" >>"$M/kiosk.log"
    exit 0
  fi
  sleep 3
done
