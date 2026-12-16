#!/usr/bin/env bash
# Linux (PipeWire) virtual microphone for run 19. The app's Java Sound lists only ALSA devices, plus "[default]" (pipewire-alsa), which follows
# PipeWire's default source. So `up` creates a real virtual source "e2e_mic" (pw-loopback; players write to its input sink "e2e_mic_in") and
# makes it the DEFAULT SOURCE for the run; `down` restores the old default. This changes the default microphone of the whole desktop meanwhile.
#   mic.sh up              create the virtual mic and make it the default source (old default saved in $E2E_STATE_DIR/mic.old)
#   mic.sh play <file>     play an audio file (wav, mp3 ...) into it once;  mic.sh loop <file> repeats until killed (run it in the background)
#   mic.sh tone [Hz] [s]   play a sine tone plus white noise (default 220 Hz, 20 s): enough for calibration and a take. The noise matters: a pure
#                          tone compresses 70x and the server rejects the ZIP as malformed (total size over 20x the ZIP, F-19-3)
#   mic.sh gain <percent>  source volume; the tone plus noise gives a mean near -10 dBFS at 300 (calibration band 0.2-0.5 = -14..-6 dBFS): use 300
#   mic.sh check           record 3 s from the mic and print its mean/max volume (a player must be running; mean above -40 dB is fine)
#   mic.sh down            restore the old default and remove the virtual mic
set -eu
S="${E2E_STATE_DIR:?set E2E_STATE_DIR}"; IN=e2e_mic_in
case "${1:-}" in
  up)
    pactl get-default-source > "$S/mic.old"
    nohup pw-loopback -n e2e_loop --capture-props="media.class=Audio/Sink node.name=$IN node.description=E2E_Mic_Input" \
      --playback-props="media.class=Audio/Source node.name=e2e_mic node.description=E2E_Virtual_Mic" > "$S/mic.log" 2>&1 &
    echo $! > "$S/mic.pid"; sleep 2
    pactl set-default-source e2e_mic; echo "default source: $(pactl get-default-source) (was $(cat "$S/mic.old"))";;
  play) pw-play --target $IN "$2";;
  loop) while true; do pw-play --target $IN "$2"; done;;
  tone) T=$(mktemp --suffix=.wav); ffmpeg -loglevel error -y -f lavfi -i "sine=frequency=${2:-220}:duration=${3:-20},volume=0.3" -f lavfi -i "anoisesrc=d=${3:-20}:c=white:a=0.05:r=48000" -filter_complex "[0][1]amix=inputs=2:normalize=0,aformat=channel_layouts=stereo" -ar 48000 -ac 2 "$T"; pw-play --target $IN "$T"; rm -f "$T";;
  gain) pactl set-source-volume e2e_mic "${2:?percent}%"; echo "mic volume ${2}%";;
  check) ffmpeg -hide_banner -f pulse -i e2e_mic -t 3 -af volumedetect -f null - 2>&1 | grep -E "mean_volume|max_volume" || echo "no signal / source not found";;
  down) pactl set-default-source "$(cat "$S/mic.old")"; kill "$(cat "$S/mic.pid")" 2>/dev/null || true; echo "restored $(pactl get-default-source)";;
  *) sed -n '2,/^set -eu/{/^set -eu/!p}' "$0"; exit 2;;
esac
