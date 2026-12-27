#!/usr/bin/env bash
# Usage: cast-check-sound.sh <converted> <originals>
# The clips beep at about 2 and 7 seconds. Fails when a converted beep is missing or more than 60 ms
# away from where the original has it.
set -eu
beeps() { # file, offset of its clock
  ffmpeg -hide_banner -nostats -copyts -i "$1" -vn -af silencedetect=noise=-35dB:d=0.4 -f null - 2>&1 |
    grep -oE 'silence_end: [0-9.]+' | awk -v o="$2" '{ t = $2 - o; if (t < 9) printf "%.3f ", t }'
}
STATUS=0
for FILE in "$1"/*.ts; do
  NAME=$(basename "$FILE" .ts)
  WANT=$(beeps "$2/${NAME%.jump}.mkv" 0)
  GOT=$(beeps "$FILE" 1.4)
  # The jump starts after the first beep.
  case "$NAME" in *.jump) WANT=${WANT#* } ;; esac
  # The end of a clip can look like one more beep.
  GOT=$(echo $GOT | cut -d' ' -f1-$(echo $WANT | wc -w))
  RESULT=$(paste -d' ' <(echo $WANT | tr ' ' '\n') <(echo $GOT | tr ' ' '\n') |
    awk '{ d = $2 - $1; if (NF < 2 || d > .06 || d < -.06) bad = 1 } END { print bad ? "BAD" : "ok" }')
  echo "$NAME: original $WANT converted $GOT $RESULT"
  [ "$RESULT" = ok ] || STATUS=1
done
exit $STATUS
