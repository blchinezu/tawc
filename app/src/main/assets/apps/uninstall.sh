#!/bin/bash
# TAWC app uninstaller, started from a home-screen tile's long-press menu:
#   bash uninstall.sh <debian|arch> package PKG [PROTECTED...]
#   bash uninstall.sh <debian|arch> app ID
#   bash uninstall.sh <debian|arch> part ID
# A package goes with the dependencies nothing else needs, after the list of
# what goes and a y/N question (pacman's own on Arch); refused when that list
# holds a PROTECTED package (the distro's base). An app is a catalog app
# installed outside the package manager: its remove.sh runs after a y/N
# question. A part is a LibreOffice app whose package other parts still need:
# only its icon goes. Afterwards TAWC's additions for apps that are gone are
# dropped. With TAWC_REPORT set there is nobody to ask (common.sh): then a
# removal that takes other wanted packages along isn't done, unless
# TAWC_TAKE_ALONG=1; TAWC_GOING names packages that are to go as well.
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
    local plan p q others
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
    if [ -n "$TAWC_REPORT" ] && [ -z "${TAWC_TAKE_ALONG:-}" ]; then
        q=" $(case $TAWC_FAMILY in debian) apt-mark showmanual ;; arch) pacman -Qqe ;; esac | tr '\n' ' ')"
        others=()
        for p in $plan; do
            case " $target ${TAWC_GOING:-} " in *" $p "*) continue ;; esac
            case $q in *" $p "*) others+=("$p") ;; esac
        done
        if [ ${#others[@]} -gt 0 ]; then
            tawc_report takes "${others[@]}"
            tawc_err "Removing $target would also remove: ${others[*]}. Nothing was removed."
            return 1
        fi
    fi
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
        if [ -n "$TAWC_REPORT" ]; then
            pacman -Rsc --noconfirm "$target"
            return
        fi
        tawc_note "Uninstalling $target. Check the list below before answering."
        echo
        pacman -Rsc "$target"
        ;;
    esac
}

# tawc_confirm QUESTION: true on y/Y.
tawc_confirm() {
    local answer
    [ -z "$TAWC_REPORT" ] || return 0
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
    ) || return
    # No package manager's log has this one, so sync looks here.
    echo "$(date +%s) uninstalled $target" >>/var/log/tawc-apps.log
}

remove_part() {
    case $target in libreoffice-*) rm -f "/etc/tawc/libreoffice/${target#libreoffice-}" ;; *) return 1 ;; esac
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
part) remove_part ;;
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
