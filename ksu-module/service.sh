#!/system/bin/sh
MODDIR=${0%/*}

BOOT_WAIT=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    [ -e "$MODDIR/disable" ] || [ -e "$MODDIR/remove" ] && exit 0
    [ "$BOOT_WAIT" -lt 120 ] || exit 1
    sleep 1
    BOOT_WAIT=$((BOOT_WAIT + 1))
done

# Give Tailscale module (e.g. shellscaled) up to 15s to create its socket
TS_WAIT=0
while [ "$TS_WAIT" -lt 15 ]; do
    [ -S /data/adb/shellscaled/run/tailscaled.sock ] && break
    [ -S /data/adb/tailscale/run/tailscaled.sock ] && break
    [ -S /data/adb/tailscale/tmp/tailscaled.sock ] && break
    sleep 1
    TS_WAIT=$((TS_WAIT + 1))
done

chmod 0755 "$MODDIR/bin/tailconnectord" "$MODDIR/ctl.sh" "$MODDIR/action.sh" "$MODDIR/uninstall.sh" 2>/dev/null || true
exec /system/bin/sh "$MODDIR/ctl.sh" start
