#!/bin/bash
# Extended migration scaling test - continue from 6400 to find saturation
# Usage: simulation/scripts/test-migration-scaling-extended.sh (from any directory)
# Run from a worktree, on a quiet host. The nodes run from the simulation module only (-pl .),
# so the upstream modules must be installed first. On a lab host, from the repository root:
#   lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c \
#     './mvnw -B -q install -DskipTests && bash simulation/scripts/test-migration-scaling-extended.sh'
# (this script goes on from 6400 entities; test-migration-scaling.sh does 100 to 6400). Results and node logs are written to
# simulation/target/migration-scaling/ and the table is printed at the end. The script exits
# non-zero when a node does not become ready, crashes, or no migration is reported; reaching
# its saturation rule is a result, and exits zero.
#
# Run it on a quiet host. Each node ticks every 10 ms and walks all of its entities on every
# tick, so the time per tick grows with the entity count and with the load on the machine;
# a node reports MIGRATION_COUNT only every 100 ticks. On a busy host a large count prints
# READY and then reports nothing for the whole 60 s window (Luciferase-8znoq.64). The script
# records the load average, waits for READY instead of sleeping, and says STALLED, not
# "failed", when a node was alive and silent, so a loaded host is not read as a limit of the
# code.

set -e

. "$(dirname "${BASH_SOURCE[0]}")/migration-scaling-common.sh"

RESULTS_FILE="$OUT_DIR/extended-results.txt"
NODE1_LOG="$OUT_DIR/node1.log"
NODE2_LOG="$OUT_DIR/node2.log"
echo "Entity Count, Node1 Migrations, Node2 Migrations, Total Migrations, Migrations/sec, Duration(s), Scaling Efficiency(%), Status, Load1 Start, Load1 End, CPUs, Seconds To READY" > "$RESULTS_FILE"

# The total of the step before, in this run. A figure from another run cannot stand in for it:
# it came from another host, and possibly another version of the program.
PREV_MIGRATIONS=""
EXIT_CODE=0

load1() { uptime | sed -E 's/.*load averages?: *([0-9.]+).*/\1/'; }
cpus() { getconf _NPROCESSORS_ONLN 2>/dev/null || sysctl -n hw.ncpu; }

NCPU=$(cpus)

# Test with progressively larger entity counts
for ENTITY_COUNT in 12800 25600 51200 102400; do
    echo ""
    echo "=========================================="
    echo "Testing with $ENTITY_COUNT entities..."
    echo "=========================================="

    require_free_ports

    LOAD_START=$(load1)
    echo "Host: $NCPU CPUs, load average $LOAD_START"
    if awk -v l="$LOAD_START" -v c="$NCPU" 'BEGIN { exit !(l > c) }'; then
        echo "WARNING: load average $LOAD_START exceeds $NCPU CPUs; this host is not quiet and the counts below measure the load as much as the code"
    fi

    # Start Node2 (receiver). It holds no entities and its server must be up before Node1 sends.
    start_node "$NODE2_LOG" Node2 9001 9000 0
    NODE2_PID=$STARTED_PID
    wait_ready "$NODE2_LOG" $NODE2_PID 120 || {
        echo "ERROR: Node2 did not print READY within ${WAITED}s (see $NODE2_LOG)"
        exit 1
    }

    # Start Node1 (sender with entities)
    echo "Starting Node1 with $ENTITY_COUNT entities (this may take time to spawn)..."
    start_node "$NODE1_LOG" Node1 9000 9001 "$ENTITY_COUNT"
    NODE1_PID=$STARTED_PID

    # Node1 prints READY after it has spawned every entity, so the wait scales with the count.
    wait_ready "$NODE1_LOG" $NODE1_PID 300 || {
        echo "ERROR: Node1 did not print READY within ${WAITED}s (see $NODE1_LOG)"
        echo "$ENTITY_COUNT, 0, 0, 0, 0, 0, 0, NO_READY, $LOAD_START, $(load1), $NCPU, $WAITED" >> "$RESULTS_FILE"
        echo "STOPPED: Node1 never became ready at $ENTITY_COUNT entities"
        EXIT_CODE=1
        break
    }
    READY_SECS=$WAITED
    echo "Node1 READY after ${READY_SECS}s"

    echo "Running benchmark for ${WINDOW_SECONDS} seconds..."
    START_TIME=$(date +%s)
    sleep "$WINDOW_SECONDS"
    END_TIME=$(date +%s)
    DURATION=$((END_TIME - START_TIME))
    LOAD_END=$(load1)

    STATUS=OK
    # Check if processes are still running
    if ! kill -0 $NODE1_PID 2>/dev/null; then
        echo "ERROR: Node1 crashed during test! (see $NODE1_LOG)"
        STATUS=CRASHED
        NODE1_MIGRATIONS=0
        NODE2_MIGRATIONS=0
    elif ! kill -0 $NODE2_PID 2>/dev/null; then
        echo "ERROR: Node2 crashed during test! (see $NODE2_LOG)"
        STATUS=CRASHED
        NODE1_MIGRATIONS=0
        NODE2_MIGRATIONS=0
    else
        # Extract final migration counts
        NODE1_MIGRATIONS=$(last_count "$NODE1_LOG")
        NODE2_MIGRATIONS=$(last_count "$NODE2_LOG")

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
    MIGRATIONS_PER_SEC=$(calc "$TOTAL_MIGRATIONS / $DURATION")

    # Scaling efficiency: how much the total grew over the step before (100% = doubled, as the entities did)
    if [ -n "$PREV_MIGRATIONS" ]; then
        SCALING_EFFICIENCY=$(calc "($TOTAL_MIGRATIONS / $PREV_MIGRATIONS - 1.0) * 100")
    else
        SCALING_EFFICIENCY="n/a"
    fi

    echo "Results:"
    echo "  Status: $STATUS"
    echo "  Node1 migrations: $NODE1_MIGRATIONS"
    echo "  Node2 migrations: $NODE2_MIGRATIONS"
    echo "  Total migrations: $TOTAL_MIGRATIONS"
    echo "  Migrations/sec: $MIGRATIONS_PER_SEC"
    echo "  Scaling efficiency (%): ${SCALING_EFFICIENCY} (ideal = 100)"
    echo "  Duration: ${DURATION}s"

    # Save to results file
    echo "$ENTITY_COUNT, $NODE1_MIGRATIONS, $NODE2_MIGRATIONS, $TOTAL_MIGRATIONS, $MIGRATIONS_PER_SEC, $DURATION, $SCALING_EFFICIENCY, $STATUS, $LOAD_START, $LOAD_END, $NCPU, $READY_SECS" >> "$RESULTS_FILE"

    # Stop processes
    stop_nodes
    sleep 2

    # Check if system crashed or stalled
    if [ "$TOTAL_MIGRATIONS" -eq 0 ]; then
        echo "STOPPED: $STATUS at $ENTITY_COUNT entities (a STALLED count on a host whose load average exceeds its CPUs is not a limit of the code; rerun on a quiet host)"
        EXIT_CODE=1
        break
    fi

    # Check for severe performance degradation (less than 20% scaling efficiency)
    if [ -n "$PREV_MIGRATIONS" ] && awk -v e="$SCALING_EFFICIENCY" 'BEGIN { exit !(e < 20.0) }'; then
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
exit $EXIT_CODE
