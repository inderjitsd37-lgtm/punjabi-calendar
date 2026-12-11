#!/bin/sh
# Checks that index.html.sig is the maintainer's signature over exactly this index.html, using the
# PUBLIC key that is built into the Android app (MainActivity.java). No private key is needed or read.
# Run locally after tools/sign-page.sh; GitHub runs it on every pull request and before every deploy.
set -e
cd "$(dirname "$0")/.."

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# Public key from the app (the same one the app uses to check Live Update pages)
python3 - "$TMP" <<'PY'
import base64, re, sys
out = sys.argv[1]
src = open("android/app/src/main/java/com/punjabicalendar/app/MainActivity.java", encoding="utf-8").read()
m = re.search(r'LIVE_PUBLIC_KEY_B64\s*=\s*((?:\s*"[^"]*"\s*\+?)+);', src)
if not m:
    sys.exit("::error::LIVE_PUBLIC_KEY_B64 not found in MainActivity.java")
b64 = "".join(re.findall(r'"([^"]*)"', m.group(1)))
base64.b64decode(b64, validate=True)
pem = "-----BEGIN PUBLIC KEY-----\n" + "\n".join(b64[i:i + 64] for i in range(0, len(b64), 64)) + "\n-----END PUBLIC KEY-----\n"
open(out + "/pub.pem", "w").write(pem)
sig = open("index.html.sig", encoding="ascii").read().strip()
open(out + "/sig.der", "wb").write(base64.b64decode(sig, validate=True))
PY

if openssl dgst -sha256 -verify "$TMP/pub.pem" -signature "$TMP/sig.der" index.html >/dev/null 2>&1; then
  echo "OK: index.html.sig matches index.html (Live Update will accept this page)"
else
  echo "::error file=index.html::index.html is not signed (or changed after signing). Run tools/sign-page.sh on the maintainer's phone and commit index.html.sig — otherwise Live Update rejects this page."
  exit 1
fi

# Not an error, only a reminder: Live Update expects version.json to describe this page
python3 - <<'PY'
import json, re
html = open("index.html", encoding="utf-8").read()
v = json.load(open("version.json", encoding="utf-8"))
build = re.search(r'const APP_BUILD = "(\d+)"', html)
ver = re.search(r'const APP_VERSION = "([^"]+)"', html)
mnb = re.search(r'<meta name="min-native-build" content="(\d+)"', html)
checks = [
    ("webBuild", v.get("webBuild"), int(build.group(1)) if build else None),
    ("webVersion", v.get("webVersion"), ver.group(1) if ver else None),
    ("minNativeBuild", v.get("minNativeBuild"), int(mnb.group(1)) if mnb else None),
]
for name, have, want in checks:
    if have != want:
        print(f"::warning file=version.json::version.json {name} is {have!r} but index.html has {want!r} — Live Update only uses this page once they match.")
PY
