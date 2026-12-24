#!/bin/bash
# TAWC app uninstaller, started from a home-screen tile's long-press menu:
#   bash uninstall.sh <debian|arch> package PKG [PROTECTED...]
#   bash uninstall.sh <debian|arch> app ID
# A package goes with the dependencies nothing else needs, after the list of
# what goes and a y/N question (pacman's own on Arch); refused when that list
# holds a PROTECTED package (the distro's base). An app is a catalog app
# installed outside the package manager: its remove.sh runs after a y/N
# question. Afterwards TAWC's additions for apps that are gone are dropped.
# See notes/app-installer.md.

TAWC_APPS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
export TAWC_APPS_DIR
# shellcheck source=_lib/common.sh
. "$TAWC_APPS_DIR/_lib/common.sh"

if [ $# -lt 3 ]; then
    echo "usage: uninstall.sh debian|arch package PKG [PROTECTED...] | app ID" >&2
    exit 2
fi
TAWC_FAMILY=$1
kind=$2
target=$3
shift 3
export TAWC_FAMILY
case ":$PATH:" in *:/usr/sbin:*) ;; *) PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH ;; esac
tawc_apt_cache

# Package names the removal would take, one per line.
removal_plan() {
    local out
    case $TAWC_FAMILY in
    debian)
        out=$(apt-get -s "${TAWC_APT_OPTS[@]}" remove --autoremove "$target" 2>&1) || { printf '%s\n' "$out" >&2; return 1; }
        printf '%s\n' "$out" | sed -n 's/^Remv \([^ ]*\).*/\1/p' | sed 's/:.*//'
        ;;
    arch)
        out=$(pacman -Rsc --print --print-format '%n' "$target" 2>&1) || { printf '%s\n' "$out" >&2; return 1; }
        printf '%s\n' "$out"
        ;;
    esac
}

remove_package() {
    local plan p q
    case $TAWC_FAMILY in
    debian) tawc_wait_for apt apt-get dpkg aptitude synaptic unattended-upgr packagekitd ;;
    arch)
        tawc_wait_for pacman && { [ ! -e /var/lib/pacman/db.lck ] || rm -f /var/lib/pacman/db.lck; }
        ;;
    esac || { tawc_err "another package manager is still running. Try again when it has finished."; return 1; }
    plan=$(removal_plan) || { tawc_err "$target can't be removed (see above)."; return 1; }
    for p in $plan; do
        for q in "$@"; do
            if [ "$p" = "$q" ]; then
                tawc_err "Removing $target would also remove $q, which TAWC needs. Nothing was removed."
                return 1
            fi
        done
    done
    case $TAWC_FAMILY in
    debian)
        # apt asks only when it removes more than it was given, so ask here.
        tawc_note "Uninstalling $target removes these packages:"
        echo $plan | fold -s -w "${COLUMNS:-80}"
        echo
        tawc_confirm "Uninstall them?" || return 1
        apt "${TAWC_APT_OPTS[@]}" remove --autoremove -y "$target"
        ;;
    arch)
        tawc_note "Uninstalling $target. Check the list below before answering."
        echo
        pacman -Rsc "$target"
        ;;
    esac
}

# tawc_confirm QUESTION: true on y/Y.
tawc_confirm() {
    local answer
    read -r -p "$1 [y/N] " answer
    case $answer in
    [yY]*) return 0 ;;
    *) echo "Abort."; return 1 ;;
    esac
}

remove_app() {
    local script=$TAWC_APPS_DIR/$target/remove.sh
    if [ ! -f "$script" ]; then
        tawc_err "TAWC doesn't know how to remove $target."
        return 1
    fi
    tawc_confirm "Uninstall $(tawc_app_name "$target")?" || return 1
    (
        set -eE -o pipefail
        cd "$TAWC_APPS_DIR/$target"
        # shellcheck source=/dev/null
        . "$script"
    )
}

# TAWC's additions for apps that are gone: root-check renames whose binary is
# gone, and each app's cleanup.sh (which checks for itself).
cleanup() {
    local f bin c
    for f in /etc/tawc/allow-root/*; do
        [ -f "$f" ] || continue
        read -r bin _ <"$f" || continue
        [ -e "$bin" ] || rm -f "$f"
    done
    for c in "$TAWC_APPS_DIR"/*/cleanup.sh; do
        [ -f "$c" ] || continue
        (cd "$(dirname "$c")" && . "$c") || tawc_err "${c#"$TAWC_APPS_DIR"/} failed"
    done
}

case $kind in
package) remove_package "$@" ;;
app) remove_app ;;
*) tawc_err "unknown target kind: $kind"; exit 2 ;;
esac
status=$?
cleanup
echo
if [ $status -eq 0 ]; then
    printf '\033[1;32mUninstalled.\033[0m\n'
else
    printf '\033[1;31mNot uninstalled (see above).\033[0m\n'
fi
exit $status
