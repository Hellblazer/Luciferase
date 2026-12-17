#!/usr/bin/env bash
# Per-module executed-test floors (Luciferase-8znoq.52); see check_test_floors.py.
# Usage: scripts/check-test-floors.sh summarize [--root DIR] [--job NAME] [--github-output]
#        scripts/check-test-floors.sh check --needs FILE [--floors FILE]
exec python3 -I "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/check_test_floors.py" "$@"
