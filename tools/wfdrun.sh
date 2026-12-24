#!/system/bin/sh
# wfdrun.sh — start the WFD handshake once Windows joins (one-off diagnostic)
#
# Polls p2p0's neighbors and runs wfdsink on the first active client.
# Start this first, then cast from Windows any time.
#
# Usage (needs root): sh /data/local/tmp/wfdrun.sh [total seconds]

DEADLINE=${1:-600}
START=$(date +%s)
LAST_IP=""

echo "Waiting for Windows to join the P2P group, up to ${DEADLINE} seconds..."

while [ $(( $(date +%s) - START )) -lt "$DEADLINE" ]; do
    # Skip stale FAILED / INCOMPLETE entries
    # This toybox has no awk; use cut
    IP=$(ip neigh show dev p2p0 2>/dev/null \
         | grep -vE "FAILED|INCOMPLETE" \
         | cut -d' ' -f1 | head -1)

    if [ -n "$IP" ]; then
        if [ "$IP" != "$LAST_IP" ]; then
            echo ""
            echo "=== Found client $IP, starting the WFD handshake ==="
            LAST_IP="$IP"
        fi
        # wfdsink retries by itself; returns when the handshake ends
        /data/local/tmp/wfdsink "$IP" 7236 19000
        echo "=== This handshake is over, waiting for the next connection ==="
        LAST_IP=""
    fi
    sleep 2
done

echo "Timed out waiting"
