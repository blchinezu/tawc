#!/bin/bash
# TAWC's Android Debloater: adb to this device itself (notes/debloater.md).
#   link.sh pair ADDRESS        the pairing code on stdin
#   link.sh shell ADDRESS APK   then ShellHelper's requests on stdin
# With a key and a server of its own. The server listens on a socket file:
# on its usual port every Android app could use the connection.
exec 2>&1
umask 077
export HOME=/root/.local/state/tawc-debloater
export LOGNAME=TAWC HOSTNAME=${TAWC_DEBLOATER_NAME:-tawc}
export ADB_SERVER_SOCKET=localfilesystem:$HOME/adb.sock
# No search for other devices.
export ADB_MDNS=0 ADB_MDNS_AUTO_CONNECT=0
unset ANDROID_ADB_SERVER_PORT ANDROID_ADB_SERVER_ADDRESS ANDROID_USER_HOME ANDROID_SDK_HOME ADB_VENDOR_KEYS ADB_TRACE

mkdir -p "$HOME" || exit 1
rm -f "$HOME/adb.sock"
adb nodaemon server </dev/null >"$HOME/adb.log" 2>&1 &
server=$!
trap 'kill $server 2>/dev/null; rm -f "$HOME/adb.sock"' EXIT
for _ in {1..200}; do
    [ -S "$HOME/adb.sock" ] && break
    kill -0 $server 2>/dev/null || { cat "$HOME/adb.log"; echo "TAWC-ADB server"; exit 1; }
    sleep 0.05
done

case $1 in
pair)
    read -r code
    adb pair "$2" "$code"
    # Debian's adb doesn't say why it failed.
    grep -a pairing_ "$HOME/adb.log" | tail -n 3
    ;;
shell)
    out=$(adb connect "$2")
    echo "$out"
    case $out in "connected to "* | "already connected to "*) ;; *) echo "TAWC-ADB connect"; exit 1 ;; esac
    # The end of the connection doesn't end it: updating TAWC cuts that.
    adb -s "$2" shell -T "trap '' HUP PIPE; CLASSPATH='$3' exec app_process /system/bin me.phie.tawc.debloat.ShellHelper"
    ;;
esac
