#!/usr/bin/env bash
# Measures the pause of an entity that changes nodes: packs the ownership nodes, runs a world of them on this machine
# for a while, and prints what `check` reports (decision and pause times). See simulation/doc/OWNERSHIP_NODES.md.
#
#   measure-ownership-pause.sh OUT [nodes=4] [seconds=180] [name=value ...]
#
# OUT is a directory for the worlds and the report. Every other name=value goes to `prepare` (entities, speed, tick,
# gossip, batch, ...). SKIP_BUNDLE=1 uses the bundle that is already in simulation/target.
set -euo pipefail

SIM_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:?usage: measure-ownership-pause.sh OUT [nodes=N] [seconds=S] [name=value ...]}"
shift
NODES=4
SECONDS_TO_RUN=180
SETTINGS=()
for arg in "$@"; do
    case "$arg" in
        nodes=*) NODES="${arg#nodes=}" ;;
        seconds=*) SECONDS_TO_RUN="${arg#seconds=}" ;;
        *=*) SETTINGS+=("$arg") ;;
        *) echo "not a setting: $arg" >&2; exit 2 ;;
    esac
done

if [ "${SKIP_BUNDLE:-0}" != 1 ]; then
    "$SIM_DIR/scripts/bundle-ownership-nodes.sh" > /dev/null
fi
BUNDLE="$SIM_DIR/target/ownership-nodes"
[ -x "$BUNDLE/ownership-node" ] || { echo "no bundle at $BUNDLE" >&2; exit 1; }

mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
WORLD="$OUT/world"
rm -rf "$WORLD"

# Free ports, asked of the system, so that two runs on one machine do not meet.
ADDRESSES="$(python3 - "$NODES" <<'EOF'
import socket, sys
held = []
for _ in range(int(sys.argv[1])):
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    held.append(s)
print(",".join("127.0.0.1:%d" % s.getsockname()[1] for s in held))
EOF
)"

PIDS=()
# The nodes of this run that are still there.
running_nodes() {
    local pid
    for pid in "${PIDS[@]:-}"; do
        if [ -n "$pid" ] && kill -0 "$pid" 2> /dev/null; then
            echo "$pid"
        fi
    done
}
# TERM first; what is still there a few seconds later is killed.
stop_nodes() {
    local pid waited
    for pid in $(running_nodes); do
        kill "$pid" 2> /dev/null || true
    done
    for ((waited = 0; waited < 5; waited++)); do
        [ -n "$(running_nodes)" ] || return 0
        sleep 1
    done
    for pid in $(running_nodes); do
        echo "node process $pid did not end on TERM: killing it" >&2
        kill -9 "$pid" 2> /dev/null || true
    done
}
trap stop_nodes EXIT

"$BUNDLE/ownership-node" prepare "$WORLD" "nodes=$ADDRESSES" ${SETTINGS[@]+"${SETTINGS[@]}"} > "$OUT/prepare.log" 2>&1

for ((i = 0; i < NODES; i++)); do
    JAVA_OPTS="${JAVA_OPTS:--Xmx1g}" "$BUNDLE/ownership-node" run "$WORLD" "$i" mode=form > "$OUT/node-$i.log" 2>&1 &
    PIDS+=("$!")
done

# One instant for all nodes: the entities stop then, and each node writes what it holds 30 s later and ends.
UNTIL="$(python3 -c "import datetime,sys; print((datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(seconds=int(sys.argv[1]))).strftime('%Y-%m-%dT%H:%M:%SZ'))" "$SECONDS_TO_RUN")"
for ((i = 0; i < NODES; i++)); do
    echo "$UNTIL" > "$WORLD/node-$i/until"
done

# A node gives up on its start after 120 s and settles for 30 s, so this is the longest a run takes: one deadline for
# all of them together.
DEADLINE=$((SECONDS_TO_RUN + 240))
END=$((SECONDS + DEADLINE))
FAILED=0
for pid in "${PIDS[@]}"; do
    while kill -0 "$pid" 2> /dev/null && [ "$SECONDS" -lt "$END" ]; do
        sleep 1
    done
    if kill -0 "$pid" 2> /dev/null; then
        echo "node process $pid still runs after $DEADLINE s" >&2
        FAILED=1
    else
        wait "$pid" || FAILED=1
    fi
done
[ "$FAILED" = 0 ] || { echo "a node did not end as it should; see $OUT/node-*.log" >&2; exit 1; }
PIDS=()

{
    echo "nodes=$NODES seconds=$SECONDS_TO_RUN settings=${SETTINGS[*]:-defaults}"
    "$BUNDLE/ownership-node" check "$WORLD"
} | tee "$OUT/report.txt"
