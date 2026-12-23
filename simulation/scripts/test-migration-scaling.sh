#!/bin/bash
# Migration scaling test - double entity count until saturation
# Usage: simulation/scripts/test-migration-scaling.sh (from any directory)
# Run from a worktree, on a quiet host. The nodes run from the simulation module only (-pl .),
# so the upstream modules must be installed first. On a lab host, from the repository root:
#   lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c \
#     './mvnw -B -q install -DskipTests && bash simulation/scripts/test-migration-scaling.sh'
# (100 to 6400 entities; test-migration-scaling-extended.sh goes on from 6400). Results and node logs are written to
# simulation/target/migration-scaling/ and the table is printed at the end. The script exits non-zero when a node does
# not become ready, crashes, or no migration is reported; reaching its degradation rule is a result, and exits zero.

set -e

. "$(dirname "${BASH_SOURCE[0]}")/migration-scaling-common.sh"

RESULTS_FILE="$OUT_DIR/results.txt"
NODE1_LOG="$OUT_DIR/node1-simple.log"
NODE2_LOG="$OUT_DIR/node2-simple.log"
echo "Entity Count, Node1 Migrations, Node2 Migrations, Total Migrations, Migrations/sec, Duration(s)" > "$RESULTS_FILE"
EXIT_CODE=0

# Test with progressively larger entity counts
for ENTITY_COUNT in 100 200 400 800 1600 3200 6400; do
    echo ""
    echo "=========================================="
    echo "Testing with $ENTITY_COUNT entities..."
    echo "=========================================="

    require_free_ports

    # Start Node2 (receiver). It holds no entities and its server must be up before Node1 sends.
    start_node "$NODE2_LOG" Node2 9001 9000 0
    NODE2_PID=$STARTED_PID
    wait_ready "$NODE2_LOG" $NODE2_PID 120 || {
        echo "ERROR: Node2 did not print READY within ${WAITED}s (see $NODE2_LOG)"
        exit 1
    }

    # Start Node1 (sender with entities)
    start_node "$NODE1_LOG" Node1 9000 9001 "$ENTITY_COUNT"
    NODE1_PID=$STARTED_PID
    wait_ready "$NODE1_LOG" $NODE1_PID 300 || {
        echo "ERROR: Node1 did not print READY within ${WAITED}s (see $NODE1_LOG)"
        echo "STOPPED: Node1 never became ready at $ENTITY_COUNT entities"
        EXIT_CODE=1
        break
    }

    echo "Running for ${WINDOW_SECONDS} seconds..."
    START_TIME=$(date +%s)
    sleep "$WINDOW_SECONDS"
    END_TIME=$(date +%s)
    DURATION=$((END_TIME - START_TIME))

    if ! kill -0 $NODE1_PID 2>/dev/null; then
        echo "ERROR: Node1 crashed during test! (see $NODE1_LOG)"
        EXIT_CODE=1
        break
    fi
    if ! kill -0 $NODE2_PID 2>/dev/null; then
        echo "ERROR: Node2 crashed during test! (see $NODE2_LOG)"
        EXIT_CODE=1
        break
    fi

    # Extract final migration counts
    NODE1_MIGRATIONS=$(last_count "$NODE1_LOG")
    NODE2_MIGRATIONS=$(last_count "$NODE2_LOG")
    NODE1_MIGRATIONS=${NODE1_MIGRATIONS:-0}
    NODE2_MIGRATIONS=${NODE2_MIGRATIONS:-0}

    TOTAL_MIGRATIONS=$((NODE1_MIGRATIONS + NODE2_MIGRATIONS))
    MIGRATIONS_PER_SEC=$(calc "$TOTAL_MIGRATIONS / $DURATION")

    echo "Results:"
    echo "  Node1 migrations: $NODE1_MIGRATIONS"
    echo "  Node2 migrations: $NODE2_MIGRATIONS"
    echo "  Total migrations: $TOTAL_MIGRATIONS"
    echo "  Migrations/sec: $MIGRATIONS_PER_SEC"
    echo "  Duration: ${DURATION}s"

    # Save to results file
    echo "$ENTITY_COUNT, $NODE1_MIGRATIONS, $NODE2_MIGRATIONS, $TOTAL_MIGRATIONS, $MIGRATIONS_PER_SEC, $DURATION" >> "$RESULTS_FILE"

    stop_nodes
    sleep 2

    if [ "$TOTAL_MIGRATIONS" -eq 0 ]; then
        echo "STOPPED: STALLED at $ENTITY_COUNT entities: both nodes are alive but neither reported a migration"
        EXIT_CODE=1
        break
    fi

    # Check for performance degradation (less than 50% of expected linear scaling)
    if [ $ENTITY_COUNT -gt 100 ]; then
        if [ $TOTAL_MIGRATIONS -lt 1000 ]; then
            echo "STOPPED: Performance degraded significantly at $ENTITY_COUNT entities"
            break
        fi
    fi
done

echo ""
echo "=========================================="
echo "Test complete! Results:"
cat "$RESULTS_FILE"
echo "=========================================="
exit $EXIT_CODE
