#!/usr/bin/env bash
# Screenshot of the Recita window only (Linux, X11 or XWayland), without the desktop's screen-sharing dialog. Usage: shot.sh <file.png>
# Don't use the MCP take_screenshot on KDE/Wayland: it asks for screen sharing again and again and freezes the app meanwhile.
set -eu
for id in $(xprop -root _NET_CLIENT_LIST | sed 's/.*# //; s/,//g'); do
  if xprop -id "$id" WM_NAME _NET_WM_NAME 2>/dev/null | grep -q '"Recita (v'; then
    rm -f "$1"
    ffmpeg -loglevel error -y -f x11grab -window_id "$((id))" -i "${DISPLAY:-:0}" -frames:v 1 "$1" 2>/dev/null || true
    [ -s "$1" ] || { echo "capture failed (a dialog is open, or the window is hidden/minimised: xprop -id $((id)) _NET_WM_STATE)" >&2; exit 1; }
    echo "$1"; exit 0
  fi
done
echo "no Recita window found" >&2; exit 1
