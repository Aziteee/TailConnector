#!/system/bin/sh
MODDIR=${0%/*}
if /system/bin/sh "$MODDIR/ctl.sh" status >/dev/null 2>&1; then
    /system/bin/sh "$MODDIR/ctl.sh" stop
else
    /system/bin/sh "$MODDIR/ctl.sh" start
fi
