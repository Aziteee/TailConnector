#!/system/bin/sh
MODDIR=${0%/*}
DATA_DIR="/data/adb/tailconnectord"
RUN_DIR="$DATA_DIR/run"
LOG_DIR="$DATA_DIR/logs"
PID_FILE="$RUN_DIR/tailconnectord.pid"
LOG_FILE="$LOG_DIR/tailconnectord.log"
BIN="$MODDIR/bin/tailconnectord"

mkdir -p "$RUN_DIR" "$LOG_DIR"
chmod 0700 "$DATA_DIR" "$RUN_DIR" "$LOG_DIR" 2>/dev/null || true

is_running() {
    if [ -f "$PID_FILE" ]; then
        PID=$(cat "$PID_FILE" 2>/dev/null)
        if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
            echo "$PID"
            return 0
        fi
    fi
    return 1
}

rotate_log_if_needed() {
    if [ -f "$LOG_FILE" ]; then
        SIZE=$(wc -c < "$LOG_FILE" 2>/dev/null || echo 0)
        if [ "$SIZE" -gt 1048576 ]; then
            mv -f "$LOG_FILE" "$LOG_FILE.1"
        fi
    fi
}

case "${1:-status}" in
    start)
        if PID=$(is_running); then
            echo "tailconnectord already running (pid=$PID)"
            exit 0
        fi
        [ -e "$MODDIR/disable" ] && { echo "module disabled"; exit 1; }
        chmod 0755 "$BIN" 2>/dev/null || true
        rotate_log_if_needed
        nohup "$BIN" --data-dir "$DATA_DIR" >> "$LOG_FILE" 2>&1 </dev/null &
        NEW_PID=$!
        echo "$NEW_PID" > "$PID_FILE"
        sleep 1
        if kill -0 "$NEW_PID" 2>/dev/null; then
            echo "tailconnectord started (pid=$NEW_PID)"
            exit 0
        else
            rm -f "$PID_FILE"
            echo "tailconnectord failed to start"
            exit 1
        fi
        ;;
    stop)
        if PID=$(is_running); then
            kill "$PID" 2>/dev/null || true
            I=0
            while [ "$I" -lt 10 ] && kill -0 "$PID" 2>/dev/null; do
                sleep 1
                I=$((I + 1))
            done
            kill -0 "$PID" 2>/dev/null && kill -9 "$PID" 2>/dev/null || true
        fi
        rm -f "$PID_FILE" "$RUN_DIR/control.sock"
        echo "tailconnectord stopped"
        ;;
    restart)
        "$0" stop
        "$0" start
        ;;
    status)
        if PID=$(is_running); then
            echo "running:$PID"
            exit 0
        else
            echo "stopped"
            exit 1
        fi
        ;;
    *)
        echo "Usage: $0 {start|stop|restart|status}"
        exit 2
        ;;
esac
