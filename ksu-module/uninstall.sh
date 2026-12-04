#!/system/bin/sh
MODDIR=${0%/*}
/system/bin/sh "$MODDIR/ctl.sh" stop >/dev/null 2>&1 || true
rm -rf /data/adb/tailconnectord/run
