#!/usr/bin/env bash
# Downloads the small French Vosk model into app/src/main/assets/vosk-model-fr/ (gitignored).
# The voice batch scan mode unpacks it to internal storage on first use (see StorageService).
set -euo pipefail

NAME="vosk-model-small-fr-0.22"
# Pinned checksum of the archive; override VOSK_MODEL_SHA256 when changing NAME.
SHA256="${VOSK_MODEL_SHA256:-cabf6180e177eb9b3a9a9d43a437bd5e549f3a7d09525e5d69a3fed787be12ad}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/assets/vosk-model-fr"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

if [ -f "$DEST/uuid" ] && [ "$(cat "$DEST/uuid")" = "$NAME" ]; then
  echo "Model already present: $DEST"; exit 0
fi

curl -fL -o "$TMP/model.zip" "https://alphacephei.com/vosk/models/$NAME.zip"
echo "$SHA256  $TMP/model.zip" | sha256sum -c -  # a mismatch aborts before unzip (set -e)
unzip -q "$TMP/model.zip" -d "$TMP/x"

rm -rf "$DEST"
mv "$TMP/x/$NAME" "$DEST"
# StorageService.unpack() copies the model again only when this uuid changes
echo "$NAME" > "$DEST/uuid"
echo "OK: $DEST ($(du -sh "$DEST" | cut -f1))"
