# Shared helpers for TAWC's app install scripts, sourced by run.sh.
# App scripts run in a subshell with `set -eE -o pipefail`; a helper that
# fails makes the app fail. TAWC_FAMILY is debian (Debian sid, Ubuntu) or
# arch. See notes/app-installer.md.

tawc_err() { printf '\033[1;31mError:\033[0m %s\n' "$*" >&2; }
tawc_note() { printf '\033[1m%s\033[0m\n' "$*"; }
tawc_die() { tawc_err "$*"; exit 1; }

# Machine names for downloads and repos.
tawc_arch() { uname -m; }    # aarch64 or x86_64
tawc_debarch() {             # arm64 or amd64
    case $(uname -m) in aarch64) echo arm64 ;; x86_64) echo amd64 ;; *) uname -m ;; esac
}

# os-release ID (debian, ubuntu, arch, ...), for the few steps that differ
# between the distros of one family.
tawc_os_id() { if [ -r /etc/os-release ]; then (. /etc/os-release && echo "${ID:-}"); fi; }

# The name field of an app's app.json (one key per line; no jq in the guest).
tawc_app_name() {
    local name
    case $1 in pkg:*) echo "${1#pkg:}"; return ;; esac
    name=$(sed -n 's/^[[:space:]]*"name":[[:space:]]*"\([^"]*\)".*/\1/p' "$TAWC_APPS_DIR/$1/app.json" 2>/dev/null | head -n 1)
    echo "${name:-$1}"
}

# --- runs without anyone to answer (notes/sync.md) ---------------------------
# TAWC_REPORT names a file TAWC reads while such a run goes on, a line each:
#   stage download|install   a download may be cut off, an install not
#   begin ID                 of the app (or pkg:NAME) that is next
#   ok|failed|unavailable ID
#   removes ID PKG...        installing it would remove these: not done, unless
#                            TAWC_REMOVE_OK is set
#   takes PKG...             uninstalling it would take these along: not done
# A file of that name with .stop ends the run before the next app.
TAWC_REPORT=${TAWC_REPORT:-}
[ -z "$TAWC_REPORT" ] || export DEBIAN_FRONTEND=noninteractive
tawc_report() { [ -z "$TAWC_REPORT" ] || printf '%s\n' "$*" >>"$TAWC_REPORT"; }

# --- package manager locks ---------------------------------------------------
# PIDs of running processes named NAME... (other than this shell).
tawc_pids_named() {
    local f c pid n
    for f in /proc/[0-9]*/comm; do
        pid=${f#/proc/}; pid=${pid%/comm}
        [ "$pid" != "$$" ] || continue
        { read -r c <"$f"; } 2>/dev/null || continue
        for n; do [ "$c" != "$n" ] || echo "$pid"; done
    done
}

# Wait (up to 10 minutes) while a process named NAME... runs.
tawc_wait_for() {
    local waited=0 pids
    while pids=$(tawc_pids_named "$@"); [ -n "$pids" ]; do
        if [ "$waited" -eq 0 ]; then
            tawc_note "Waiting for another package manager to finish (pid $(echo $pids))..."
        fi
        [ "$waited" -lt 600 ] || return 1
        sleep 5
        waited=$((waited + 5))
    done
}

# --- installing packages -----------------------------------------------------
TAWC_APT_OPTS=(-o DPkg::Lock::Timeout=600)
# Keep the user's changes to config files instead of asking.
[ -z "$TAWC_REPORT" ] || TAWC_APT_OPTS+=(-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold)

# Debian: let apt keep its package cache while this script runs. The Docker image
# the distro comes from turns that off, so every start of apt would read all
# package lists again. Only the part made from the lists is kept (about 53 MB):
# the other one is out of date after each dpkg run. Called by run.sh, uninstall.sh
# and upkeep.sh; takes the shell's EXIT trap.
tawc_apt_cache() {
    local d
    [ "$TAWC_FAMILY" = debian ] || return 0
    # Left by scripts that were killed (the last part of the name is their pid).
    for d in /tmp/tawc-apt.*; do
        [ -d "/proc/${d##*.}" ] || rm -rf "$d"
    done
    # On where the image didn't turn it off.
    [ -z "$(apt-config dump --no-empty Dir::Cache::srcpkgcache)" ] || return 0
    # apt fails when it can't write the file, also where it only removes something.
    (($(stat -f -c '%a * %S / 1048576' /tmp || echo 0) >= 500)) || return 0
    d=/tmp/tawc-apt.$$
    rm -rf "$d"
    mkdir -m 700 "$d" || return 0
    # shellcheck disable=SC2064
    trap "rm -rf $d" EXIT
    TAWC_APT_OPTS+=(-o "Dir::Cache::srcpkgcache=$d/srcpkgcache.bin")
}

# With nobody there, packages are downloaded before anything is installed: that
# part can be cut off when the phone goes from Wi-Fi to mobile data.
tawc_fetch() {
    [ -n "$TAWC_REPORT" ] || return 0
    tawc_report stage download
    case $TAWC_FAMILY in
    debian) apt "${TAWC_APT_OPTS[@]}" install -y --no-remove --download-only "$@" ;;
    arch) pacman -Sw --needed --noconfirm "$@" ;;
    esac || return
    tawc_report stage install
}

# apt family: install packages. Answers apt's question itself unless the install
# would remove packages; then the user sees the list and decides.
tawc_apt_install() {
    local sim rc=0
    { tawc_fetch "$@" && apt "${TAWC_APT_OPTS[@]}" install -y --no-remove "$@"; } || rc=$?
    [ $rc -ne 0 ] || return 0
    # Refused because of a removal, or a real error, which apt has shown by now.
    if ! sim=$(apt-get -s "${TAWC_APT_OPTS[@]}" install "$@" 2>&1) || ! grep -q '^Remv ' <<<"$sim"; then
        return $rc
    fi
    if [ -n "$TAWC_REPORT" ]; then
        if [ -n "${TAWC_REMOVE_OK:-}" ]; then
            apt "${TAWC_APT_OPTS[@]}" install -y "$@"
            return
        fi
        tawc_report removes "${id:-}" $(sed -n 's/^Remv \([^ :]*\).*/\1/p' <<<"$sim")
        return 1
    fi
    echo
    tawc_note "Installing this removes other packages. Check apt's list below before answering."
    apt "${TAWC_APT_OPTS[@]}" install "$@"
}

# Arch: install packages. Conflicts make pacman stop with its own message.
tawc_pacman_install() {
    tawc_fetch "$@" && pacman -S --needed --noconfirm "$@"
}

# Whether the distro's repositories have a package (or it is there already).
tawc_available() {
    ! tawc_pkg_installed "$1" || return 0
    case $TAWC_FAMILY in
    debian) [[ $(LC_ALL=C apt-cache "${TAWC_APT_OPTS[@]}" policy "$1") == *"Candidate: "[0-9]* ]] ;;
    arch) pacman -Si "$1" >/dev/null 2>&1 ;;
    esac
}

# A package that was installed by name on another device (pkg:NAME in run.sh).
tawc_install_named() {
    if ! tawc_available "$1"; then
        tawc_err "$1 isn't in this distro's repositories."
        tawc_report unavailable "pkg:$1"
        return 1
    fi
    if [ "$TAWC_FAMILY" = debian ]; then
        tawc_install "$1" && tawc_keep "$1"
    else
        # A list a repository's own package brings may be there from sync.
        case " $TAWC_TOGETHER " in *" $1 "*) ;; *)
            tawc_fetch "$1" && pacman -S --needed --noconfirm --overwrite '/etc/pacman.d/*' "$1" || return ;;
        esac
        pacman -D --asexplicit "$1" >/dev/null
    fi
}

tawc_install() {
    local p missing=()
    for p; do
        case " $TAWC_TOGETHER " in *" $p "*) ;; *) missing+=("$p") ;; esac
    done
    [ ${#missing[@]} -gt 0 ] || return 0
    case $TAWC_FAMILY in
    debian) tawc_apt_install "${missing[@]}" ;;
    arch) tawc_pacman_install "${missing[@]}" ;;
    esac
}

# The packages apps name in a packages=(...) line of their script, on one line
# of its own. packages_debian=(...) counts only where os-release says debian.
tawc_app_packages() {
    local id
    for id; do
        case $id in pkg:*)
            ! tawc_available "${id#pkg:}" || echo "${id#pkg:}"
            continue ;;
        esac
        sed -n "s/^packages\(_$(tawc_os_id)\)\{0,1\}=(\(.*\))\$/\2/p" "$TAWC_APPS_DIR/$id/$TAWC_FAMILY.sh" 2>/dev/null
    done | tr ' ' '\n' | sort -u
}

# tawc_install_together ID...: the packages of several apps in one go, so that
# apt or pacman does its work before and after an install once and not per app.
# The scripts then find them there. Nothing is lost when this fails or would
# remove a package: each script installs its own, with the usual question.
TAWC_TOGETHER=    # what it installed
TAWC_BEFORE=      # what was there before it, one per line
tawc_install_together() {
    local packages
    mapfile -t packages < <(tawc_app_packages "$@")
    [ ${#packages[@]} -gt 0 ] || return 0
    echo
    tawc_note "==> Packages for all $# apps"
    case $TAWC_FAMILY in
    debian)
        TAWC_BEFORE=$(dpkg-query -W -f='${db:Status-Status} ${Package}\n' | sed -n 's/^installed //p')
        tawc_fetch "${packages[@]}" && apt "${TAWC_APT_OPTS[@]}" install -y --no-remove "${packages[@]}"
        ;;
    arch)
        TAWC_BEFORE=$(pacman -Qq)
        tawc_fetch "${packages[@]}" && pacman -S --needed --noconfirm "${packages[@]}"
        ;;
    esac || {
        tawc_note "That didn't work for all of them together. Installing one app at a time."
        return 0
    }
    TAWC_TOGETHER=${packages[*]}
}

# Whether a package whose name matches the (basic) regex was there before
# tawc_install_together; yes if that didn't run.
tawc_was_there() { [ -z "$TAWC_BEFORE" ] || grep -qx "$1" <<<"$TAWC_BEFORE"; }

tawc_pkg_installed() {
    case $TAWC_FAMILY in
    debian) [ "$(dpkg-query -W -f='${db:Status-Status}' "$1" 2>/dev/null)" = installed ] ;;
    arch) pacman -Q "$1" >/dev/null 2>&1 ;;
    esac
}

# Debian: a package that came as another app's dependency stays when that app goes.
# Arch's scripts name theirs in packages=(...), which does the same.
tawc_keep() {
    ! grep -A 3 "^Package: $1\$" /var/lib/apt/extended_states 2>/dev/null | grep -q '^Auto-Installed: 1' ||
        apt-mark "${TAWC_APT_OPTS[@]}" manual "$1" >/dev/null || true
}

# What Firefox and Zen need to play H.264 video: the system's libavcodec. Debian's
# firefox only recommends it (TAWC installs without recommends) and Zen, a
# tarball, can't name it. The newest version the browser ($1: its libxul.so)
# and Debian both have, unless one it can use is there. Arch's firefox depends on it.
tawc_browser_codecs() {
    local v versions
    if [ "$TAWC_FAMILY" = arch ]; then
        tawc_need ffmpeg
        return
    fi
    versions=$(grep -aoE 'libavcodec\.so\.[0-9]+' "$1" | grep -oE '[0-9]+$' | sort -rnu)
    for v in $versions; do
        if compgen -G "/usr/lib/*-linux-gnu/libavcodec.so.$v" >/dev/null; then
            tawc_keep "libavcodec$v"
            return 0
        fi
    done
    for v in $versions; do
        # No "| grep -q": it would fail under the app scripts' pipefail.
        if [[ $(LC_ALL=C apt-cache "${TAWC_APT_OPTS[@]}" policy "libavcodec$v") == *"Candidate: "[0-9]* ]]; then
            tawc_install "libavcodec$v"
            return
        fi
    done
    tawc_err "no libavcodec for this browser in the distro: H.264 videos won't play."
}

# Firefox and Zen load libnotify when they run; without it a page's
# notifications don't reach Android. TAWC's distros have it since 2026-12-10.
tawc_browser_notifications() {
    case $TAWC_FAMILY in
    debian) tawc_need libnotify4 ;;
    arch) tawc_need libnotify ;;
    esac
}

# Install those of the given packages that are missing (tools a script needs).
tawc_need() {
    local p missing=()
    for p; do tawc_pkg_installed "$p" || missing+=("$p"); done
    [ ${#missing[@]} -eq 0 ] || tawc_install "${missing[@]}"
}

# Installed version of a package, without epoch or distro revision.
tawc_pkg_version() {
    local v
    case $TAWC_FAMILY in
    debian) v=$(dpkg-query -W -f='${Version}' "$1" 2>/dev/null) ;;
    arch) v=$(pacman -Q "$1" 2>/dev/null) && v=${v#* } ;;
    esac
    v=${v#*:}
    echo "${v%%[-+~]*}"
}

# --- downloads and files -----------------------------------------------------
# tawc_download URL DEST
tawc_download() {
    local bar=--progress-bar
    command -v curl >/dev/null || tawc_need curl || return 1
    mkdir -p "$(dirname "$2")" || return 1
    [ -z "$TAWC_REPORT" ] || bar=-sS
    tawc_report stage download
    curl -fL --retry 3 --retry-delay 2 --connect-timeout 30 $bar -o "$2.part" "$1" || return 1
    tawc_report stage install
    mv -f "$2.part" "$2"
}

# tawc_install_tarball URL DIR: unpack a release tarball (one top-level
# directory) into DIR, replacing what was there.
tawc_install_tarball() {
    local url=$1 dir=$2 tmp top rc
    tmp=$(mktemp -d /var/tmp/tawc-app.XXXXXX) || return 1
    if ! tawc_download "$url" "$tmp/download" || ! mkdir "$tmp/x"; then
        rm -rf "$tmp"
        return 1
    fi
    echo "Unpacking..."
    if ! tar -xf "$tmp/download" -C "$tmp/x"; then
        rm -rf "$tmp"
        return 1
    fi
    top=$(find "$tmp/x" -mindepth 1 -maxdepth 1)
    if [ "$(printf '%s\n' "$top" | wc -l)" -ne 1 ] || [ ! -d "$top" ]; then
        rm -rf "$tmp"
        tawc_err "unexpected tarball layout: $url"
        return 1
    fi
    mkdir -p "$(dirname "$dir")" && rm -rf "$dir" && mv "$top" "$dir"
    rc=$?
    rm -rf "$tmp"
    return $rc
}

# tawc_write_file PATH [MODE] <<EOF: write stdin to PATH.
tawc_write_file() {
    mkdir -p "$(dirname "$1")" || return 1
    cat >"$1" && chmod "${2:-644}" "$1"
}

# --- apps that refuse to run as root -------------------------------------------
# TAWC's Linux user is root, and some apps exit when a libc call says so
# (Nautilus: getuid, VLC: geteuid). Renaming that import in the app's binary
# to a same-length call that never returns 0 (getpid, getppid) lets it start;
# every other call in the binary to the renamed function changes too, so check
# what they do first. The renames live in /etc/tawc/allow-root/ and apt or
# pacman re-apply them after every run, since an upgrade restores the binary.

# tawc_allow_root NAME BINARY FROM TO
tawc_allow_root() {
    local name=$1 bin=$2 from=$3 to=$4
    if [ ${#from} -ne ${#to} ]; then
        tawc_err "tawc_allow_root: $from and $to differ in length"
        return 1
    fi
    tawc_write_file /usr/local/sbin/tawc-allow-root 755 <<'SCRIPT' || return 1
#!/bin/sh
# Installed by TAWC's Install apps. Renames, in place, the libc import an app
# uses to refuse root (lines of /etc/tawc/allow-root/*: BINARY FROM TO).
# apt and pacman run this after installing packages.
for f in /etc/tawc/allow-root/*; do
    [ -f "$f" ] || continue
    read -r bin from to <"$f" || continue
    [ -f "$bin" ] || continue
    tmp=$bin.tawc-tmp
    if ! sed "s/\x00$from\x00/\x00$to\x00/g" "$bin" >"$tmp"; then
        rm -f "$tmp"
        echo "tawc-allow-root: could not read $bin" >&2
        continue
    fi
    if cmp -s "$bin" "$tmp"; then
        rm -f "$tmp"
    elif ! chmod --reference="$bin" "$tmp" || ! mv -f "$tmp" "$bin"; then
        rm -f "$tmp"
        echo "tawc-allow-root: could not patch $bin" >&2
    fi
done
exit 0
SCRIPT
    case $TAWC_FAMILY in
    debian)
        tawc_write_file /etc/apt/apt.conf.d/99tawc-allow-root <<'CONF' || return 1
// Installed by TAWC: keep apps that refuse root runnable after upgrades.
DPkg::Post-Invoke { "if [ -x /usr/local/sbin/tawc-allow-root ]; then /usr/local/sbin/tawc-allow-root; fi"; };
CONF
        ;;
    arch)
        tawc_write_file /etc/pacman.d/hooks/90-tawc-allow-root.hook <<'HOOK' || return 1
# Installed by TAWC: keep apps that refuse root runnable after upgrades.
[Trigger]
Operation = Install
Operation = Upgrade
Type = Package
Target = *

[Action]
Description = Letting apps that refuse root run under TAWC...
When = PostTransaction
Exec = /usr/local/sbin/tawc-allow-root
HOOK
        ;;
    esac
    printf '%s %s %s\n' "$bin" "$from" "$to" | tawc_write_file "/etc/tawc/allow-root/$name" || return 1
    /usr/local/sbin/tawc-allow-root
    if [ -n "$(sed -n "/\x00$from\x00/{=;q}" "$bin")" ]; then
        tawc_err "could not make $bin run as root ($from is still imported)"
        return 1
    fi
}

# --- third-party repositories --------------------------------------------------
# tawc_apt_repo NAME KEY_URL SOURCES: add a deb822 source; the key goes to
# /etc/apt/keyrings/NAME.asc and a matching Signed-By line is appended.
tawc_apt_repo() {
    local name=$1 key_url=$2 sources=$3
    tawc_download "$key_url" "/etc/apt/keyrings/$name.asc" || return 1
    chmod 644 "/etc/apt/keyrings/$name.asc"
    printf '%s\nSigned-By: /etc/apt/keyrings/%s.asc\n' "$sources" "$name" |
        tawc_write_file "/etc/apt/sources.list.d/$name.sources" || return 1
    apt "${TAWC_APT_OPTS[@]}" update
}

# tawc_pacman_repo NAME KEY_URL CONF: trust the repo key (local signature)
# and append CONF (a [NAME] section) to /etc/pacman.conf once.
tawc_pacman_repo() {
    local name=$1 key_url=$2 conf=$3 tmp fpr
    tmp=$(mktemp -d) || return 1
    if ! tawc_download "$key_url" "$tmp/key"; then rm -rf "$tmp"; return 1; fi
    fpr=$(gpg --homedir "$tmp" --batch --with-colons --show-keys "$tmp/key" 2>/dev/null |
        awk -F: '$1 == "pub" { p = 1; next } p && $1 == "fpr" { print $10; exit }')
    if [ -z "$fpr" ]; then
        rm -rf "$tmp"
        tawc_err "could not read the $name signing key"
        return 1
    fi
    if ! pacman-key --add "$tmp/key" || ! pacman-key --lsign-key "$fpr"; then
        rm -rf "$tmp"
        return 1
    fi
    rm -rf "$tmp"
    grep -q "^\[$name\]" /etc/pacman.conf || printf '\n%s\n' "$conf" >>/etc/pacman.conf
    pacman -Syu --noconfirm
}

# --- run.sh preludes ---------------------------------------------------------
tawc_prelude_debian() {
    if ! tawc_wait_for apt apt-get dpkg aptitude synaptic unattended-upgr packagekitd; then
        tawc_err "another package manager is still running. Try again when it has finished."
        return 1
    fi
    if ! dpkg --configure -a; then
        tawc_err "dpkg --configure -a failed, so an earlier install is still broken. Fix it in a terminal (the messages above say what failed), then try again."
        return 1
    fi
    tawc_note "Updating package lists..."
    tawc_report stage download
    if ! apt "${TAWC_APT_OPTS[@]}" update; then
        tawc_err "apt update failed. Check the network connection and the sources in /etc/apt/sources.list.d/."
        return 1
    fi
    # Base packages since 1.27.3 (file) and 1.27.4 (xdg-utils, for xdg-open);
    # older distros get them here. The apps don't depend on them, so go on
    # without. One at a time, so one that fails doesn't stop the other.
    tawc_need xdg-utils || true
    tawc_need file || true
}

tawc_prelude_arch() {
    if ! tawc_wait_for pacman; then
        tawc_err "pacman is still running. Try again when it has finished."
        return 1
    fi
    if [ -e /var/lib/pacman/db.lck ]; then
        tawc_note "Removing a stale pacman lock (no pacman is running)."
        rm -f /var/lib/pacman/db.lck
    fi
    tawc_note "Updating the system..."
    tawc_report stage download
    if ! { [ -z "$TAWC_REPORT" ] || { pacman -Syuw --noconfirm && tawc_report stage install; }; } || ! pacman -Syu --noconfirm; then
        tawc_err "pacman -Syu failed. Check the network connection and the messages above."
        return 1
    fi
    # A base package since 1.27.4, for xdg-open; older distros get it here.
    tawc_need xdg-utils || true
}
