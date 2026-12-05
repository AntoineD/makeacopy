#!/usr/bin/env bash
# Downloads the small French Vosk model into app/src/main/assets/vosk-model-fr/ (gitignored).
# The voice batch scan mode unpacks it to internal storage on first use (see StorageService).
set -euo pipefail

NAME="vosk-model-small-fr-0.22"
SHA256="${VOSK_MODEL_SHA256:-}"   # optional pin
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/assets/vosk-model-fr"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

if [ -f "$DEST/uuid" ] && [ "$(cat "$DEST/uuid")" = "$NAME" ]; then
  echo "Model already present: $DEST"; exit 0
fi

curl -fL -o "$TMP/model.zip" "https://alphacephei.com/vosk/models/$NAME.zip"
if [ -n "$SHA256" ]; then echo "$SHA256  $TMP/model.zip" | sha256sum -c -; fi
unzip -q "$TMP/model.zip" -d "$TMP/x"

rm -rf "$DEST"
mv "$TMP/x/$NAME" "$DEST"
# StorageService.unpack() copies the model again only when this uuid changes
echo "$NAME" > "$DEST/uuid"
echo "OK: $DEST ($(du -sh "$DEST" | cut -f1))"
