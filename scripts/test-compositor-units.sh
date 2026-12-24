#!/bin/bash
# Run the compositor crate's Rust unit tests on this machine.
#
#   scripts/test-compositor-units.sh [libtest args]     e.g. window_fit
#   scripts/docker/run.sh scripts/test-compositor-units.sh ...
#       in the build container, which has the pinned Rust toolchain
#
# The crate itself builds only for Android, so every module with a #[test]
# goes into one small host crate, together with the modules it names as
# `crate::x`. Logic worth testing therefore belongs in modules without
# smithay, jni or ndk; std, libc and log are there.
set -euo pipefail

cd "$(dirname "$0")/.."
SRC=compositor/src
OUT=build/compositor-units
mkdir -p "$OUT"

mapfile -t queue < <(grep -lE '^[[:space:]]*#\[test\]' "$SRC"/*.rs | xargs -rn1 basename -s .rs)
[ "${#queue[@]}" -gt 0 ] || { echo "ERROR: no #[test] in $SRC" >&2; exit 1; }

declare -A seen=()
{
    echo '#![allow(dead_code, unused)]'
    while [ "${#queue[@]}" -gt 0 ]; do
        m="${queue[0]}"; queue=("${queue[@]:1}")
        [ -z "${seen[$m]:-}" ] && [ -f "$SRC/$m.rs" ] || continue
        seen[$m]=1
        echo "#[path = \"$PWD/$SRC/$m.rs\"] mod $m;"
        mapfile -t -O "${#queue[@]}" queue < <(grep -v '^[[:space:]]*//' "$SRC/$m.rs" \
            | grep -oE 'crate::[a-z_0-9]+' | sed 's/^crate:://' | sort -u)
    done
} >"$OUT/lib.rs"

cat >"$OUT/Cargo.toml" <<'EOF'
[package]
name = "compositor-units"
version = "0.0.0"
edition = "2021"
[lib]
path = "lib.rs"
doctest = false
[dependencies]
libc = "0.2"
log = "0.4"
[workspace]
EOF
cp compositor/Cargo.lock "$OUT/Cargo.lock"

cargo test --quiet --manifest-path "$OUT/Cargo.toml" --no-run || {
    echo "ERROR: did not build. Too old a host Rust (use scripts/docker/run.sh), or a module" >&2
    echo "       with tests uses more than std, libc and log." >&2
    exit 1
}
exec cargo test --quiet --manifest-path "$OUT/Cargo.toml" -- "$@"
