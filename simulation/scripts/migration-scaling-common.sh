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
# Node2 lives longest: it is up while Node1 gets ready (up to 300 s) and through the window.
NODE_LIMIT=600

# How long each entity count runs.
WINDOW_SECONDS="${WINDOW_SECONDS:-60}"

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
    "$TIMEOUT" --kill-after=10 "$NODE_LIMIT" "$MVNW" -B -q process-classes exec:java -pl . \
      -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.benchmarks.SimpleMigrationNode" \
      -Dexec.args="$2 $3 $4 $5" \
      > "$1" 2>&1 &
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

# Arithmetic to two decimals.
calc() { awk "BEGIN { printf \"%.2f\", $1 }"; }
