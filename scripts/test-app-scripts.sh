#!/bin/bash
# Test harness for the "Install apps" guest scripts (app/src/main/assets/apps/).
# Runs run.sh in throwaway copies of rootfs dirs built like a fresh TAWC
# install, inside privileged Docker containers that chroot into them.
# See notes/app-installer.md "Testing".
#
#   test-app-scripts.sh base [--rebuild] [--refresh] [FLAVOR...]
#   test-app-scripts.sh size [--write] [--reuse] [-j N] [--family F] [ID...]
#   test-app-scripts.sh functional [--keep] [--family F] [ID...]
#   test-app-scripts.sh run [--keep] FLAVOR ID...
#   test-app-scripts.sh shell FLAVOR
#   test-app-scripts.sh clean [--all]
#
# ID: an app of the catalog; for run also pkg:NAME, a package (notes/sync.md).
# FLAVOR: debian-amd64 debian-arm64 arch-x86_64 arch-aarch64
# Needs on the host: docker, and arm64 binfmt (qemu-user) for the arm64 flavors.
# Everything lands in tmp/app-scripts/ (override with TAWC_APPSCRIPTS_WORK).
set -euo pipefail

SELF=$(readlink -f "${BASH_SOURCE[0]}")

# ---------------------------------------------------------------------------
# Inside the helper container (invoked as: bash /harness.sh __inner CMD ...).
# /w = work dir, /apps = the apps tree (ro), /keys = app/src/main/res/raw (ro).
# ---------------------------------------------------------------------------
if [ "${1:-}" = __inner ]; then
shift
GUEST_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games
say() { printf '[harness] %s\n' "$*"; }
die() { printf '[harness] error: %s\n' "$*" >&2; exit 1; }

family_of() { echo "${1%%-*}"; }
arch_of() { echo "${1#*-}"; }
# split_words VAR: the words of $VAR without pathname expansion.
split_words() { local -n _out=$2; set -f; _out=(${!1}); set +f; }

# The rootfs being built or run; the EXIT trap unmounts it and, unless
# CUR_KEEP=1, deletes it.
CUR_ROOT=""; CUR_KEEP=0
on_exit() {
    [ -n "$CUR_ROOT" ] || return 0
    chroot_down "$CUR_ROOT"
    [ "$CUR_KEEP" = 1 ] || rm -rf "$CUR_ROOT"
}
trap on_exit EXIT
pkg_cache_dir() { case $1 in debian) echo /var/cache/apt/archives ;; arch) echo /var/cache/pacman/pkg ;; esac; }

# Disk use of a tree as a 4 KiB-block filesystem would count it (ext4/f2fs on
# the phone), independent of the host filesystem under the work dir.
rootfs_kb() {
    find "$1" -xdev -printf '%i %y %s\n' | awk '
        seen[$1]++ { next }
        $2 == "f" { t += int(($3 + 4095) / 4096) * 4 }
        $2 == "d" { t += 4 }
        END { printf "%d\n", t }'
}

chroot_up() {
    local r=$1
    mount -t proc proc "$r/proc"
    mount -t sysfs -o ro sysfs "$r/sys"
    mount -t tmpfs -o mode=755,size=64m tmpfs "$r/dev"
    mknod -m 666 "$r/dev/null" c 1 3
    mknod -m 666 "$r/dev/zero" c 1 5
    mknod -m 666 "$r/dev/full" c 1 7
    mknod -m 666 "$r/dev/random" c 1 8
    mknod -m 666 "$r/dev/urandom" c 1 9
    mknod -m 666 "$r/dev/tty" c 5 0
    mkdir -p "$r/dev/pts" "$r/dev/shm"
    mount -t devpts -o newinstance,ptmxmode=0666,mode=620 devpts "$r/dev/pts"
    ln -s pts/ptmx "$r/dev/ptmx"
    mount -t tmpfs -o mode=1777 tmpfs "$r/dev/shm"
    ln -s /proc/self/fd "$r/dev/fd"
    ln -s /proc/self/fd/0 "$r/dev/stdin"
    ln -s /proc/self/fd/1 "$r/dev/stdout"
    ln -s /proc/self/fd/2 "$r/dev/stderr"
    [ -e "$r/etc/resolv.conf" ] || [ -L "$r/etc/resolv.conf" ] || touch "$r/etc/resolv.conf"
    if [ -L "$r/etc/resolv.conf" ]; then rm -f "$r/etc/resolv.conf"; touch "$r/etc/resolv.conf"; fi
    mount --bind /etc/resolv.conf "$r/etc/resolv.conf"
    mkdir -p "$r/usr/share/tawc/apps"
    mount --bind /apps "$r/usr/share/tawc/apps"
    mount -o remount,bind,ro "$r/usr/share/tawc/apps"
}

chroot_down() {
    local r=$1 m
    [ -n "$r" ] && [ "$r" != / ] || return 0
    # Deepest first; lazy as a fallback for stragglers.
    awk -v r="$r" '$2 == r || index($2, r "/") == 1 { print $2 }' /proc/self/mounts | sort -r |
        while read -r m; do umount "$m" 2>/dev/null || umount -l "$m"; done
}

in_chroot() { # ROOTFS CMD...
    local r=$1; shift
    chroot "$r" /usr/bin/env -i HOME=/root USER=root LOGNAME=root SHELL=/bin/bash TMPDIR=/tmp \
        TERM="${TERM:-xterm-256color}" PATH="$GUEST_PATH" ${TEST_ENV:-} "$@"
}

# Package cache: the shared per-flavor cache is hardlinked into the rootfs
# before a run and new downloads are linked back after it, so parallel runs
# never share apt's lock or a pacman .part file.
seed_cache() { # FLAVOR ROOTFS
    local fam dst
    fam=$(family_of "$1"); dst=$2$(pkg_cache_dir "$fam")
    mkdir -p "/w/cache/$1" "$dst"
    find "/w/cache/$1" -maxdepth 1 -type f -exec ln -f -t "$dst" {} + 2>/dev/null || true
}
harvest_cache() { # FLAVOR ROOTFS
    local fam dst f
    fam=$(family_of "$1"); dst=$2$(pkg_cache_dir "$fam")
    [ -d "$dst" ] || return 0
    find "$dst" -maxdepth 1 -type f \( -name '*.deb' -o -name '*.pkg.tar.*' \) -print0 |
        while IFS= read -r -d '' f; do
            [ -e "/w/cache/$1/${f##*/}" ] || ln "$f" "/w/cache/$1/${f##*/}" 2>/dev/null || true
        done
    find "$dst" -maxdepth 1 -type f \( -name '*.deb' -o -name '*.pkg.tar.*' \) -delete
    [ ! -d "$dst/partial" ] || find "$dst/partial" -mindepth 1 -delete
    find "$dst" -maxdepth 1 -name 'download-*' -exec rm -rf {} + 2>/dev/null || true
}

# --- downloads ---------------------------------------------------------------
dl() { curl -fL --retry 3 --retry-delay 3 --connect-timeout 30 -sS -o "$2.part" "$1" && mv -f "$2.part" "$2"; }

fetch() { # FLAVOR [refresh]
    local flavor=$1 refresh=${2:-0} d=/w/cache/dl
    mkdir -p "$d"
    case $flavor in
    debian-*)
        local arch bb out sha base digest
        arch=$(arch_of "$flavor"); out=$d/debian-sid-$arch-rootfs.tar.gz
        [ "$refresh" = 1 ] || [ ! -s "$out" ] || return 0
        case $arch in amd64) bb=amd64 ;; arm64) bb=arm64v8 ;; esac
        # Same source and check as DebianDockerResolver.kt: pin the branch tip,
        # read the OCI manifest's layer digest, verify the rootfs against it.
        sha=$(curl -fsSL -H 'Accept: application/vnd.github+json' \
            "https://api.github.com/repos/debuerreotype/docker-debian-artifacts/commits/dist-$bb" | jq -r .sha)
        [ "${#sha}" = 40 ] || die "could not resolve the debuerreotype dist-$bb commit"
        base=https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/$sha/sid/oci/blobs
        digest=$(curl -fsSL "$base/image-manifest.json" | jq -r '.layers[0].digest' | sed 's/^sha256://')
        say "downloading Debian sid $arch rootfs ($sha)"
        dl "$base/rootfs.tar.gz" "$out.new"
        echo "$digest  $out.new" | sha256sum -c --quiet || die "Debian rootfs sha256 mismatch"
        mv -f "$out.new" "$out"
        ;;
    arch-x86_64|arch-aarch64)
        local url key out
        if [ "$flavor" = arch-x86_64 ]; then
            url=https://geo.mirror.pkgbuild.com/iso/latest/archlinux-bootstrap-x86_64.tar.zst
            key=/keys/arch_signing_key.asc; out=$d/archlinux-bootstrap-x86_64.tar.zst
        else
            url=https://fl.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz
            key=/keys/archlinuxarm_signing_key.asc; out=$d/ArchLinuxARM-aarch64-latest.tar.gz
        fi
        [ "$refresh" = 1 ] || [ ! -s "$out" ] || return 0
        say "downloading $url"
        dl "$url" "$out.new"
        dl "$url.sig" "$out.sig"
        # Same trust root as the app: the signing key shipped in res/raw.
        local kr; kr=$(mktemp)
        gpg --batch --dearmor <"$key" >"$kr"
        gpgv --keyring "$kr" "$out.sig" "$out.new" || die "bad signature on $url"
        rm -f "$kr"
        mv -f "$out.new" "$out"
        ;;
    *) die "unknown flavor $flavor" ;;
    esac
}

# --- base rootfs, mirroring AptCommon.kt / ArchPacmanCommon.kt ---------------
write_shell_defaults() {
    mkdir -p "$1/root" "$1/usr/lib/tawc"
    printf '# TAWC shell and prompt defaults:\n[ -f /usr/lib/tawc/bashrc ] && . /usr/lib/tawc/bashrc\n' >"$1/root/.bashrc"
    printf '[ -f ~/.bashrc ] && . ~/.bashrc\n' >"$1/root/.bash_profile"
    printf 'case $- in *i*) ;; *) return ;; esac\n' >"$1/usr/lib/tawc/bashrc"
}

configure_debian() { # ROOTFS
    local r=$1 p ex
    split_words DEB_PATH_EXCLUDES ex
    rm -f "$r/etc/resolv.conf"; echo nameserver 8.8.8.8 >"$r/etc/resolv.conf"
    rm -f "$r/etc/apt/sources.list"
    mkdir -p "$r/etc/apt/sources.list.d" "$r/etc/apt/apt.conf.d" "$r/etc/dpkg/dpkg.cfg.d" "$r/etc/profile.d"
    cat >"$r/etc/apt/sources.list.d/tawc.sources" <<'EOF'
Types: deb
URIs: http://deb.debian.org/debian
Suites: sid
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
EOF
    rm -f "$r/etc/apt/sources.list.d/debian.sources"
    cat >"$r/etc/apt/apt.conf.d/90tawc" <<'EOF'
APT::Install-Recommends "0";
APT::Install-Suggests "0";
APT::Sandbox::User "root";
Acquire::Languages "none";
Dpkg::Use-Pty "0";
Binary::apt::APT::Keep-Downloaded-Packages "0";
APT::Archives::MaxAge "0";
APT::Update::Post-Invoke-Success { "rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb || true"; };
DPkg::Post-Invoke { "rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb || true"; };
EOF
    for p in "${ex[@]}"; do echo "path-exclude=$p"; done >"$r/etc/dpkg/dpkg.cfg.d/01-tawc-noextract"
    cat >"$r/etc/profile.d/tawc.sh" <<'EOF'
# TAWC apt-family rootfs defaults.
case ":${PATH:-}:" in
  *:/usr/games:*) ;;
  *) PATH="${PATH:+$PATH:}/usr/games" ;;
esac
export PATH
EOF
    write_shell_defaults "$r"
    for p in "${ex[@]}"; do rm -rf "${r:?}${p%/\*}"; done
    rm -rf "$r/var/cache/apt/archives"
    mkdir -p "$r/var/cache/apt/archives/partial"
}

configure_arch() { # ROOTFS FLAVOR
    local r=$1 flavor=$2 conf=$1/etc/pacman.conf line p noex purge globs
    split_words ARCH_NOEXTRACT noex; split_words ARCH_PURGE_PATHS purge; split_words ARCH_PURGE_GLOBS globs
    rm -f "$r/etc/resolv.conf"; echo nameserver 8.8.8.8 >"$r/etc/resolv.conf"
    grep -q '^DisableSandbox' "$conf" || sed -i '/^SigLevel/a DisableSandbox' "$conf"
    sed -i 's/^CheckSpace/#CheckSpace/' "$conf"
    if [ "$flavor" = arch-x86_64 ]; then p="linux"; else p="linux-aarch64"; fi
    grep -q '^IgnorePkg' "$conf" || sed -i "/#CheckSpace/a IgnorePkg = $p linux-firmware linux-firmware-*" "$conf"
    if ! grep -q '^# tawc-no-extract' "$conf"; then
        line=$(awk '/^\[/ && !/^\[options\]/{print NR; exit}' "$conf")
        {
            head -n $((line - 1)) "$conf"
            echo "# tawc-no-extract: drop docs/locales/firmware/modules/boot from every"
            echo "# pacman -S transaction. Reduces install time and disk footprint."
            for p in "${noex[@]}"; do echo "NoExtract = $p"; done
            echo
            tail -n +"$line" "$conf"
        } >"$conf.new"
        mv "$conf.new" "$conf"
    fi
    if [ "$flavor" = arch-x86_64 ]; then
        echo 'Server = https://geo.mirror.pkgbuild.com/$repo/os/$arch' >"$r/etc/pacman.d/mirrorlist"
    else
        printf '%s\n' "${ARCH_ALARM_MIRRORS//|/$'\n'}" >"$r/etc/pacman.d/mirrorlist"
    fi
    mkdir -p "$r/etc/pacman.d/hooks"
    cat >"$r/etc/pacman.d/hooks/tawc-clear-cache.hook" <<'EOF'
[Trigger]
Operation = Install
Operation = Upgrade
Type = Package
Target = *

[Action]
Description = tawc: clearing package cache
When = PostTransaction
Exec = /usr/bin/find /var/cache/pacman/pkg -mindepth 1 -delete
EOF
    write_shell_defaults "$r"
    for p in "${purge[@]}"; do rm -rf "${r:?}$p"; done
    # shellcheck disable=SC2086
    for p in "${globs[@]}"; do rm -f "$r"$p 2>/dev/null || true; done
}

base() { # FLAVOR REBUILD REFRESH
    local flavor=$1 rebuild=$2 refresh=$3 fam arch b=/w/base/$1 t=/w/base/$1.new
    fam=$(family_of "$flavor"); arch=$(arch_of "$flavor")
    if [ -d "$b" ] && [ "$rebuild" != 1 ]; then say "base $flavor exists"; return 0; fi
    fetch "$flavor" "$refresh"
    say "building base $flavor"
    rm -rf "$t"; mkdir -p "$t"
    CUR_ROOT=$t; CUR_KEEP=0
    case $flavor in
    debian-*)
        tar -xzpf "/w/cache/dl/debian-sid-$arch-rootfs.tar.gz" -C "$t" --numeric-owner
        configure_debian "$t"
        # Test-only: keep downloaded .debs (harvested into the shared cache).
        cat >"$t/etc/apt/apt.conf.d/zz-tawc-test-keep-debs" <<'EOF'
#clear DPkg::Post-Invoke;
#clear APT::Update::Post-Invoke;
#clear APT::Update::Post-Invoke-Success;
Binary::apt::APT::Keep-Downloaded-Packages "1";
APT::Keep-Downloaded-Packages "1";
EOF
        seed_cache "$flavor" "$t"
        chroot_up "$t"
        in_chroot "$t" /bin/sh -ec "
            export DEBIAN_FRONTEND=noninteractive
            apt-get update
            apt-get -y dist-upgrade
            apt-get -y install --no-install-recommends $DEB_BASE_PKGS"
        ;;
    arch-*)
        if [ "$flavor" = arch-x86_64 ]; then
            tar --zstd -xpf /w/cache/dl/archlinux-bootstrap-x86_64.tar.zst -C "$t" --numeric-owner --strip-components=1 \
                --warning=no-unknown-keyword
            keyring=archlinux; cruft="linux $ARCH_CRUFT"
        else
            tar -xzpf /w/cache/dl/ArchLinuxARM-aarch64-latest.tar.gz -C "$t" --numeric-owner --warning=no-unknown-keyword
            keyring=archlinuxarm; cruft="linux-aarch64 $ARCH_CRUFT"
        fi
        configure_arch "$t" "$flavor"
        # Test-only: keep downloaded packages (harvested into the shared cache).
        rm -f "$t/etc/pacman.d/hooks/tawc-clear-cache.hook"
        seed_cache "$flavor" "$t"
        chroot_up "$t"
        in_chroot "$t" /bin/sh -ec "
            pacman-key --init
            pacman-key --populate $keyring
            installed=''
            for pkg in $cruft; do pacman -Qq \$pkg >/dev/null 2>&1 && installed=\"\$installed \$pkg\"; done
            [ -z \"\$installed\" ] || pacman -Rdd --noconfirm --noscriptlet \$installed
            pacman -Syyu --needed --noconfirm $ARCH_BASE_PKGS"
        ;;
    esac
    chroot_down "$t"
    harvest_cache "$flavor" "$t"
    mkdir -p "$t/usr/share/tawc/apps"
    rm -rf "$b"; mv "$t" "$b"; CUR_ROOT=""
    date -u +%Y-%m-%dT%H:%MZ >"$b.built"
    say "base $flavor ready ($(($(rootfs_kb "$b") / 1024)) MB)"
}

# --- one run.sh invocation in a fresh copy of a base -------------------------
run() { # FLAVOR RUNNAME KEEP TIMEOUT RESULTFILE ID...
    local flavor=$1 name=$2 keep=$3 tmo=$4 result=$5 fam r=/w/runs/$2 before after rc id p missing=""
    shift 5
    fam=$(family_of "$flavor")
    [ -d "/w/base/$flavor" ] || die "base $flavor missing"
    mkdir -p /w/runs
    rm -rf "$r"
    CUR_ROOT=$r; CUR_KEEP=$keep
    say "copying base $flavor"
    cp -a "/w/base/$flavor" "$r"
    before=$(rootfs_kb "$r")
    seed_cache "$flavor" "$r"
    chroot_up "$r"
    say "run.sh $fam $*"
    set +e
    timeout -k 30 "$tmo" chroot "$r" /usr/bin/env -i HOME=/root USER=root LOGNAME=root SHELL=/bin/bash \
        TMPDIR=/tmp TERM="${TERM:-xterm-256color}" PATH="$GUEST_PATH" ${TEST_ENV:-} \
        bash /usr/share/tawc/apps/run.sh "$fam" "$@" </dev/null
    rc=$?
    set -e
    say "run.sh exited $rc"
    for id in "$@"; do
        case $id in pkg:*) continue ;; esac
        while IFS= read -r p; do
            [ -n "$p" ] || continue
            if [ -e "$r$p" ] || [ -L "$r$p" ]; then say "ok      $id $p"; else say "MISSING $id $p"; missing="$missing $id:$p"; fi
        done < <(jq -r --arg f "$fam" '.installed[$f] // [] | .[]' "/apps/$id/app.json")
    done
    if [ -n "${POST_CMD:-}" ]; then in_chroot "$r" bash -c "$POST_CMD" || true; fi
    chroot_down "$r"
    harvest_cache "$flavor" "$r"
    after=$(rootfs_kb "$r")
    printf 'rc=%s\nbefore_kb=%s\nafter_kb=%s\nmissing=%s\n' "$rc" "$before" "$after" "${missing# }" >"$result"
    say "delta $(((after - before) / 1024)) MB"
    if [ "$keep" = 1 ]; then say "kept $r"; fi
}

shell() { # FLAVOR RUNNAME
    local r=/w/runs/$2
    rm -rf "$r"
    CUR_ROOT=$r; CUR_KEEP=0
    cp -a "/w/base/$1" "$r"
    seed_cache "$1" "$r"
    chroot_up "$r"
    in_chroot "$r" bash -l || true
}

cmd=$1; shift
case $cmd in
base) base "$@" ;;
run) run "$@" ;;
shell) shell "$@" ;;
rm) # Work-dir relative paths or globs, e.g. runs/123-*.
    for p in "$@"; do
        case $p in /*|*..*) die "bad path $p" ;; esac
        for x in /w/$p; do [ ! -e "$x" ] || rm -rf "$x"; done
    done ;;
*) die "unknown inner command $cmd" ;;
esac
exit 0
fi

# ---------------------------------------------------------------------------
# Host side.
# ---------------------------------------------------------------------------
REPO=$(cd "$(dirname "$SELF")/.." && pwd)
APPS=$REPO/app/src/main/assets/apps
WORK=${TAWC_APPSCRIPTS_WORK:-$REPO/tmp/app-scripts}
KEYS=$REPO/app/src/main/res/raw
APT_KT=$REPO/app/src/main/java/me/phie/tawc/install/distro/apt/AptCommon.kt
PAC_KT=$REPO/app/src/main/java/me/phie/tawc/install/distro/arch/ArchPacmanCommon.kt
ALARM_KT=$REPO/app/src/main/java/me/phie/tawc/install/distro/arch/ArchLinuxArm.kt
HELPER=tawc-appscripts-helper:1
PREFIX=tawc-appscripts-$$
ALL_FLAVORS="debian-amd64 debian-arm64 arch-x86_64 arch-aarch64"
TIMEOUT=${TAWC_APPSCRIPTS_TIMEOUT:-4h}
# Extra guest env for run.sh. Tests answer debconf questions with defaults
# (stdin is /dev/null, so any other prompt fails the app instead of hanging).
export TEST_ENV=${TEST_ENV-DEBIAN_FRONTEND=noninteractive}

die() { echo "test-app-scripts: $*" >&2; exit 1; }
usage() { sed -n '2,/^set -euo/p' "$SELF" | sed '$d; s/^# \{0,1\}//'; exit "${1:-0}"; }

command -v docker >/dev/null || die "docker is missing"
[ -f "$APPS/run.sh" ] || die "missing $APPS/run.sh"

# A `val NAME... = listOf(...)` string list from a Kotlin file, comments stripped.
kt_list() {
    sed -n "/val $2\b[^=]*= listOf(/,/^ *)/p" "$1" | sed 's://.*$::' | grep -o '"[^"]*"' | tr -d '"' | tr '\n' ' '
}

export DEB_BASE_PKGS DEB_PATH_EXCLUDES ARCH_BASE_PKGS ARCH_NOEXTRACT ARCH_CRUFT ARCH_PURGE_PATHS ARCH_PURGE_GLOBS ARCH_ALARM_MIRRORS
DEB_BASE_PKGS=$(kt_list "$APT_KT" DEFAULT_BASE_PACKAGES)
DEB_PATH_EXCLUDES=$(kt_list "$APT_KT" PATH_EXCLUDES)
ARCH_BASE_PKGS=$(kt_list "$PAC_KT" DEFAULT_BASE_PACKAGES)
ARCH_NOEXTRACT=$(kt_list "$PAC_KT" NO_EXTRACT_PATTERNS)
ARCH_CRUFT=$(kt_list "$PAC_KT" SHARED_CRUFT_PACKAGES)
ARCH_PURGE_PATHS=$(kt_list "$PAC_KT" POST_EXTRACT_PURGE_PATHS)
ARCH_PURGE_GLOBS=$(kt_list "$PAC_KT" POST_EXTRACT_PURGE_GLOBS)
ARCH_ALARM_MIRRORS=$(sed -n '/val DEFAULT_MIRROR_BASES\b[^=]*= listOf(/,/^ *)/p' "$ALARM_KT" | grep -o '"https\?://[^"]*"' | tr -d '"' | sed 's|^|Server = |; s|$|/$arch/$repo|' | paste -sd'|')
for v in DEB_BASE_PKGS DEB_PATH_EXCLUDES ARCH_BASE_PKGS ARCH_NOEXTRACT ARCH_CRUFT ARCH_PURGE_PATHS ARCH_PURGE_GLOBS ARCH_ALARM_MIRRORS; do
    [ -n "${!v// /}" ] || die "could not read $v from the Kotlin installer sources"
done

need_binfmt() {
    if ! grep -qs '^enabled' /proc/sys/fs/binfmt_misc/qemu-aarch64; then
        echo "arm64 emulation is not registered (it resets on host reboot). Register it with:" >&2
        echo "  docker run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3 --install arm64" >&2
        exit 1
    fi
}

ensure_helper() {
    docker image inspect "$HELPER" >/dev/null 2>&1 && return 0
    echo "building helper image $HELPER"
    docker build -q -t "$HELPER" - >/dev/null <<'EOF'
FROM debian:sid
RUN apt-get update && apt-get install -y --no-install-recommends \
        ca-certificates curl gnupg gpgv jq zstd xz-utils file \
    && rm -rf /var/lib/apt/lists/*
EOF
}

cleanup() {
    local ids
    ids=$(docker ps -aq --filter "name=^$PREFIX-" 2>/dev/null || true)
    [ -z "$ids" ] || docker rm -f $ids >/dev/null 2>&1 || true
    if [ "${KEEP:-0}" != 1 ] && compgen -G "$WORK/runs/$$-*" >/dev/null; then
        docker run --rm --name "$PREFIX-cleanup" -v "$WORK:/w" -v "$SELF:/harness.sh:ro" "$HELPER" \
            bash /harness.sh __inner rm "runs/$$-*" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# inner NAME TTYFLAG ARGS...: one helper container running an inner command.
inner() {
    local name=$1 tty=$2; shift 2
    docker run --rm $tty --privileged --name "$PREFIX-$name" \
        -v "$WORK:/w" -v "$APPS:/apps:ro" -v "$KEYS:/keys:ro" -v "$SELF:/harness.sh:ro" \
        -e DEB_BASE_PKGS -e DEB_PATH_EXCLUDES -e ARCH_BASE_PKGS -e ARCH_NOEXTRACT -e ARCH_CRUFT \
        -e ARCH_PURGE_PATHS -e ARCH_PURGE_GLOBS -e ARCH_ALARM_MIRRORS -e TEST_ENV -e POST_CMD \
        "$HELPER" bash /harness.sh __inner "$@"
}

check_flavor() { case " $ALL_FLAVORS " in *" $1 "*) ;; *) die "unknown flavor $1 (one of: $ALL_FLAVORS)" ;; esac; }
is_arm() { case $1 in *-arm64|*-aarch64) return 0 ;; esac; return 1; }

ensure_base() { # FLAVOR [REBUILD REFRESH]
    is_arm "$1" && need_binfmt
    if [ ! -d "$WORK/base/$1" ] || [ "${2:-0}" = 1 ]; then
        echo "base $1: building (log: $WORK/logs/base-$1.log)"
        inner "base-$1" -t base "$1" "${2:-0}" "${3:-0}" >"$WORK/logs/base-$1.log" 2>&1 ||
            die "base $1 failed, see $WORK/logs/base-$1.log"
        echo "base $1: $(tail -n 1 "$WORK/logs/base-$1.log" | tr -d '\r')"
    fi
}

# App metadata, read with sed (app.json keeps one key per line).
app_ids() { local d; for d in "$APPS"/*/app.json; do d=${d%/app.json}; echo "${d##*/}"; done; }
app_needs() { sed -n 's/^ *"needs": *\[\(.*\)\].*/\1/p' "$APPS/$1/app.json" | tr -d '" ' | tr ',' ' '; }
app_name() { sed -n 's/^ *"name": *"\([^"]*\)".*/\1/p' "$APPS/$1/app.json"; }
app_has() { # ID FAMILY
    [ -f "$APPS/$1/$2.sh" ] && sed -n '/"installed"/p' "$APPS/$1/app.json" | grep -q "\"$2\""
}
# Install order for a set of ids: needs first, each id once.
order_ids() {
    local -A seen=()
    local out=()
    visit() { local i n; [ -n "${seen[$1]:-}" ] && return; seen[$1]=1; for n in $(app_needs "$1"); do visit "$n"; done; out+=("$1"); }
    for i in "$@"; do
        # A package instead of an app (run.sh).
        case $i in pkg:*) out+=("$i"); continue ;; esac
        [ -f "$APPS/$i/app.json" ] || die "no app $i"
        visit "$i"
    done
    echo "${out[@]}"
}
family_flavor() { # FAMILY MODE -> flavor
    case $1-$2 in debian-size) echo debian-amd64 ;; arch-size) echo arch-x86_64 ;;
        debian-functional) echo debian-arm64 ;; arch-functional) echo arch-aarch64 ;; esac
}
ceil10() { local mb=$((($1 + 1023) / 1024)); echo $((((mb + 9) / 10) * 10)); }
result_get() { sed -n "s/^$2=//p" "$1" 2>/dev/null; }

mkdir -p "$WORK/logs" "$WORK/results" "$WORK/cache"
[ $# -gt 0 ] || usage 1
cmd=$1; shift
case $cmd in
-h|--help|help) usage 0 ;;

base)
    rebuild=0; refresh=0; flavors=()
    for a; do case $a in --rebuild) rebuild=1 ;; --refresh) rebuild=1; refresh=1 ;; *) check_flavor "$a"; flavors+=("$a") ;; esac; done
    [ ${#flavors[@]} -gt 0 ] || read -ra flavors <<<"$ALL_FLAVORS"
    ensure_helper
    pids=()
    for f in "${flavors[@]}"; do ensure_base "$f" "$rebuild" "$refresh" & pids+=($!); done
    fail=0; for p in "${pids[@]}"; do wait "$p" || fail=1; done
    exit $fail
    ;;

size)
    # --reuse: no runs, just the table (and --write) from the last results.
    write=0; reuse=0; jobs=4; fams="debian arch"; ids=()
    while [ $# -gt 0 ]; do
        case $1 in --write) write=1 ;; --reuse) reuse=1 ;; -j) jobs=$2; shift ;; --family) fams=$2; shift ;; *) ids+=("$1") ;; esac
        shift
    done
    [ ${#ids[@]} -gt 0 ] || mapfile -t ids < <(app_ids)
    stamp=$(date +%Y%m%d-%H%M)
    if [ "$reuse" != 1 ]; then
        ensure_helper
        for fam in $fams; do ensure_base "$(family_flavor "$fam" size)" & done
        wait
        for fam in $fams; do
            flavor=$(family_flavor "$fam" size)
            for id in "${ids[@]}"; do
                app_has "$id" "$fam" || continue
                while [ "$(jobs -rp | wc -l)" -ge "$jobs" ]; do wait -n || true; done
                res=$WORK/results/size-$flavor-$id.txt; rm -f "$res"
                log=$WORK/logs/size-$flavor-$id.log
                # shellcheck disable=SC2046
                (inner "size-$flavor-$id" -t run "$flavor" "$$-size-$flavor-$id" 0 "$TIMEOUT" "/w/results/${res##*/}" \
                    $(order_ids "$id") >"$log" 2>&1 || true
                 echo "$(date +%H:%M) $flavor $id: $(result_get "$res" rc | sed 's/^0$/ok/; s/^[1-9].*/FAILED/; s/^$/no result/')") &
            done
        done
        wait
    fi
    printf '\n%-22s %10s %10s\n' app debian arch
    for id in "${ids[@]}"; do
        row=$(printf '%-22s' "$id")
        for fam in debian arch; do
            flavor=$(family_flavor "$fam" size); res=$WORK/results/size-$flavor-$id.txt; cell=-
            if [[ " $fams " == *" $fam "* ]] && app_has "$id" "$fam"; then
                rc=$(result_get "$res" rc); missing=$(result_get "$res" missing)
                if [ "$rc" = 0 ] && [ -z "$missing" ]; then
                    mb=$(ceil10 $(($(result_get "$res" after_kb) - $(result_get "$res" before_kb))))
                    cell=$mb
                    if [ "$write" = 1 ]; then
                        sed -i -E "s/(\"size\": *\{[^}]*\"$fam\": *)[0-9]+/\1$mb/" "$APPS/$id/app.json"
                    fi
                else
                    cell="FAIL(${rc:-?})"
                    [ -z "$missing" ] || cell="MISSING"
                fi
            fi
            row+=$(printf ' %10s' "$cell")
        done
        echo "$row"
    done | tee "$WORK/results/size-$stamp.txt"
    ;;

functional)
    keep=0; fams="debian arch"; ids=()
    while [ $# -gt 0 ]; do
        case $1 in --keep) keep=1 ;; --family) fams=$2; shift ;; *) ids+=("$1") ;; esac
        shift
    done
    KEEP=$keep
    need_binfmt
    ensure_helper
    [ ${#ids[@]} -gt 0 ] || mapfile -t ids < <(app_ids)
    for fam in $fams; do ensure_base "$(family_flavor "$fam" functional)" & done
    wait
    for fam in $fams; do
        flavor=$(family_flavor "$fam" functional)
        famids=(); for id in "${ids[@]}"; do app_has "$id" "$fam" && famids+=("$id"); done
        read -ra famids <<<"$(order_ids "${famids[@]}")"
        res=$WORK/results/functional-$flavor.txt; rm -f "$res"
        log=$WORK/logs/functional-$flavor.log
        echo "functional $flavor: ${#famids[@]} apps (log: $log)"
        (inner "functional-$flavor" -t run "$flavor" "$$-functional-$flavor" "$keep" "$TIMEOUT" \
            "/w/results/${res##*/}" "${famids[@]}" >"$log" 2>&1 || true
         failed=$(tr -d '\r' <"$log" | sed 's/\x1b\[[0-9;]*m//g' | sed -n 's/^Failed: \(.*\) (see the output above)$/\1/p')
         echo "$(date +%H:%M) $flavor: run.sh rc=$(result_get "$res" rc) failed=[${failed}] missing=[$(result_get "$res" missing)]") &
    done
    wait
    ;;

run)
    keep=0
    [ "${1:-}" = --keep ] && { keep=1; shift; }
    [ $# -ge 2 ] || usage 1
    flavor=$1; shift; check_flavor "$flavor"
    KEEP=$keep
    ensure_helper; ensure_base "$flavor"
    res=$WORK/results/run-$flavor.txt
    inner "run-$flavor" -t run "$flavor" "$$-run-$flavor" "$keep" "$TIMEOUT" "/w/results/${res##*/}" $(order_ids "$@") 2>&1 |
        tee "$WORK/logs/run-$flavor.log"
    cat "$res"
    ;;

shell)
    [ $# -eq 1 ] || usage 1
    check_flavor "$1"; ensure_helper; ensure_base "$1"
    inner "shell-$1" -it shell "$1" "$$-shell-$1"
    ;;

clean)
    ensure_helper
    targets=("runs")
    [ "${1:-}" = --all ] && targets+=("base" "cache")
    docker run --rm --name "$PREFIX-clean" -v "$WORK:/w" -v "$SELF:/harness.sh:ro" "$HELPER" \
        bash /harness.sh __inner rm "${targets[@]}"
    ;;

*) usage 1 ;;
esac
