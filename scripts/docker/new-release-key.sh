#!/bin/bash
# Create the signing key for locally built release APKs (me.phie.tawc),
# using keytool from the tawc-build image. Run once; every later release
# build must be signed with the same key, or Android refuses to install
# it over the previous one (uninstalling deletes the app's distros).
#
# Writes signing/tawc-release.jks and its password file
# signing/tawc-release.pass (both mode 600, gitignored). Back up both.
# Refuses to overwrite an existing key.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
IMAGE="${TAWC_DOCKER_IMAGE:-tawc-build}"
DIR="$ROOT_DIR/signing"
KS="$DIR/tawc-release.jks"
PASS_FILE="$DIR/tawc-release.pass"

if [ -e "$KS" ] || [ -e "$PASS_FILE" ]; then
    echo "ERROR: $KS or $PASS_FILE already exists; not overwriting a signing key" >&2
    exit 1
fi

docker build -q -t "$IMAGE" \
    --build-arg UID="$(id -u)" --build-arg GID="$(id -g)" \
    -f "$SCRIPT_DIR/Dockerfile" "$SCRIPT_DIR" >/dev/null

mkdir -p "$DIR"
chmod 700 "$DIR"
( umask 077; head -c 24 /dev/urandom | base64 | tr -d '/+=' > "$PASS_FILE" )
KEYSTORE_PASS="$(cat "$PASS_FILE")"
export KEYSTORE_PASS
docker run --rm -i \
    -v "$DIR:$DIR" -w "$DIR" -e KEYSTORE_PASS \
    "$IMAGE" keytool -genkeypair -noprompt \
        -keystore "$KS" -storetype PKCS12 \
        -alias tawc -keyalg RSA -keysize 4096 -validity 36500 \
        -dname "CN=TAWC local build" \
        -storepass:env KEYSTORE_PASS -keypass:env KEYSTORE_PASS
chmod 600 "$KS" "$PASS_FILE"
echo "Created $KS (password in $PASS_FILE). Back up both files."
