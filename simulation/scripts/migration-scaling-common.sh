# Shared by test-migration-scaling.sh and test-migration-scaling-extended.sh, which source it: how a node is started,
# bounded, waited for and stopped.

# The simulation module directory, whatever the caller's working directory is.
SIM_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# The repository's Maven wrapper, so the build is the one the repository pins.
MVNW="$SIM_DIR/../mvnw"

# Every node runs under a time limit, so it cannot outlive a driver that was killed before its
# trap could run and go on holding the ports. From coreutils; on macOS it may be `gtimeout`.
TIMEOUT=$(command -v timeout || command -v gtimeout) || {
    echo "ERROR: neither timeout nor gtimeout is on PATH (install coreutils)"
    exit 1
}
# How long each entity count runs.
WINDOW_SECONDS="${WINDOW_SECONDS:-60}"

# Node2 lives longest: it is up while it and then Node1 get ready (up to 120 s and 300 s) and through the window. The
# limit grows with the window, so a long window is not cut off and reported as a crash.
NODE_LIMIT=$((540 + WINDOW_SECONDS))

# Results and node logs go under the worktree, not /tmp, so `lab-remote --fetch
# simulation/target/migration-scaling` brings them back from a lab host.
OUT_DIR="$SIM_DIR/target/migration-scaling"
mkdir -p "$OUT_DIR"

NODE1_PID=""
NODE2_PID=""
stop_nodes() {
    # Only the processes this script started. A pkill by class name would also end another
    # user's nodes on a shared host.
    for pid in $NODE1_PID $NODE2_PID; do
        kill "$pid" 2>/dev/null || true
    done
    for pid in $NODE1_PID $NODE2_PID; do
        wait "$pid" 2>/dev/null || true
    done
    NODE1_PID=""
    NODE2_PID=""
}
trap stop_nodes EXIT

port_in_use() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# A node left over from an earlier run still holds the ports; say so instead of measuring
# against it.
require_free_ports() {
    for port in 9000 9001; do
        if port_in_use $port; then
            echo "ERROR: port $port is in use; stop the old SimpleMigrationNode processes first"
            exit 1
        fi
    done
}

# start_node LOG NAME PORT PEER_PORT ENTITIES: start a node under the time limit. Its pid is
# left in STARTED_PID.
start_node() {
    cd "$SIM_DIR"
    # Empty the log here, before the node starts: a wait must not find the READY of the step before. The node appends,
    # so this is the only thing that empties it
    : > "$1"
    "$TIMEOUT" --kill-after=10 "$NODE_LIMIT" "$MVNW" -B -q process-classes exec:java -pl . \
      -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.benchmarks.SimpleMigrationNode" \
      -Dexec.args="$2 $3 $4 $5" \
      >> "$1" 2>&1 &
    STARTED_PID=$!
    echo "Started $2 (PID: $STARTED_PID)"
}

# wait_ready LOG PID SECONDS: wait until LOG has READY, the process dies, or the time is up.
# Leaves the seconds waited in WAITED; returns 0 on READY.
wait_ready() {
    local log=$1 pid=$2 limit=$3
    WAITED=0
    while [ "$WAITED" -lt "$limit" ]; do
        if grep -q 'READY' "$log" 2>/dev/null; then return 0; fi
        if ! kill -0 "$pid" 2>/dev/null; then return 1; fi
        sleep 1
        WAITED=$((WAITED + 1))
    done
    return 1
}

# The last MIGRATION_COUNT a node's log reports, or nothing.
last_count() { grep 'MIGRATION_COUNT' "$1" 2>/dev/null | tail -1 | awk '{print $3}'; }

# step_status NODE1_LOG NODE2_LOG: judge the step while both nodes are still up (stopping one makes the other's sends
# fail). Sets NODE1_MIGRATIONS, NODE2_MIGRATIONS and STATUS:
#   CRASHED      a node is no longer running
#   STALLED      both are alive and neither reported 100 ticks: too slow for this count on this host, not a crash
#   PARTIAL      one of them did not report
#   SEND_FAILED  a node gave up on a send (the channel logs "Failed to send"), so the counts are not of a clean run
#   OK           none of these
step_status() {
    STATUS=OK
    NODE1_MIGRATIONS=0
    NODE2_MIGRATIONS=0
    if ! kill -0 $NODE1_PID 2>/dev/null; then
        echo "ERROR: Node1 crashed during test! (see $1)"
        STATUS=CRASHED
    elif ! kill -0 $NODE2_PID 2>/dev/null; then
        echo "ERROR: Node2 crashed during test! (see $2)"
        STATUS=CRASHED
    else
        local first second
        first=$(last_count "$1")
        second=$(last_count "$2")
        if [ -z "$first" ] && [ -z "$second" ]; then
            STATUS=STALLED
        elif [ -z "$first" ] || [ -z "$second" ]; then
            STATUS=PARTIAL
        elif grep -q 'Failed to send' "$1" "$2"; then
            STATUS=SEND_FAILED
        fi
        NODE1_MIGRATIONS=${first:-0}
        NODE2_MIGRATIONS=${second:-0}
    fi
}

# Arithmetic to two decimals.
calc() { awk "BEGIN { printf \"%.2f\", $1 }"; }
