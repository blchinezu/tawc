#!/bin/bash
# TAWC app installer: bash run.sh <debian|arch> <id>...
# An id pkg:NAME is a package of the distro instead of an app.
# Installs the given apps in order (the app puts needs first), each with
# <id>/<family>.sh in a subshell, and keeps going when one fails. The packages
# of several apps go in together first.
# See notes/app-installer.md.

TAWC_APPS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
export TAWC_APPS_DIR
# shellcheck source=_lib/common.sh
. "$TAWC_APPS_DIR/_lib/common.sh"

if [ $# -lt 2 ]; then
    echo "usage: run.sh debian|arch <id>..." >&2
    exit 2
fi
TAWC_FAMILY=$1
shift
case $TAWC_FAMILY in
debian | arch) ;;
*) tawc_err "unknown distro family: $TAWC_FAMILY"; exit 2 ;;
esac
export TAWC_FAMILY
case ":$PATH:" in *:/usr/sbin:*) ;; *) PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH ;; esac
tawc_apt_cache

names=()
for id; do names+=("$(tawc_app_name "$id")"); done
join() { local IFS=,; local s="$*"; echo "${s//,/, }"; }

# ERR trap of an app script: name the script line that failed.
tawc_on_err() {
    local rc=$? i
    for ((i = 1; i < ${#BASH_SOURCE[@]}; i++)); do
        if [ "${BASH_SOURCE[i]}" = "$1" ]; then
            tawc_err "$id/${1##*/} line ${BASH_LINENO[i - 1]} failed (exit $rc)"
            return
        fi
    done
    tawc_err "command failed (exit $rc): $BASH_COMMAND"
}

tawc_note "Installing: $(join "${names[@]}")"
echo

if ! "tawc_prelude_$TAWC_FAMILY"; then
    echo
    tawc_err "Nothing was installed."
    exit 1
fi

[ $# -lt 2 ] || tawc_install_together "$@"

installed=()
failed=()
i=0
for id; do
    [ -z "$TAWC_REPORT" ] || [ ! -e "$TAWC_REPORT.stop" ] || break
    name=${names[$i]}
    i=$((i + 1))
    echo
    tawc_note "==> [$i/${#names[@]}] $name"
    tawc_report begin "$id"
    script=$TAWC_APPS_DIR/$id/$TAWC_FAMILY.sh
    case $id in pkg:*) script= ;; esac
    if [ -n "$script" ] && [ ! -f "$script" ]; then
        tawc_err "$name has no install script for this distro."
        tawc_report unavailable "$id"
        failed+=("$name")
        continue
    fi
    if [ -z "$script" ]; then
        tawc_install_named "$name"
    else
        (
            set -eE -o pipefail
            trap 'tawc_on_err "$script"' ERR
            cd "$TAWC_APPS_DIR/$id"
            # shellcheck source=/dev/null
            . "$script"
        )
    fi
    if [ $? -eq 0 ]; then
        installed+=("$name")
        tawc_report ok "$id"
    else
        tawc_err "$name was not installed."
        tawc_report failed "$id"
        failed+=("$name")
    fi
done

echo
[ ${#installed[@]} -eq 0 ] || printf '\033[1;32mInstalled: %s\033[0m\n' "$(join "${installed[@]}")"
if [ ${#failed[@]} -gt 0 ]; then
    printf '\033[1;31mFailed: %s (see the output above)\033[0m\n' "$(join "${failed[@]}")"
    exit 1
fi
exit 0
