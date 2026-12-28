#!/bin/bash
# Small jobs of TAWC's sync (notes/sync.md), none of which changes a package:
#   bash sync.sh <debian|arch> estimate ID...   "bytes N": what installing them downloads,
#                                               going by the package lists that are there
#   bash sync.sh arch keys                      the repository keys the user gave pacman
#   bash sync.sh arch trust FILE                gives pacman the keys in FILE

TAWC_APPS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
export TAWC_APPS_DIR
# shellcheck source=_lib/common.sh
. "$TAWC_APPS_DIR/_lib/common.sh"
TAWC_FAMILY=${1:?usage: sync.sh debian|arch estimate|keys|trust ...}
what=$2
shift 2
export TAWC_FAMILY
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH
ring=/etc/pacman.d/gnupg

# Fingerprints of the primary keys gpg lists with the given arguments.
fingerprints() {
    gpg --batch --with-colons "$@" 2>/dev/null |
        awk -F: '$1 == "pub" || $1 == "sec" { p = 1; next } p && $1 == "fpr" { print $10; p = 0 }'
}

case $TAWC_FAMILY-$what in
debian-estimate)
    tawc_apt_cache
    mapfile -t packages < <(tawc_app_packages "$@")
    [ ${#packages[@]} -gt 0 ] || { echo "bytes 0"; exit 0; }
    out=$(apt-get "${TAWC_APT_OPTS[@]}" install -qq -y --print-uris "${packages[@]}" 2>/dev/null) || exit 1
    awk '/^\x27/ { n += $3 } END { printf "bytes %d\n", n }' <<<"$out"
    ;;
arch-estimate)
    mapfile -t packages < <(tawc_app_packages "$@")
    out=$(pacman -Sup --needed --print-format '%s' "${packages[@]}" 2>/dev/null) || exit 1
    awk '/^[0-9]+$/ { n += $1 } END { printf "bytes %d\n", n }' <<<"$out"
    ;;
arch-keys)
    [ -d $ring ] || exit 0
    theirs=$(for f in /usr/share/pacman/keyrings/{archlinux,manjaro}*.gpg; do
        [ ! -f "$f" ] || fingerprints --show-keys "$f"
    done
    fingerprints --homedir $ring --list-secret-keys)
    mapfile -t mine < <(fingerprints --homedir $ring --list-keys | grep -vxF -e "$theirs")
    [ ${#mine[@]} -eq 0 ] || gpg --homedir $ring --batch --armor --export-options export-minimal --export "${mine[@]}" 2>/dev/null
    ;;
arch-trust)
    tawc_wait_for pacman || exit 1
    [ -d $ring ] || pacman-key --init || exit 1
    have=$(fingerprints --homedir $ring --list-keys)
    pacman-key --add "$1" || exit 1
    for key in $(fingerprints --show-keys "$1"); do
        grep -qxF "$key" <<<"$have" || pacman-key --lsign-key "$key" || exit 1
    done
    ;;
*) echo "unknown: $what" >&2; exit 2 ;;
esac
