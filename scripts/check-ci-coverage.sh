#!/usr/bin/env bash
# CI coverage check (Luciferase-8znoq.5).
#
# Fails (exit 1) when
#   1. a module listed in the root pom that has test sources appears in the
#      -pl list of no Maven test command in .github/workflows/maven.yml, or
#   2. a simulation *Test.java under src/test/java or src/integration-test/java
#      is matched by no ci-batch-N <include> in simulation/pom.xml (after the
#      surefire <exclude>s that apply to that batch) and is not covered by an
#      entry of SIMULATION_TEST_EXCLUSIONS below.
# Exits 2 when the inputs cannot be parsed or yield nothing to check (a check
# that examined nothing must not pass).
#
# Usage: scripts/check-ci-coverage.sh [--root DIR]
#
# Glob semantics follow surefire (Ant patterns) against the path relative to
# the test source root: "**/" matches zero or more directories, "*" matches
# within one path segment, "?" one character.
set -euo pipefail
[ "${BASH_VERSINFO[0]}" -ge 4 ] || { echo "ERROR: bash >= 4 required (found $BASH_VERSION)" >&2; exit 2; }

# Simulation tests that no CI batch runs on purpose. "glob|reason". Same glob
# semantics as the batch includes. Keep this list short; every entry needs a
# reason a reviewer can check.
SIMULATION_TEST_EXCLUSIONS=(
  "**/simulation/SingleBubbleAutonomyTest.java|in no ci-batch-N include; Luciferase-8znoq.6 batches it and removes this entry"
  "**/simulation/SingleBubbleWithEntitiesTest.java|in no ci-batch-N include; Luciferase-8znoq.6 batches it and removes this entry"
  "**/examples/TwoNodeExampleTest.java|in no ci-batch-N include; Luciferase-8znoq.6 batches it and removes this entry"
  "**/spike/ProcessBuilderSpikeTest.java|in no ci-batch-N include; Luciferase-8znoq.6 batches it and removes this entry"
  "**/integration/multiprocess/**/*Test.java|run only by maven-failsafe-plugin in the verify phase; surefire excludes them and CI runs no verify (coverage gap, tracked outside this check)"
)

ROOT="."
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="${2:?--root needs a directory}"; shift 2 ;;
    -h|--help) sed -n '2,17p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

ROOT_POM="$ROOT/pom.xml"
WORKFLOW="$ROOT/.github/workflows/maven.yml"
SIM_POM="$ROOT/simulation/pom.xml"
for f in "$ROOT_POM" "$WORKFLOW" "$SIM_POM"; do
  [ -f "$f" ] || { echo "ERROR: missing input $f" >&2; exit 2; }
done

failures=0
fail() { echo "FAIL: $*"; failures=$((failures + 1)); }

# Ant glob -> anchored extended regex.
glob_to_regex() {
  printf '%s' "$1" | sed -E \
    -e 's/[.+^$(){}|]/\\&/g' \
    -e 's#\*\*/#@@DSLASH@@#g' \
    -e 's#\*\*#@@DSTAR@@#g' \
    -e 's#\*#[^/]*#g' \
    -e 's#\?#[^/]#g' \
    -e 's#@@DSLASH@@#(.*/)?#g' \
    -e 's#@@DSTAR@@#.*#g' \
    -e 's#^#^#' -e 's#$#$#'
}

# Regexes are compiled once per glob (cache), so matching spawns no processes.
declare -A RE_CACHE=()
matches() { # path glob
  local g="$2"
  if [ -z "${RE_CACHE[$g]+x}" ]; then RE_CACHE[$g]="$(glob_to_regex "$g")"; fi
  [[ "$1" =~ ${RE_CACHE[$g]} ]]
}

# ---- 1. modules with tests must be in some CI test job ----------------------
modules=()
while IFS= read -r m; do modules+=("$m"); done < <(
  sed -n 's#.*<module>\([^<]*\)</module>.*#\1#p' "$ROOT_POM")
[ "${#modules[@]}" -gt 0 ] || { echo "ERROR: no <module> found in $ROOT_POM" >&2; exit 2; }

# -pl values of every Maven command in the workflow that runs tests.
ci_modules=" "
while IFS= read -r line; do
  case "$line" in *mvnw*) ;; *) continue ;; esac
  case "$line" in *-DskipTests*) continue ;; esac
  case "$line" in *surefire:test*|*" test "*|*" verify "*|*" verify") ;; *) continue ;; esac
  pl="$(printf '%s\n' "$line" | sed -n -E 's/.*(^|[[:space:]])(-pl|--projects)[[:space:]=]+([^[:space:]]+).*/\3/p')"
  [ -n "$pl" ] || continue
  ci_modules="$ci_modules$(printf '%s' "$pl" | tr ',' ' ') "
done < "$WORKFLOW"
[ "$ci_modules" != " " ] || { echo "ERROR: no Maven test command with -pl found in $WORKFLOW" >&2; exit 2; }

has_tests() { # module dir
  local d
  for d in "$ROOT/$1/src/test" "$ROOT/$1/src/integration-test"; do
    [ -d "$d" ] && [ -n "$(find "$d" -name '*.java' -print -quit)" ] && return 0
  done
  return 1
}

mod_checked=0; mod_with_tests=0
for m in "${modules[@]}"; do
  mod_checked=$((mod_checked + 1))
  has_tests "$m" || continue
  mod_with_tests=$((mod_with_tests + 1))
  case "$ci_modules" in
    *" $m "*) ;;
    *) fail "module '$m' has test sources but is in no -pl list of a test command in .github/workflows/maven.yml" ;;
  esac
done

# ---- 2. simulation tests must match a ci-batch include ----------------------
# Emits "INC|EXC<TAB>batch<TAB>glob" for every surefire include/exclude. batch is
# the ci-batch-N profile id, or "*" outside a ci-batch profile (applies to all).
sim_cfg="$(awk '
  /<profile>/                 { inprof = 1; pid = "" }
  /<\/profile>/               { inprof = 0; pid = "" }
  inprof && pid == "" && /<id>/ { s = $0; sub(/.*<id>/, "", s); sub(/<\/id>.*/, "", s); pid = s }
  /<plugin>/                  { insf = 0 }
  /<artifactId>maven-surefire-plugin<\/artifactId>/ { insf = 1 }
  /<\/plugin>/                { insf = 0 }
  insf && /<include>/ { s = $0; sub(/.*<include>/, "", s); sub(/<\/include>.*/, "", s); print "INC\t" (inprof ? pid : "*") "\t" s }
  insf && /<exclude>/ { s = $0; sub(/.*<exclude>/, "", s); sub(/<\/exclude>.*/, "", s); print "EXC\t" (inprof ? pid : "*") "\t" s }
' "$SIM_POM")"

batch_ids="$(printf '%s\n' "$sim_cfg" | awk -F'\t' '$1=="INC" && $2 ~ /^ci-batch-/ {print $2}' | sort -u)"
[ -n "$batch_ids" ] || { echo "ERROR: no ci-batch-N includes found in $SIM_POM" >&2; exit 2; }

# Are the batch profiles actually invoked by the workflow?
for b in $batch_ids; do
  grep -q -- "-P$b\b" "$WORKFLOW" || fail "profile '$b' in simulation/pom.xml is invoked by no command in .github/workflows/maven.yml"
done

tests_checked=0; tests_excluded=0
test_roots=("$ROOT/simulation/src/test/java" "$ROOT/simulation/src/integration-test/java")
for tr in "${test_roots[@]}"; do
  [ -d "$tr" ] || continue
  while IFS= read -r f; do
    rel="${f#"$tr"/}"
    tests_checked=$((tests_checked + 1))
    covered=0
    for b in $batch_ids; do
      hit=0
      while IFS=$'\t' read -r kind scope glob; do
        [ "$kind" = INC ] && [ "$scope" = "$b" ] && matches "$rel" "$glob" && { hit=1; break; }
      done <<< "$sim_cfg"
      [ "$hit" = 1 ] || continue
      blocked=0
      while IFS=$'\t' read -r kind scope glob; do
        [ "$kind" = EXC ] || continue
        { [ "$scope" = "*" ] || [ "$scope" = "$b" ]; } && matches "$rel" "$glob" && { blocked=1; break; }
      done <<< "$sim_cfg"
      [ "$blocked" = 0 ] && { covered=1; break; }
    done
    [ "$covered" = 1 ] && continue
    listed=0
    for entry in ${SIMULATION_TEST_EXCLUSIONS[@]+"${SIMULATION_TEST_EXCLUSIONS[@]}"}; do
      matches "$rel" "${entry%%|*}" && { listed=1; break; }
    done
    if [ "$listed" = 1 ]; then
      tests_excluded=$((tests_excluded + 1))
    else
      fail "simulation test '${f#"$ROOT"/}' matches no ci-batch-N include and is not in SIMULATION_TEST_EXCLUSIONS"
    fi
  done < <(find "$tr" -name '*Test.java' | sort)
done
[ "$tests_checked" -gt 0 ] || { echo "ERROR: no simulation *Test.java found under $ROOT/simulation" >&2; exit 2; }

echo "check-ci-coverage: modules listed=$mod_checked with-tests=$mod_with_tests; simulation *Test.java examined=$tests_checked, on exclusion list=$tests_excluded, batches=$(printf '%s\n' "$batch_ids" | wc -l | tr -d ' ')"
if [ "$failures" -gt 0 ]; then
  echo "check-ci-coverage: $failures problem(s)"
  exit 1
fi
echo "check-ci-coverage: OK"
