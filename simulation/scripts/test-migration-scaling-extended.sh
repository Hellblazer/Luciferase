#!/bin/bash
# Extended migration scaling test - continue from 6400 to find saturation
# Usage: simulation/scripts/test-migration-scaling-extended.sh (from any directory)
# Run from a worktree, on a quiet host. The nodes run from the simulation module only (-pl .),
# so the upstream modules must be installed first. On a lab host, from the repository root:
#   lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c \
#     './mvnw -B -q install -DskipTests && bash simulation/scripts/test-migration-scaling-extended.sh'
# (this script goes on from 6400 entities; test-migration-scaling.sh does 100 to 6400). Results and node logs are written to
# simulation/target/migration-scaling/ and the table is printed at the end.
#
# Run it on a quiet host. Each node ticks every 10 ms and walks all of its entities on every
# tick, so the time per tick grows with the entity count and with the load on the machine;
# a node reports MIGRATION_COUNT only every 100 ticks. On a busy host a large count prints
# READY and then reports nothing for the whole 60 s window (Luciferase-8znoq.64). The script
# records the load average, waits for READY instead of sleeping, and says STALLED, not
# "failed", when a node was alive and silent, so a loaded host is not read as a limit of the
# code.

set -e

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
# Node2 lives longest: it is up while Node1 gets ready (up to 300 s) and through the 60 s window.
NODE_LIMIT=600

# Results and node logs go under the worktree, not /tmp, so `lab-remote --fetch
# simulation/target/migration-scaling` brings them back from a lab host. The table is also
# printed at the end.
OUT_DIR="$SIM_DIR/target/migration-scaling"
mkdir -p "$OUT_DIR"
RESULTS_FILE="$OUT_DIR/extended-results.txt"
NODE1_LOG="$OUT_DIR/node1.log"
NODE2_LOG="$OUT_DIR/node2.log"
echo "Entity Count, Node1 Migrations, Node2 Migrations, Total Migrations, Migrations/sec, Duration(s), Scaling Efficiency(%), Status, Load1 Start, Load1 End, CPUs, Seconds To READY" > "$RESULTS_FILE"

PREV_MIGRATIONS=36799  # From 6400 entity run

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

load1() { uptime | sed -E 's/.*load averages?: *([0-9.]+).*/\1/'; }
cpus() { getconf _NPROCESSORS_ONLN 2>/dev/null || sysctl -n hw.ncpu; }
port_in_use() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# wait_ready LOG PID SECONDS: wait until LOG has READY, the process dies, or the time is up.
# Prints the seconds waited; returns 0 on READY.
wait_ready() {
    local log=$1 pid=$2 limit=$3 waited=0
    while [ "$waited" -lt "$limit" ]; do
        if grep -q 'READY' "$log" 2>/dev/null; then echo $waited; return 0; fi
        if ! kill -0 "$pid" 2>/dev/null; then echo $waited; return 1; fi
        sleep 1
        waited=$((waited + 1))
    done
    echo $waited
    return 1
}

NCPU=$(cpus)

# Test with progressively larger entity counts
for ENTITY_COUNT in 12800 25600 51200 102400; do
    echo ""
    echo "=========================================="
    echo "Testing with $ENTITY_COUNT entities..."
    echo "=========================================="

    # A node left over from an earlier run still holds the ports; say so instead of
    # measuring against it.
    for port in 9000 9001; do
        if port_in_use $port; then
            echo "ERROR: port $port is in use; stop the old SimpleMigrationNode processes first"
            exit 1
        fi
    done

    LOAD_START=$(load1)
    echo "Host: $NCPU CPUs, load average $LOAD_START"
    if awk -v l="$LOAD_START" -v c="$NCPU" 'BEGIN { exit !(l > c) }'; then
        echo "WARNING: load average $LOAD_START exceeds $NCPU CPUs; this host is not quiet and the counts below measure the load as much as the code"
    fi

    # Start Node2 (receiver)
    cd "$SIM_DIR"
    "$TIMEOUT" --kill-after=10 "$NODE_LIMIT" "$MVNW" -B -q process-classes exec:java -pl . \
      -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.benchmarks.SimpleMigrationNode" \
      -Dexec.args="Node2 9001 9000 0" \
      > "$NODE2_LOG" 2>&1 &
    NODE2_PID=$!
    echo "Started Node2 (PID: $NODE2_PID)"

    # Node2 holds no entities and its server must be up before Node1 sends.
    NODE2_WAIT=$(wait_ready "$NODE2_LOG" $NODE2_PID 120) || {
        echo "ERROR: Node2 did not print READY within ${NODE2_WAIT}s (see $NODE2_LOG)"
        exit 1
    }

    # Start Node1 (sender with entities)
    echo "Starting Node1 with $ENTITY_COUNT entities (this may take time to spawn)..."
    "$TIMEOUT" --kill-after=10 "$NODE_LIMIT" "$MVNW" -B -q process-classes exec:java -pl . \
      -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.benchmarks.SimpleMigrationNode" \
      -Dexec.args="Node1 9000 9001 $ENTITY_COUNT" \
      > "$NODE1_LOG" 2>&1 &
    NODE1_PID=$!
    echo "Started Node1 (PID: $NODE1_PID)"

    # Node1 prints READY after it has spawned every entity, so the wait scales with the count.
    READY_SECS=$(wait_ready "$NODE1_LOG" $NODE1_PID 300) || {
        echo "ERROR: Node1 did not print READY within ${READY_SECS}s (see $NODE1_LOG)"
        echo "$ENTITY_COUNT, 0, 0, 0, 0, 0, 0, NO_READY, $LOAD_START, $(load1), $NCPU, $READY_SECS" >> "$RESULTS_FILE"
        echo "STOPPED: Node1 never became ready at $ENTITY_COUNT entities"
        break
    }
    echo "Node1 READY after ${READY_SECS}s"

    # Run for 60 seconds
    echo "Running benchmark for 60 seconds..."
    START_TIME=$(date +%s)
    sleep 60
    END_TIME=$(date +%s)
    DURATION=$((END_TIME - START_TIME))
    LOAD_END=$(load1)

    STATUS=OK
    # Check if processes are still running
    if ! kill -0 $NODE1_PID 2>/dev/null; then
        echo "ERROR: Node1 crashed during test!"
        STATUS=CRASHED
        NODE1_MIGRATIONS=0
        NODE2_MIGRATIONS=0
    elif ! kill -0 $NODE2_PID 2>/dev/null; then
        echo "ERROR: Node2 crashed during test!"
        STATUS=CRASHED
        NODE1_MIGRATIONS=0
        NODE2_MIGRATIONS=0
    else
        # Extract final migration counts
        NODE1_MIGRATIONS=$(grep 'MIGRATION_COUNT' "$NODE1_LOG" | tail -1 | awk '{print $3}' || true)
        NODE2_MIGRATIONS=$(grep 'MIGRATION_COUNT' "$NODE2_LOG" | tail -1 | awk '{print $3}' || true)

        # Both nodes were alive for the whole window and both printed nothing: neither node
        # completed 100 ticks, so both are too slow for this count on this host; that is not a
        # crash. If only one node printed nothing, the status is PARTIAL (below).
        if [ -z "$NODE1_MIGRATIONS" ] && [ -z "$NODE2_MIGRATIONS" ]; then
            STATUS=STALLED
            echo "STALLED: both nodes are alive but neither reported 100 ticks in ${DURATION}s (load average $LOAD_START at start, $LOAD_END at end, $NCPU CPUs)"
        elif [ -z "$NODE1_MIGRATIONS" ] || [ -z "$NODE2_MIGRATIONS" ]; then
            STATUS=PARTIAL
            echo "WARNING: one node produced no MIGRATION_COUNT line"
        fi
        NODE1_MIGRATIONS=${NODE1_MIGRATIONS:-0}
        NODE2_MIGRATIONS=${NODE2_MIGRATIONS:-0}
    fi

    TOTAL_MIGRATIONS=$((NODE1_MIGRATIONS + NODE2_MIGRATIONS))
    MIGRATIONS_PER_SEC=$(echo "scale=2; $TOTAL_MIGRATIONS / $DURATION" | bc)

    # Calculate scaling efficiency (% of ideal 2x scaling)
    SCALING_EFFICIENCY=$(echo "scale=2; ($TOTAL_MIGRATIONS / $PREV_MIGRATIONS - 1.0) * 100" | bc)

    echo "Results:"
    echo "  Status: $STATUS"
    echo "  Node1 migrations: $NODE1_MIGRATIONS"
    echo "  Node2 migrations: $NODE2_MIGRATIONS"
    echo "  Total migrations: $TOTAL_MIGRATIONS"
    echo "  Migrations/sec: $MIGRATIONS_PER_SEC"
    echo "  Scaling efficiency: ${SCALING_EFFICIENCY}% (ideal = 100%)"
    echo "  Duration: ${DURATION}s"

    # Save to results file
    echo "$ENTITY_COUNT, $NODE1_MIGRATIONS, $NODE2_MIGRATIONS, $TOTAL_MIGRATIONS, $MIGRATIONS_PER_SEC, $DURATION, $SCALING_EFFICIENCY, $STATUS, $LOAD_START, $LOAD_END, $NCPU, $READY_SECS" >> "$RESULTS_FILE"

    # Stop processes
    stop_nodes
    sleep 2

    # Check if system crashed or stalled
    if [ "$TOTAL_MIGRATIONS" -eq 0 ]; then
        echo "STOPPED: $STATUS at $ENTITY_COUNT entities (a STALLED count on a host whose load average exceeds its CPUs is not a limit of the code; rerun on a quiet host)"
        break
    fi

    # Check for severe performance degradation (less than 20% scaling efficiency)
    if (( $(echo "$SCALING_EFFICIENCY < 20.0" | bc -l) )); then
        echo "STOPPED: Scaling efficiency dropped below 20% at $ENTITY_COUNT entities"
        echo "Found saturation point!"
        break
    fi

    PREV_MIGRATIONS=$TOTAL_MIGRATIONS
done

echo ""
echo "=========================================="
echo "Extended test complete! Results:"
cat "$RESULTS_FILE"
echo "=========================================="
