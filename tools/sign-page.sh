#!/bin/sh
# Signs index.html for Live Update. Run after every change to index.html, before pushing.
# The private key stays on the maintainer's phone: never commit it.
set -e
KEY="${LIVE_SIGNING_KEY:-$HOME/.antigem-keys/punjabi-live-signing.pem}"
cd "$(dirname "$0")/.."
openssl dgst -sha256 -sign "$KEY" index.html | base64 | tr -d '\n' > index.html.sig
echo "Signed index.html -> index.html.sig"
