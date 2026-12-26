#!/bin/bash
# Gives apps installed by an older TAWC what their install scripts add today:
#   bash upkeep.sh <debian|arch> [packages|files]
# "files" leaves out everything that needs the package manager.
# TAWC runs it by itself, in the background, when something is missing
# (AppUpkeep.kt decides, with the same paths). See notes/app-installer.md.

TAWC_APPS_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
export TAWC_APPS_DIR
# shellcheck source=_lib/common.sh
. "$TAWC_APPS_DIR/_lib/common.sh"
TAWC_FAMILY=${1:?usage: upkeep.sh debian|arch [packages|files]}
export TAWC_FAMILY DEBIAN_FRONTEND=noninteractive
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PATH
renice -n 10 $$ >/dev/null 2>&1

if [ -e /usr/bin/nautilus ] && [ ! -e /usr/local/bin/nautilus ]; then
    # shellcheck source=nautilus/thumbnails.sh
    . "$TAWC_APPS_DIR/nautilus/thumbnails.sh" || exit 1
fi
# The wrapper of 1.60.5 and older drew Audacity in software, without waveforms.
if [ -e /usr/bin/audacity ] && grep -qs 'render Qt Quick in software' /usr/local/bin/audacity; then
    # shellcheck source=audacity/wrapper.sh
    . "$TAWC_APPS_DIR/audacity/wrapper.sh" || exit 1
fi
[ "${2:-packages}" = packages ] || exit 0
tawc_apt_cache

# There while packages are being changed: a run that was cut off is finished
# by the next one, which starts by repairing dpkg.
running=/etc/tawc/upkeep-running
# Set up once each; removing them later is up to the user.
codecs=/etc/tawc/browser-codecs
notifications=/etc/tawc/browser-notifications
mkdir -p /etc/tawc

case $TAWC_FAMILY in
debian)
    tawc_wait_for apt apt-get dpkg aptitude synaptic unattended-upgr packagekitd || exit 1
    : >$running
    dpkg --configure -a || exit 1
    apt-get "${TAWC_APT_OPTS[@]}" update || { rm -f $running; exit 1; }
    ;;
arch)
    # No -Syu behind the user's back, so packages come from the lists as they
    # are; if the mirror has moved on, this works after the next system update.
    tawc_wait_for pacman || exit 1
    ;;
*) exit 2 ;;
esac

libs=()
for lib in /opt/zen/libxul.so /usr/lib/firefox/libxul.so /usr/lib/firefox-esr/libxul.so; do
    [ ! -e $lib ] || libs+=("$lib")
done
status=0
if [ ! -e $codecs ]; then
    ok=1
    for lib in "${libs[@]}"; do tawc_browser_codecs "$lib" || ok=0; done
    if [ $ok = 1 ]; then : >$codecs; else status=1; fi
fi
if [ ! -e $notifications ]; then
    if [ ${#libs[@]} -eq 0 ] || tawc_browser_notifications; then : >$notifications; else status=1; fi
fi
rm -f $running
exit $status
