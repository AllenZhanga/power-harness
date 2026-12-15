#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
IRIS_ESPEAK_DIR="$HOME/.cache/iris/espeak"
if ! [ -x "$IRIS_ESPEAK_DIR/root/usr/bin/espeak-ng" ]; then
  mkdir -p "$IRIS_ESPEAK_DIR"
  (cd "$IRIS_ESPEAK_DIR" && apt-get download espeak-ng espeak-ng-data libespeak-ng1 libpcaudio0 libsonic0 && for package in *.deb; do dpkg-deb -x "$package" root; done)
fi
mkdir -p .run
LD_LIBRARY_PATH="$IRIS_ESPEAK_DIR/root/usr/lib/x86_64-linux-gnu" "$IRIS_ESPEAK_DIR/root/usr/bin/espeak-ng" \
  --path="$IRIS_ESPEAK_DIR/root/usr/lib/x86_64-linux-gnu" -v en-us -s 135 -w .run/asr-sample.wav \
  'My device model is X two hundred. It will not turn on. I have already restarted it.'
echo 'Synthetic test speech created: .run/asr-sample.wav'
