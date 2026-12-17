#!/usr/bin/env bash
# CI coverage check (Luciferase-8znoq.5); see check_ci_coverage.py for the rules.
# Usage: scripts/check-ci-coverage.sh [--root DIR]
exec python3 -I "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/check_ci_coverage.py" "$@"
