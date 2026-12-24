#!/usr/bin/env bash
# Build the display firmware and flash it.
#
#   ./flash.sh build                          compile only
#   ./flash.sh usb [port]                     over USB (needed once, to enable wireless updates)
#   ./flash.sh ota [display]                  over WiFi, from a computer on the home network
#   ./flash.sh ota [display] --via user@pi    over WiFi through the Pi, from anywhere on the tailnet
#
# [display] is an IP address or hostname, default flight-display.local.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SKETCH="$HERE/flight_radar_display"
OUT="$HERE/build"     # git-ignored: the binary contains your credentials
FQBN="esp32:esp32:esp32s3:PSRAM=opi,FlashSize=4M,PartitionScheme=min_spiffs,CDCOnBoot=cdc"
OTA_HOST_PORT=45454   # the display connects back to this port on the sending machine

die() { echo "error: $*" >&2; exit 1; }
usage() { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }

mode="${1:-}"; [ $# -gt 0 ] && shift
target="" via=""
while [ $# -gt 0 ]; do
  case "$1" in
    --via) [ $# -ge 2 ] || usage; via="$2"; shift 2 ;;
    -*)    usage ;;
    *)     target="$1"; shift ;;
  esac
done
case "$mode" in build|usb|ota) ;; *) usage ;; esac

CLI="$(command -v arduino-cli || true)"
[ -n "$CLI" ] || CLI="/Applications/Arduino IDE.app/Contents/Resources/app/lib/backend/resources/arduino-cli"
[ -x "$CLI" ] || die "arduino-cli not found; install it or the Arduino IDE"
[ -f "$SKETCH/config.h" ] || die "missing config.h; copy config.h.example"

"$CLI" compile --fqbn "$FQBN" --build-path "$OUT" "$SKETCH"
BIN="$OUT/flight_radar_display.ino.bin"

if [ "$mode" = usb ]; then
  port="${target:-$(ls /dev/cu.usbmodem* /dev/ttyACM* 2>/dev/null | head -1 || true)}"
  [ -n "$port" ] || die "no USB port found; plug in the display, hold BOOT, tap RESET, release BOOT"
  "$CLI" upload --fqbn "$FQBN" --input-dir "$OUT" --port "$port" "$SKETCH"
fi

if [ "$mode" = ota ]; then
  target="${target:-flight-display.local}"
  pass="$(sed -n 's/^#define OTA_PASSWORD *"\(.*\)".*/\1/p' "$SKETCH/config.h")"
  [ -n "$pass" ] || die "OTA_PASSWORD is not set in config.h"
  espota="$(ls -d "$HOME"/Library/Arduino15/packages/esp32/hardware/esp32/*/tools/espota.py \
                  "$HOME"/.arduino15/packages/esp32/hardware/esp32/*/tools/espota.py 2>/dev/null | tail -1 || true)"
  [ -n "$espota" ] || die "espota.py not found; is the esp32 board package installed?"
  args=(-i "$target" -P "$OTA_HOST_PORT" -a "$pass" -t 20 -r)

  if [ -z "$via" ]; then
    python3 "$espota" "${args[@]}" -f "$BIN"
  else
    dir="$(ssh "$via" 'mktemp -d /tmp/flight-ota.XXXXXX')"
    case "$dir" in /tmp/flight-ota.??????) ;; *) die "unexpected answer from $via: $dir" ;; esac
    trap 'ssh "$via" "rm -rf $dir"' EXIT   # don't leave credentials on the Pi
    scp -q "$BIN" "$espota" "$via:$dir/"
    ssh "$via" "python3 $dir/espota.py $(printf '%q ' "${args[@]}") -f $dir/$(basename "$BIN")"
  fi
  echo "Done. The display restarts by itself."
fi
