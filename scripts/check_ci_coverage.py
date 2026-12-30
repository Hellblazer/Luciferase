#!/usr/bin/env python3
"""CI coverage check (Luciferase-8znoq.5). Entry point: scripts/check-ci-coverage.sh.

Exit 1 when
  1. a module of the root pom that has test sources is in no -pl list of a Maven
     test command in .github/workflows/maven.yml;
  2. a simulation ci-batch-N profile is not invoked by a test command that also
     has -pl simulation (commented-out commands, -DskipTests commands and
     commands that do not run tests do not count);
  3. a simulation *Test.java matches no ci-batch-N <include> (after the
     applicable <exclude>s) and is not listed in SIMULATION_TEST_EXCLUSIONS;
  4. a SIMULATION_TEST_EXCLUSIONS entry has no reason or bead id, matches no
     file, or matches only files that are already covered (stale entry);
  5. a simulation test-source file that is not named *Test.java contains @Test,
     matches no surefire include and is not in UNNAMED_TEST_ALLOWLIST, or an
     allowlist entry is stale.
  6. a SKIPPED_IN_CI entry has no reason or bead id, matches no test file, matches a
     file no ci-batch-N covers, or matches a file that no longer carries a
     @DisabledIfEnvironmentVariable(named = "CI") gate (stale). The list names classes a
     batch includes but whose tests skip themselves when CI=true, so the batch job
     reports them as Skipped on GitHub.
  7. a simulation *Test.java matches the includes of two or more ci-batch-N profiles (after
     the applicable <exclude>s): the class would run once per batch, in every CI run.
  8. a test source file (src/test/java or src/integration-test/java of any module of the
     root pom) declares a package that differs from its directory (Luciferase-8znoq.84).
     Surefire matches the compiled class file, whose path comes from the package
     statement, while checks 3 and 7 match the source path: with the two out of step a
     class can look covered here and be selected by no batch (SimRemediationWave4Test sat
     in .../simulation/bubble/ with the package .../simulation and ran in no CI job). A
     file with no package statement is expected to sit at the root of its source tree.
  9. a test source file with test methods declares no top-level type named like the file
     (Luciferase-vhgu7): surefire selects by class name, the includes and checks 3 and 7 match
     the file name.
 10. a module's effective surefire <excludes> (its own list when it declares one, else the
     root's) lack **/*$* (Luciferase-8znoq.70): a configured <excludes> replaces surefire's
     default exclusion of nested classes.
 11. a module configures maven-failsafe-plugin without <skipTests>${skipTests}</skipTests>, or
     the root pom has no skipTests property, or a module with src/integration-test sources, or
     SIMULATION_TEST_EXCLUSIONS (tests only failsafe runs), is not covered by a failsafe goal
     in .github/workflows/weekly-integration.yml.
 12. a job of maven.yml that runs tests is not in the needs of build-status, or a -Dtest run in
     a job that does not summarize its own reports is not followed by an rm of that module's
     target/surefire-reports in the same step (the job saves **/target/ for the test jobs).
 13. the test source files with a test that does not execute in CI are not exactly the files in
     .github/ci-gated-tests.json, field for field. A file is one when it has any of:
     @DisabledIfEnvironmentVariable(named = "CI"), a read of the CI or GITHUB_ACTIONS
     variable (System.getenv or CIEnvironmentCheck.isRunningInCI()), @Disabled,
     @EnabledIfEnvironmentVariable, @RequiresJavaFX, a platform or version condition
     (@DisabledOnOs, @EnabledOnOs, the Jre, system-property, native-image and @EnabledIf or
     @DisabledIf forms; the `conditions` count), or an Assumptions.assumeTrue/assumeFalse/
     assumingThat/abort on a hardware probe (a first argument naming OpenCL, GPU, GLFW, a GL
     availability check, headless, a display or the GPU vendor, or assumeTrue(false, ...) with
     such a message; an abort is always counted).
     A CI read that chooses between failing and skipping, in a test that runs in CI, carries
     a `// ci-policy-read: <reason>` line comment on its line or the line above; it is counted
     and not recorded. The reason names the method that holds each read. The marker is refused
     when it has no reason, when no CI read sits on its line or the next, when the method that
     holds a read is not named, when that method (or a method of the same file that calls it)
     contains assumeTrue, assumeFalse, assumingThat, abort or a bare `return;`, or when the
     `//` is inside a string. A skip reached through two calls, or in another file, is not
     seen. Compared per file: the counts of every kind (annotations, env_reads, disabled,
     enabled_if_env, requires_javafx, assumes, conditions) and the reason texts; the entry also needs a decision that starts "proposed: " or, once the owner has agreed to it, "accepted: ", and says why (the file records the author's proposal; keeping a test out of CI is the owner's call, and merging does not accept it).
     A @DisabledIfEnvironmentVariable(named = "CI") without a disabledReason fails.
     --write-ci-gates regenerates the file and keeps each decision, except that an accepted decision goes back to
     proposed when the gate it accepted has changed (Luciferase-8znoq.61,
     Luciferase-8znoq.85). Assumptions on a file, a property or a Java feature are not
     scanned: the heuristic is the PROBE pattern in this file.
 14. a MAVEN_ARGS setting or an excludedGroups argument sits outside a `run:` command line of
     maven.yml or weekly-integration.yml (an env: entry, a with: input): the guards read -D
     arguments from run: commands only (Luciferase-8znoq.70).
 15. the default test run of a module cannot select one of its test classes: the file's name
     matches no surefire <includes>, or an effective <excludes> pattern matches it
     (Luciferase-8znoq.70). check_test_floors.py expects such a class to have no report, so an
     added <exclude> would drop its tests with only the module total to notice. A top-level
     class has tests when it, or a @Nested class in it, carries a test annotation, or it extends
     or implements a type that has them. Allowed outside the default run: a class that carries a
     class-level @Tag("performance") and has a name -Pperformance selects (surefire's
     default patterns or *Benchmark.java), a file that
     SIMULATION_TEST_EXCLUSIONS or UNNAMED_TEST_ALLOWLIST names, or an UNSELECTED_ALLOWLIST
     entry. Also fails: an abstract class or interface with tests that no concrete class in
     any module's test sources extends or implements, and a member class with tests that is
     not a non-static @Nested class (surefire excludes **/*$*, and JUnit reaches a member
     class only through @Nested; a member of an interface is static). Either is listed as
     path::Outer$Inner when deliberate. A stale UNSELECTED_ALLOWLIST entry fails.
 16. the selection configuration holds something check 15 does not model (surefire selection
     elements, executions, profiles, compiler testExcludes, patterns that are not path globs,
     -D or --define selection on a workflow line or in .mvn, a profile in Maven settings, a settings
     file outside .github, a -f other than pom.xml, surefire <properties> or engine filters, a batch profile outside
     simulation/pom.xml, a class that only CI commands with a -P run and that -P leaves out, a
     non-literal @Tag, a class carrying an excluded tag that UNRUN_GROUPS does not name, a -P outside ci-batch-N and ci-build), a CI
     property excludes a class that .github/ci-gated-tests.json does not list, a listed
     exception has an enabled test method the entry does not name, or an excluded tag runs in
     no profile (Luciferase-8znoq.70).
 17. a batch of ONE_JVM_BATCHES does not pin <forkCount>1</forkCount> in its surefire configuration in
     simulation/pom.xml (or the profile is gone), or a simulation test class under its glob is selected
     by another batch or by none, or the glob matches no test file (Luciferase-ut59r). The pin, not
     -Dtest.forks or simulation.forkCount, is what holds the count.
 18. a GPU-gated test class of render or portal is named neither in "classes" (the weekly
     GPU job runs it) nor in "not_run" (with the reason it does not) of
     .github/gpu-test-floors.json, or a class that file names has no source file
     (Luciferase-8znoq.71). GPU-gated means, in the class's own source: a gate on
     RUN_GPU_TESTS, GPU_VENDOR or RUN_GPU_VENDOR; @GPUTest or @ExtendWith of its
     GPUTestExtension; a base class of gpu-test-framework that needs a device
     (OpenCLHeadlessTest, GPUComputeHeadlessTest, CICompatibleGPUTest,
     GLComputeHeadlessTest); a condition or assumption that names a GPU or OpenCL; or a query
     of the OpenCL devices. A gate hidden in a helper of another file is not seen.
Exit 2 when an input cannot be read or parsed (a truncated pom, a missing file) or a
non-vacuity floor is not met (a check that examined too little must not pass).

Poms are parsed as XML (comments are ignored by the parser). Only
.github/workflows/maven.yml is read for test coverage (checks 1, 2, 12); weekly-integration.yml
is read only by check 11, weekly-javafx.yml only by the tagged-run figure check, and the other workflows (gpu-*, release) do not count as test
coverage here. Only the text of `run:` values is read, as shell: full-line comments dropped, backslash continuations joined, each
mvnw command tokenised with shlex. A step's `name:` line is never a command.

The tagged-run figure check fails when a figure weekly-javafx.yml states is not what the job will
execute: EXACT_EXECUTED_TESTS and MIN_EXECUTED_TESTS are the number of portal's javafx-tagged test
methods, without the @Disabled and performance-tagged ones (a method a subclass overrides counted
once), and MIN_REPORT_FILES the number of classes that hold one. It also fails when a javafx test is
not a plain @Test, so the number cannot be read off the source.

Glob semantics follow surefire (Ant patterns) against the path relative to the
test source root: "**/" matches zero or more directories, "*" matches within one
path segment, "?" one character.
"""
import argparse
import json
import posixpath
import re
import shlex
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))   # python3 -I does not add the script's directory
from ci_config import (NESTED_EXCLUDE, blank_string_literals, group_tags, matches, profile_id,  # noqa: E402
                       profiles_of, selection_regex, maven_args_outside_run, run_scripts, children, top_level_types, descend, effective_surefire, glob_to_regex, local,  # noqa: E402
                       parse_xml, pom_properties, strip_java_comments, surefire_config, text,
                       workflow_properties)

# --- Exclusion lists -----------------------------------------------------------
# (glob relative to a simulation test source root, reason, bead id). A *Test.java
# that no ci-batch-N run picks up must be listed here. Every entry must match at
# least one file that is otherwise uncovered; an entry matching nothing, or only
# covered files, fails the check so the list cannot rot.
MP = "integration/multiprocess"
MP_REASON = ("run only by maven-failsafe-plugin in the verify phase; surefire excludes "
             "them and the compile/test jobs run no verify; the weekly failsafe job "
             "(PR #303) is meant to run them")
SIMULATION_TEST_EXCLUSIONS = [
    (f"com/hellblazer/luciferase/simulation/{MP}/{name}.java", MP_REASON, "Luciferase-8znoq.54")
    for name in ("ByzantineNodeTest", "NetworkPartitionTest", "ProcessCrashTest",
                 "ThreeProcessTopologyTest", "TwoProcessMigrationTest")
]

# (glob relative to a simulation test source root, reason, bead id). Test classes that a
# ci-batch-N include selects, but that skip themselves when CI=true through
# @DisabledIfEnvironmentVariable(named = "CI"), so on GitHub the batch job reports them
# Skipped and they only run on a host without CI set. Listed so that "in a batch" is not
# read as "runs in CI". Each entry must match a batch-covered file that still carries the
# CI gate; an entry that matches nothing, matches an uncovered file or whose file lost the
# gate fails the check. The list is empty since Luciferase-8znoq.59 removed the gate from
# examples/TwoNodeExampleTest (the only entry); the check and its fixtures stay for the next gate.
SKIPPED_IN_CI = []

# (path relative to a simulation test source root, reason). Files not named
# *Test.java that contain @Test but match no surefire include, so the default build
# and the ci-batch profiles never run their test methods. Each entry is deliberate
# and says what does run it.
_P = "com/hellblazer/luciferase/simulation/"
_PERF = "a benchmark tagged performance: -Pperformance selects *Benchmark classes, nothing else does"
_JMH = "a JMH harness whose only @Test is @Disabled; run through main()"
UNNAMED_TEST_ALLOWLIST = [
    (_P + "von/SpatialNeighborIndexBaselineBenchmark.java", _JMH),
    (_P + "von/TetreeKNearestColdCacheBenchmark.java", _JMH),
    (_P + "distributed/grid/PerformanceBenchmark.java", _PERF),
    (_P + "animation/VolumeAnimatorBenchmark.java", _PERF),
    (_P + "viz/render/OctreeBuilderBenchmark.java", _PERF),
    (_P + "viz/PredatorPreyGridWebDemo.java",
     "a manual launcher that serves the demo until the JVM is stopped; run by -Dtest", ("runWebDemo",)),
]

# (batch profile, path glob, reason, bead id): the simulation test classes under the glob run in this
# batch and no other, and the profile pins one surefire JVM. Check 17.
ONE_JVM_BATCHES = [
    ("ci-batch-5", "**/consensus/choam/**/*Test.java",
     "CHOAM clusters are CPU-bound, and other test JVMs compete with them for the runner's CPUs",
     "Luciferase-ut59r"),
]

# --- Non-vacuity floors (today's counts, 2026-12-17) ----------------------------
# These bound what THIS script examines (modules, batches, test files), so that a check
# that looked at too little cannot pass. They are not executed-test counts: those are in
# .github/test-floors.json, checked by scripts/check_test_floors.py against the surefire
# reports. The two measure different things and stay separate; a PR that merges or
# removes a module, or deletes many tests, may have to change both.
# modules in the root pom: 8; of those with test sources: 7; ci-batch profiles: 5 (a former ci-batch-5 was
# folded into ci-batch-4 on 2026-12-20, Luciferase-8znoq.85; today's ci-batch-5, consensus/choam, is a different
# profile, 2026-12-26, Luciferase-ut59r);
# simulation *Test.java: 484 (floor 400 leaves room for deletions); test source files
# whose package is compared with their directory: 1370, 2026-12-20 (floor 1200); test source files with a
# test that does not execute in CI (CI gate, CI read, @Disabled, @EnabledIfEnvironmentVariable,
# @RequiresJavaFX, hardware assumption, platform or version condition): 73, 2026-12-20, after the fix
# rounds of Luciferase-8znoq.61 removed 53 CI-gate annotations from 42 test files (82 on main, 29 here) and
# ungated or tagged the wrongly treated ones (floor 60); 56, 2026-12-22, after the defect-disabled and
# wrongly gated tests in lucien, portal, simulation and render were fixed and run in CI (floor 56, set to the
# count by the owner's decision of 2026-12-22); 53, 2026-12-23
# (PR 452; floor 53); 52, 2026-12-23 (PR 452, the reason is beside the value); test classes whose selection
# check 15 examines: 1451,
# 2026-12-23 (floor 1200). A change that
# legitimately lowers one of these (SU-4.1 merged geometry into common: modules
# 10 to 9, with tests 9 to 8; SU-4.4 moved dyada-java to its own repository:
# modules 9 to 8, with tests 8 to 7) lowers the floor in the same PR; raise a
# floor when the count grows.
FLOORS = {"modules": 8, "modules_with_tests": 7, "batches": 5, "sim_tests": 400, "pkg_files": 1200,
          # 56 -> 53: three portal mesh test classes lost a gate they did not need and now run in default CI (26 tests).
          # 53 -> 52: VoxelRendererTest needs no started toolkit and runs in default CI (the owner, 2026-12-23:
          # "ungate VoxelRendererTest, merge and dispatch the same day").
          "ci_gate_files": 52, "selection_classes": 1200,
          # GPU-gated test classes of render and portal (check 18), 34 on 2026-12-30
          "gpu_classes": 34}

# The modules .github/workflows/weekly-gpu.yml runs, and what makes a test class of theirs need a GPU (check 18).
GPU_MODULES = ("render", "portal")
GPU_FLOOR_FILE = ".github/gpu-test-floors.json"

# (path relative to the repository root, reason). Test classes of modules other than
# simulation that neither the module's default surefire run nor -Pperformance can
# select, on purpose. Check 15.
UNSELECTED_ALLOWLIST = [
    ("lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/DSOCBenchmarkRunner.java",
     "a manual JMH launcher whose only @Test is @Disabled; run by -Dtest"),
]

FAILSAFE_GOALS = {"failsafe:integration-test", "failsafe:verify", "integration-test", "verify"}
TEST_GOALS = {"surefire:test", "test", "verify", "integration-test", "install", "package",
              "failsafe:integration-test", "failsafe:verify"}
SEPARATORS = {"&&", "||", ";", "|", "&"}


def sim_pom_rules(path):
    """-> (batches {id: [include globs]}, global excludes, batch excludes {id: [...]})"""
    root = parse_xml(path)
    batches, batch_excl = {}, {}
    for prof in descend(root, "profiles", "profile"):
        pid = "".join(text(i) for i in children(prof, "id"))
        if not pid.startswith("ci-batch-"):
            continue
        batches.setdefault(pid, [])
        batch_excl.setdefault(pid, [])
        for cfg in surefire_config(prof):
            batches[pid] += [text(i) for i in descend(cfg, "includes", "include")]
            batch_excl[pid] += [text(e) for e in descend(cfg, "excludes", "exclude")]
    global_excl = []
    for cfg in surefire_config(root):
        global_excl += [text(e) for e in descend(cfg, "excludes", "exclude")]
    return batches, global_excl, batch_excl


def batch_forks(path):
    """-> {batch profile id: [the text of each <forkCount> in its surefire configuration]}"""
    forks = {}
    for prof in descend(parse_xml(path), "profiles", "profile"):
        pid = "".join(text(i) for i in children(prof, "id"))
        if pid.startswith("ci-batch-"):
            forks[pid] = [text(f) for cfg in surefire_config(prof) for f in children(cfg, "forkCount")]
    return forks


def joined_lines(body):
    """The lines of one run: value with comment lines dropped and backslash continuations joined."""
    out, buf = [], ""
    for l in body:
        if l.lstrip().startswith("#"):
            continue
        if l.rstrip().endswith("\\"):
            buf += l.rstrip()[:-1] + " "
        else:
            out.append(buf + l); buf = ""
    if buf:
        out.append(buf)
    return out


def mvn_groups(line):
    """The token groups of one shell line that may hold an mvnw command."""
    if "mvnw" not in line and "mvn " not in line:
        return []
    try:
        toks = shlex.split(line, comments=True, posix=True)
    except ValueError:
        return []
    groups, group = [], []
    for t in toks + [";"]:
        if t in SEPARATORS:
            if group:
                groups.append(group)
            group = []
        else:
            group.append(t)
    return groups


def mvn_commands(line):
    """The mvnw commands of one shell line, as parse_mvn tuples."""
    return [c for c in map(parse_mvn, mvn_groups(line)) if c]


def mvn_args(toks):
    """The arguments after mvnw, with --define x, --define=x and -D x written as -Dx; None if no mvnw."""
    idx = [i for i, t in enumerate(toks) if re.search(r"(^|/)mvnw?$", t)]
    if not idx:
        return None
    args, out, i = toks[idx[0] + 1:], [], 0
    while i < len(args):
        a = args[i]
        if a in ("-D", "--define") and i + 1 < len(args):
            out.append("-D" + args[i + 1]); i += 2; continue
        out.append("-D" + a[len("--define="):] if a.startswith("--define=") else a)
        i += 1
    return out


def settings_files(args):
    """The values of -s, -gs, --settings and --global-settings among the arguments."""
    found = []
    for i, a in enumerate(args):
        if a in ("-s", "-gs", "--settings", "--global-settings") and i + 1 < len(args):
            found.append(args[i + 1])
        elif a.startswith(("--settings=", "--global-settings=")):
            found.append(a.split("=", 1)[1])
        elif re.match(r"-g?s=?.+\.xml$", a):
            found.append(re.sub(r"^-g?s=?", "", a))
    return found


def commands_of_text(raw):
    """-> list of (modules set, profiles set, runs_tests bool, targeted bool) per mvnw command."""
    return [c for body in run_scripts(raw) for line in joined_lines(body) for c in mvn_commands(line)]


def read_workflow(path):
    try:
        return Path(path).read_text()
    except OSError as e:
        print(f"ERROR: cannot read {path}: {e}", file=sys.stderr)
        raise SystemExit(2) from None


def workflow_commands(path):
    """-> list of (modules set, profiles set, runs_tests bool, targeted bool) per mvnw command."""
    return commands_of_text(read_workflow(path))


def workflow_jobs(raw):
    """-> {job name: its text} for the entries under the top-level `jobs:` key."""
    jobs, cur, in_jobs = {}, None, False
    for l in raw.splitlines():
        if re.match(r"^jobs:\s*$", l):
            in_jobs, cur = True, None
            continue
        if in_jobs and l and not l[0].isspace() and not l.startswith("#"):
            in_jobs, cur = False, None
        if not in_jobs:
            continue
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", l)
        if m:
            cur = m.group(1); jobs[cur] = []
        elif cur is not None:
            jobs[cur].append(l)
    return {j: "\n".join(ls) for j, ls in jobs.items()}


def job_needs(job_text):
    """Names after `needs:` of a job (inline value, flow list or block list)."""
    lines = job_text.splitlines()
    for i, l in enumerate(lines):
        m = re.match(r"^    needs:\s*(.*)$", l)
        if not m:
            continue
        val = m.group(1).split("#")[0]
        if val.strip():
            return set(re.findall(r"[A-Za-z0-9_-]+", val))
        names = set()
        for nxt in lines[i + 1:]:
            mm = re.match(r"^\s+-\s+([A-Za-z0-9_-]+)", nxt)
            if not mm:
                break
            names.add(mm.group(1))
        return names
    return set()


def parse_mvn(toks):
    args = mvn_args(toks)
    if args is None:
        return None
    mods, profs, goals, skip, targeted = set(), set(), set(), False, False
    i = 0
    while i < len(args):
        a = args[i]
        if a in ("-pl", "--projects") and i + 1 < len(args):
            mods |= {m for m in args[i + 1].split(",") if m}; i += 2; continue
        if a.startswith("--projects="):
            mods |= {m for m in a.split("=", 1)[1].split(",") if m}
        elif a in ("-P", "--activate-profiles") and i + 1 < len(args):
            profs |= {p for p in args[i + 1].split(",") if p}; i += 2; continue
        elif a.startswith("--activate-profiles="):
            profs |= {p for p in a.split("=", 1)[1].split(",") if p}
        elif a.startswith("-P") and len(a) > 2:
            profs |= {p for p in a[2:].split(",") if p}
        elif a.startswith("-DskipTests"):
            skip = skip or a in ("-DskipTests", "-DskipTests=true")
        elif a.startswith("-Dmaven.test.skip") and a != "-Dmaven.test.skip=false":
            skip = True
        elif a.startswith("-Dtest=") and a != "-Dtest=":
            targeted = True  # runs named classes only: warms a cache, covers nothing
        elif not a.startswith("-"):
            goals.add(a)
        i += 1
    runs = bool(goals & TEST_GOALS) and not skip and not targeted
    return mods, profs, runs, bool(goals & TEST_GOALS) and not skip and targeted, goals


# JUnit 5 annotations that make a method a test, plain or fully qualified.
TEST_ANNOTATION = re.compile(
    r"@(?:org\.junit\.jupiter\.api\.)?(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")

# the annotations of TEST_ANNOTATION whose method runs exactly once
SINGLE_TEST = re.compile(r"@(?:org\.junit\.jupiter\.api\.)?Test\b")

# (module, tag, workflow): a job that runs the module's tagged tests and states how many it executes.
TAGGED_RUNS = [("portal", "javafx", ".github/workflows/weekly-javafx.yml")]

# @DisabledIfEnvironmentVariable( ... named = "CI" ... ), allowing a long disabledReason before or after.
CI_GATE = re.compile(r'@(?:[\w.]+\.)?DisabledIfEnvironmentVariable\s*\((?:[^()"]|"[^"]*")*?named\s*=\s*"CI"')


def has_tests(module_dir):
    for sub in ("src/test", "src/integration-test"):
        d = module_dir / sub
        if d.is_dir() and any(d.rglob("*.java")):
            return True
    return False


PACKAGE_STMT = re.compile(r"\bpackage\s+([\w.]+)\s*;")


def package_mismatches(module_dir):
    """-> (files examined, [(path relative to module_dir, declared package, directory package)])
    over the *.java files of the module's test source roots. A file with no package
    statement has the package "" and so must sit directly in the source root."""
    examined, bad = 0, []
    for sub in ("src/test/java", "src/integration-test/java"):
        base = module_dir / sub
        if not base.is_dir():
            continue
        for f in sorted(base.rglob("*.java")):
            examined += 1
            m = PACKAGE_STMT.search(strip_java_comments(f.read_text(errors="replace")))
            declared = m.group(1) if m else ""
            expected = ".".join(f.relative_to(base).parent.parts)
            if declared != expected:
                bad.append((f.relative_to(module_dir).as_posix(), declared, expected))
    return examined, bad


def class_name_mismatches(module_dir):
    """-> (test files examined, [(path relative to module_dir, declared top-level types)]) over
    the *.java files with a test annotation: the file's name must be one of the top-level types
    it declares. Surefire matches the class name; checks 3 and 7 match the file name."""
    examined, bad = 0, []
    for sub in ("src/test/java", "src/integration-test/java"):
        base = module_dir / sub
        if not base.is_dir():
            continue
        for f in sorted(base.rglob("*.java")):
            src = f.read_text(errors="replace")
            if not TEST_ANNOTATION.search(strip_java_comments(src)):
                continue
            examined += 1
            types = top_level_types(src)
            if f.stem not in types:
                bad.append((f.relative_to(module_dir).as_posix(), types))
    return examined, bad


# (module, tag, reason, test classes): a tag CI excludes from a module and no profile's <groups> runs.
# Every class of the module that carries the tag is named, so a newly tagged one fails.
_PORTAL = "portal/src/test/java/com/hellblazer/luciferase/portal/"
UNRUN_GROUPS = [
    ("render", "memory-intensive",
     "maven.yml excludes it from render on a 4-vCPU runner; its two methods are in a performance-tagged class, so "
     "-Pperformance and the weekly performance run execute them, and a plain build does not",
     ["render/src/test/java/com/hellblazer/luciferase/render/benchmark/Phase5a5BenchmarkTest.java"]),
    ("portal", "javafx",
     "maven.yml excludes it from portal (no JavaFX toolkit on the runner); no profile runs these classes, "
     "weekly-javafx.yml runs them with -Dgroups=javafx on hellmini, and so does a local build",
     [_PORTAL + name + ".java" for name in (
         "JavaFXTestBaseTest",
         "collision/CollisionDebugSystemTest", "collision/CollisionVisualizationTest",
         "esvt/renderer/ESVTGPURenderBridgeSettingsTest", "overlay/BeamMetricsOverlayTest",
         "overlay/CoherenceHeatmapPaneTest", "overlay/DispatchStatsPaneTest", "overlay/FrameTimePaneTest",
         "overlay/GPUMemoryPaneTest", "overlay/MetricsIntegrationTest", "overlay/MetricsOverlayControllerTest",
         "overlay/ViewportControllerTest")]),
]

# a type declaration; `@interface` and `Foo.class` are not ones, and `record` is a word only before a name
TYPE_DECL = re.compile(r"(?<![\w.@$])(?:(class|interface|enum)\s+([A-Za-z_$][\w$]*)"
                       r"|(record)\s+([A-Za-z_$][\w$]*)(?=\s*[(<]))")
VOID_NO_ARGS = re.compile(r"\bvoid\s+([A-Za-z_$][\w$]*)\s*\(\s*\)")
DISABLED_ANNOTATION = re.compile(r"@(?:org\.junit\.jupiter\.api\.)?Disabled\b")
METHOD_NAME = re.compile(r"(?<![@\w.$])([A-Za-z_$][\w$]*)\s*\(")
NESTED_ANNOTATION = re.compile(r"@(?:org\.junit\.jupiter\.api\.)?Nested\b")
ANNOTATION_OPEN = re.compile(r"@\s*[\w.]+\s*\(")


def blank_annotation_args(code):
    """code (strings already blanked) with the content of every annotation's parentheses replaced by
    spaces, newlines kept: `@SuppressWarnings({"a"})` must not look like the end of a declaration."""
    out, pos = list(code), 0
    while True:
        m = ANNOTATION_OPEN.search(code, pos)
        if not m:
            return "".join(out)
        depth, i = 1, m.end()
        while i < len(code) and depth:
            depth += {"(": 1, ")": -1}.get(code[i], 0)
            i += 1
        for j in range(m.end(), i - 1):
            if out[j] != "\n":
                out[j] = " "
        pos = i


TAG_LITERAL = re.compile(r'@(?:org\.junit\.jupiter\.api\.)?Tag\s*\(\s*(?:value\s*=\s*)?"([^"]*)"\s*\)')
TAG_NOT_LITERAL = re.compile(r'@(?:org\.junit\.jupiter\.api\.)?Tag\s*\(\s*(?:value\s*=\s*)?(?!"[^"]*"\s*\))'
                             r'(?!value\s*=)')


def header_tags(src, code, start, end, meta):
    """The JUnit tags of one declaration header: its @Tag literals and those of its meta-annotations."""
    tags = set(TAG_LITERAL.findall(src[start:end]))
    for name in re.findall(r"@([A-Za-z_$][\w$]*)", code[start:end]):
        tags |= meta.get(name, set())
    return frozenset(tags)


def meta_tags(sources):
    """-> {annotation name: tags} for the annotation types declared in the sources with a @Tag."""
    meta = {}
    for _ in range(2):  # an annotation may carry another one
        for source in sources:
            src = strip_java_comments(source)
            code = blank_annotation_args(blank_string_literals(src))
            for m in re.finditer(r"@interface\s+([A-Za-z_$][\w$]*)", code):
                before = code[:m.start()]
                start = max(before.rfind(";"), before.rfind("{"), before.rfind("}")) + 1
                tags = header_tags(src, code, start, m.start(), meta)
                if tags:
                    meta[m.group(1)] = set(tags)
    return meta


def declared_types(source, path, meta=None):
    """-> one dict per class, interface, enum and record declared in a Java source, outer ones first."""
    meta = meta or {}
    src = strip_java_comments(source)
    code = blank_annotation_args(blank_string_literals(src))  # same length: offsets in code index src
    types = []

    def innermost(offset):
        for t in reversed(types):
            if t["open"] < offset < t["close"]:
                return t
        return None

    for m in TYPE_DECL.finditer(code):
        opening = code.find("{", m.end())
        if opening < 0:
            continue
        depth, closing = 0, opening
        for closing in range(opening, len(code)):
            depth += {"{": 1, "}": -1}.get(code[closing], 0)
            if depth == 0:
                break
        before = code[:m.start()]
        start = max(before.rfind(";"), before.rfind("{"), before.rfind("}")) + 1
        header = code[m.end():opening]
        while "<" in header:
            stripped = re.sub(r"<[^<>]*>", " ", header)
            if stripped == header:
                break
            header = stripped
        clause = re.search(r"\b(?:extends|implements)\b(.*?)(?:\bpermits\b|$)", header, re.S)
        supers = {n.split(".")[-1] for n in re.findall(r"[A-Za-z_$][\w$.]*", clause.group(1))} if clause else set()
        parent = innermost(m.start())
        t = {"path": path, "name": m.group(2) or m.group(4), "kind": m.group(1) or m.group(3),
             "open": opening, "close": closing, "parent": parent, "children": [],
             "static": bool(re.search(r"\bstatic\b", code[start:m.start()])),
             "abstract": bool(re.search(r"\babstract\b", code[start:m.start()])),
             "nested": bool(NESTED_ANNOTATION.search(code[start:m.start()])),
             "tags": header_tags(src, code, start, m.start(), meta),
             "disabled": bool(DISABLED_ANNOTATION.search(code[start:m.start()])),
             "supers": supers - {"extends", "implements"}, "direct": False, "methods": [],
             "declares": zero_arg_methods(code, opening, closing)}
        if parent is not None:
            parent["children"].append(t)
        types.append(t)
    for m in TEST_ANNOTATION.finditer(code):
        owner = innermost(m.start())
        if owner is None:
            continue
        owner["direct"] = True
        before = code[:m.start()]
        start = max(before.rfind(";"), before.rfind("{"), before.rfind("}")) + 1
        ends = [e for e in (code.find("{", m.end()), code.find(";", m.end())) if e >= 0]
        end = min(ends) if ends else len(code)
        named = METHOD_NAME.search(code, m.end(), end)
        owner["methods"].append((named.group(1) if named else "?",
                                 bool(DISABLED_ANNOTATION.search(code[start:end])),
                                 header_tags(src, code, start, end, meta),
                                 bool(SINGLE_TEST.match(code, m.start()))))
    return types


def zero_arg_methods(code, opening, closing):
    """The names of the void methods without parameters that the class body between these braces declares itself,
    not those of its member types. Such a method overrides an inherited test method of the same name."""
    names, depth, at = set(), 0, opening
    for m in VOID_NO_ARGS.finditer(code, opening, closing):
        depth += code.count("{", at, m.start()) - code.count("}", at, m.start())
        at = m.start()
        if depth == 1:
            names.add(m.group(1))
    return names


def qualified_name(t):
    return t["name"] if t["parent"] is None else qualified_name(t["parent"]) + "$" + t["name"]


def is_abstract(t):
    return t["abstract"] or t["kind"] == "interface"


def runs_as_nested(t):
    """Does JUnit run this member class through its outer class? Only a non-static @Nested class; a
    member of an interface is static whatever it says."""
    return (t["kind"] == "class" and t["nested"] and not t["static"] and not t["abstract"]
            and t["parent"]["kind"] != "interface")


def test_selection(root, modules):
    """-> (classes, unrun, counts, methods) over the test sources of the modules.
    classes: [(module, source root, path relative to it, class carries @Tag("performance"))] for every
    concrete top-level class named after its file that has tests: its own, in @Nested classes, or
    inherited. unrun: [(module, path, qualified name, why)] for the types with tests that selecting a
    class by its file cannot reach: an abstract class or interface nothing concrete extends, and a member
    class that is not a non-static @Nested. methods maps a class's path (and path::Outer$Inner for
    an unrun type) to its (name, @Disabled, tags, runs once) test methods, inherited ones included.
    counts["opaque tags"] lists the @Tag annotations whose value is not a string literal."""
    types, names, everywhere, sources = {}, {}, {}, []
    for m in modules:
        types[m], names[m] = [], {}
        for sub in ("src/test/java", "src/integration-test/java"):
            base = root / m / sub
            if not base.is_dir():
                continue
            for f in sorted(base.rglob("*.java")):
                sources.append((m, sub, f.relative_to(base).as_posix(), f.stem, f.read_text(errors="replace")))
    meta = meta_tags([text for *_, text in sources])
    opaque = []
    for m, sub, rel, stem, source in sources:
        path = f"{m}/{sub}/{rel}"
        code = blank_string_literals(strip_java_comments(source))
        opaque += [f"{path}:{code.count(chr(10), 0, hit.start()) + 1}" for hit in TAG_NOT_LITERAL.finditer(code)]
        for t in declared_types(source, path, meta):
            t.update(sub=sub, rel=rel, stem=stem)
            types[m].append(t)
            names[m].setdefault(t["name"], []).append(t)
            everywhere.setdefault(t["name"], []).append(t)

    def supertypes(m, t):
        # the module's own types first; a test-jar base comes from another module
        return [s for n in t["supers"] for s in (names[m].get(n) or everywhere.get(n, ())) if s is not t]

    def has_tests(m, t, seen=frozenset()):
        if id(t) in seen:
            return False
        seen = seen | {id(t)}
        return (t["direct"] or any(runs_as_nested(c) and has_tests(m, c, seen) for c in t["children"])
                or any(has_tests(m, s, seen) for s in supertypes(m, t)))

    def class_tags(m, t, seen=frozenset()):
        """The tags of the class, its enclosing classes and, @Tag being @Inherited, its superclasses."""
        if t is None or id(t) in seen:
            return frozenset()
        seen = seen | {id(t)}
        tags = t["tags"] | class_tags(m, t["parent"], seen)
        for s in supertypes(m, t):
            tags |= class_tags(m, s, seen)
        return tags

    def test_methods(m, t, seen=frozenset()):
        if id(t) in seen:
            return []
        seen = seen | {id(t)}
        found = list(t["methods"])
        for c in t["children"]:
            if runs_as_nested(c):
                found += test_methods(m, c, seen)
        for s in supertypes(m, t):
            # an overridden method is the subclass's: it runs once, and only if annotated there
            found += [method for method in test_methods(m, s, seen) if method[0] not in t["declares"]]
        outer, off = t, False
        while outer is not None:
            off, outer = off or outer["disabled"], outer["parent"]
        return [(name, disabled or off, tags | class_tags(m, t), once) for name, disabled, tags, once in found]

    extended = set()  # ids of the types some concrete class extends or implements, at any distance
    for m in modules:
        for t in types[m]:
            if is_abstract(t):
                continue
            queue = supertypes(m, t)
            while queue:
                s = queue.pop()
                if id(s) not in extended:
                    extended.add(id(s))
                    queue.extend(supertypes(m, s))

    classes, unrun, counts, methods = [], [], {"members": 0, "abstract": 0, "opaque tags": opaque}, {}
    for m in modules:
        for t in types[m]:
            if not has_tests(m, t):
                continue
            if is_abstract(t):
                counts["abstract"] += 1
                if id(t) not in extended:
                    methods[f"{t['path']}::{qualified_name(t)}"] = test_methods(m, t)
                    unrun.append((m, t["path"], qualified_name(t),
                                  "it is abstract and no concrete class extends or implements it"))
            elif t["parent"] is not None:
                counts["members"] += 1
                if not runs_as_nested(t):
                    methods[f"{t['path']}::{qualified_name(t)}"] = test_methods(m, t)
                    unrun.append((m, t["path"], qualified_name(t),
                                  "it is a member class that is not a non-static @Nested class, and surefire "
                                  "excludes **/*$*"))
            elif t["name"] == t["stem"] and t["kind"] in ("class", "record"):
                classes.append((m, t["sub"], t["rel"], "performance" in class_tags(m, t)))
                methods[t["path"]] = test_methods(m, t)
    return classes, unrun, counts, methods


def tagged_run_figures(root, classes, methods, fail):
    """The figures each TAGGED_RUNS workflow states are what it will execute: the module's methods with the tag,
    without the @Disabled and performance-tagged ones, and the classes that hold at least one of them, one report
    file each. classes and methods are test_selection's. -> [(tag, test count)]"""
    counts = []
    for module, tag, workflow in TAGGED_RUNS:
        tests, reports = 0, 0
        for m, sub, rel, _ in classes:
            if m != module:  # the job reads the reports of this module only
                continue
            path = f"{m}/{sub}/{rel}"
            run = [(name, once) for name, disabled, tags, once in methods[path]
                   if tag in tags and not disabled and "performance" not in tags]
            for name, once in run:
                if not once:
                    fail(f"{path}: '{name}' carries the tag '{tag}' and is not a plain @Test, so the tests {workflow} "
                         "executes cannot be counted from the source")
            tests += len(run)
            reports += bool(run)
        counts.append((tag, tests))
        if not (root / workflow).is_file():
            if tests:
                fail(f"{workflow} is missing, and {module} has {tests} '{tag}' test(s) for it to run")
            continue
        yaml = (root / workflow).read_text(errors="replace")
        for figure, have, what in (("EXACT_EXECUTED_TESTS", tests, "test(s)"),
                                   ("MIN_EXECUTED_TESTS", tests, "test(s)"),
                                   ("MIN_REPORT_FILES", reports, "test class(es)")):
            stated = re.findall(rf"^\s*{figure}:\s*[\"']?(\d+)", yaml, re.M)
            if len(stated) != 1:
                fail(f"{workflow}: {'no' if not stated else 'more than one'} {figure} figure")
            elif int(stated[0]) != have:
                fail(f"{workflow}: {figure} is {stated[0]}, and {module} has {have} {what} tagged '{tag}' for it "
                     "to execute: change the figure with the tests")
    return counts


# ---- selection configuration these guards cannot model: fail on it (Luciferase-8znoq.70) ----

# profiles whose surefire configuration never applies to the default run CI makes
UNRUN_PROFILES = re.compile(r"^(?:performance(?:-[\w-]+)?|explicit-test-selection)$")
BATCH_PROFILE = re.compile(r"^ci-batch-\d+$")
CI_COMMAND_PROFILE = re.compile(r"^(?:ci-batch-\d+|ci-build)$")
SUREFIRE_MODELLED = {"includes", "include", "excludes", "exclude", "excludedGroups"}
# filters these guards cannot read at all, also in the performance profile the excuse rests on
SUREFIRE_OPAQUE = {"excludesFile", "includesFile", "test", "properties", "excludeJUnit5Engines",
                   "includeJUnit5Engines"}
SUREFIRE_SELECTION = SUREFIRE_MODELLED | SUREFIRE_OPAQUE | {"groups", "skip", "skipTests", "skipExec",
                                                            "suiteXmlFiles", "testClassesDirectory",
                                                            "dependenciesToScan"}
COMPILER_SELECTION = {"testExcludes", "testExclude", "testIncludes", "testInclude"}
# pom or command-line properties surefire reads on its own
SUREFIRE_USER_PROPERTY = (r"surefire\.(?:excludes\w*|includes\w*|groups|excludedGroups|suiteXmlFiles)|groups|"
                          r"excludedGroups|test|maven\.test\.skip(?:\.exec)?|skipTests")
COMMAND_SELECTION = re.compile(r"(?<![\w-])(?:-D\s*|--define(?:\s*=\s*|\s+))[\"']?"
                               r"(surefire\.(?:excludes\w*|includes\w*|groups|excludedGroups|suiteXmlFiles)|groups|"
                               r"excludedGroups|maven\.test\.skip(?:\.exec)?)(?![\w.])")


SETTINGS_PROFILE = re.compile(r"<(profile|activeProfile)\b")


def selection_properties(poms):
    """Names of the ${properties} that an include, exclude or group of any surefire configuration reads."""
    names = set()

    def walk(el, surefire):
        for c in el:
            inside = surefire or (local(c.tag) == "plugin"
                                  and any(text(a) == "maven-surefire-plugin" for a in children(c, "artifactId")))
            if inside and local(c.tag) in ("include", "exclude", "excludedGroups", "groups"):
                names.update(re.findall(r"\$\{([^}]+)\}", text(c)))
            walk(c, inside)

    for _, pom_root in poms:
        walk(pom_root, False)
    return names


def unmodelled_selection(poms):
    """-> messages for every part of the poms that changes which tests CI runs in a way these guards
    do not model. poms: [(path for the message, parsed root)]."""
    found, referenced = [], selection_properties(poms)

    def check_properties(where, element, profile):
        for q in element:
            name, value = local(q.tag), text(q)
            if value in ("", "false"):
                continue
            if re.fullmatch(SUREFIRE_USER_PROPERTY, name):
                found.append(f"{where}: property {name}={value} is read by surefire itself and changes which "
                             "tests run")
            elif profile not in (None, "ci-build") and name in referenced:
                found.append(f"{where}: profile '{profile}' gives {name}, which a surefire include, exclude or "
                             f"group reads, the value '{value}': only ci-build is modelled")

    def walk(el, where, profile, plugin, execution):
        for c in el:
            tag = local(c.tag)
            if tag == "profile":
                pid = profile_id(c)
                if pid == "performance":
                    for plugin_el in descend(c, "build", "plugins", "plugin"):
                        if any(text(x) == "maven-surefire-plugin" for x in children(plugin_el, "artifactId")):
                            for el in plugin_el.iter():
                                if local(el.tag) in SUREFIRE_OPAQUE:
                                    found.append(f"{where}: <{local(el.tag)}> in profile 'performance' filters "
                                                 "tests in a way the guards do not model")
                if not UNRUN_PROFILES.match(pid):
                    walk(c, where, pid, None, False)
                    continue
                # skipped only because nothing in CI turns it on by itself
                activation = [(local(e.tag), text(e)) for a in children(c, "activation") for e in a.iter()]
                if activation and not (pid == "explicit-test-selection"
                                       and activation[1:] == [("property", ""), ("name", "test")]):
                    found.append(f"{where}: profile '{pid}' has an <activation>, so CI can turn it on; its "
                                 "surefire configuration is only skipped when it is activated by name")
                continue
            if tag == "plugin":
                walk(c, where, profile, next((text(a) for a in children(c, "artifactId")), ""), False)
                continue
            if tag == "properties" and plugin is None:
                check_properties(where, c, profile)
                continue
            if tag == "testSourceDirectory":
                found.append(f"{where}: <testSourceDirectory> moves the tests these guards read")
            here = f"profile '{profile}'" if profile else "the main build"
            if plugin == "maven-compiler-plugin" and tag in COMPILER_SELECTION:
                found.append(f"{where}: <{tag}> in {here} keeps test sources from being compiled")
            if plugin == "maven-surefire-plugin":
                combine = sorted(k for k in c.attrib if k.startswith("combine."))
                if combine:
                    found.append(f"{where}: <{tag} {combine[0]}> in {here} changes how configurations merge")
                if tag in SUREFIRE_SELECTION:
                    if profile and BATCH_PROFILE.match(profile) and where != "simulation/pom.xml":
                        found.append(f"{where}: <{tag}> in {here}: only simulation/pom.xml's batch profiles are "
                                     "modelled")
                    elif profile and BATCH_PROFILE.match(profile):
                        # checks 2 and 3 model a batch's includes and excludes, as **/...java paths
                        if tag not in ("includes", "include", "excludes", "exclude"):
                            found.append(f"{where}: <{tag}> in {here}: a batch profile may only include and exclude")
                        elif tag in ("include", "exclude") and not re.fullmatch(r"\*\*/[^%#!\[\],]+\.java", text(c)):
                            found.append(f"{where}: <{tag}>{text(c)}</{tag}> in {here}: the batch checks read "
                                         "only **/...java paths")
                    elif profile:
                        found.append(f"{where}: <{tag}> in {here}: surefire selection in a profile that is "
                                     "not modelled")
                    elif execution:
                        found.append(f"{where}: <{tag}> in a surefire <execution> is not modelled")
                    elif tag not in SUREFIRE_MODELLED:
                        inside = f" ({', '.join(local(x.tag) for x in c)})" if tag == "properties" else ""
                        found.append(f"{where}: <{tag}>{inside} in the surefire configuration is not modelled")
            walk(c, where, profile, plugin, execution or tag == "execution")

    for where, pom_root in poms:
        walk(pom_root, where, None, None, False)
    return found


def uncommented(source, yaml):
    """source with XML comments and, for a workflow, YAML and shell comments blanked, and backslash
    continuations turned into spaces; every line keeps its number."""
    if yaml:
        lines = []
        for line in source.split("\n"):
            comment = re.search(r"(^|\s)#", line)
            # a # after a < is inside a heredoc's XML, not a comment
            if comment and "<" not in line[:comment.start()]:
                line = line[:comment.start()]
            lines.append(line[:-1] + " " if line.endswith("\\") else line)
        source = "\n".join(lines)
    return re.sub(r"<!--.*?-->", lambda m: re.sub(r"[^\n]", " ", m.group()), source, flags=re.S)


def maven_config_selection(source, referenced):
    """-> [(line, what)] of the arguments of a .mvn file that select tests, activate a profile or swap the
    settings. Read as tokens: an option and its value may be on two lines."""
    tokens = [(n, t.strip("\"'")) for n, line in enumerate(source.splitlines(), 1)
              if not line.lstrip().startswith("#") for t in line.split()]
    found, i = [], 0
    while i < len(tokens):
        n, t = tokens[i]
        prop = None
        if t in ("-D", "--define") and i + 1 < len(tokens):
            i += 1
            prop = tokens[i][1]
        elif t.startswith("--define="):
            prop = t[len("--define="):]
        elif t.startswith("-D"):
            prop = t[2:]
        elif t.startswith(("-P", "--activate-profiles", "--settings", "--global-settings")) \
                or t in ("-s", "-gs") or re.match(r"-g?s=?.+\.xml$", t):
            found.append((n, t))
        if prop is not None:
            name = prop.strip("\"'").split("=")[0]
            if re.fullmatch(SUREFIRE_USER_PROPERTY, name) or name in referenced:
                found.append((n, f"-D{name}"))
        i += 1
    return found


def pom_files(args):
    """The values of -f and --file among the arguments."""
    found = []
    for i, a in enumerate(args):
        if a in ("-f", "--file") and i + 1 < len(args):
            found.append(args[i + 1])
        elif a.startswith("--file="):
            found.append(a.split("=", 1)[1])
        elif re.match(r"-f.+\.xml$", a):
            found.append(a[2:])
    return found


def command_line_selection(root, referenced):
    """-> messages for surefire selection given where the guards do not model it: a -D or --define on a
    workflow line, a profile or a foreign file in the Maven settings, or anything in .mvn that selects
    tests or activates a profile."""
    found = []
    for wf in (".github/workflows/maven.yml", ".github/workflows/weekly-integration.yml"):
        if not (root / wf).is_file():
            continue
        raw = (root / wf).read_text()
        live = uncommented(raw, yaml=True)
        for hit in COMMAND_SELECTION.finditer(live):
            found.append(f"{wf}:{live.count(chr(10), 0, hit.start()) + 1}: -D{hit.group(1)} selects tests in a "
                         "way the guards do not model")
        for body in run_scripts(raw):
            for line in joined_lines(body):
                for group in mvn_groups(line):
                    for value in pom_files(mvn_args(group) or []):
                        if posixpath.normpath(value) != "pom.xml":
                            found.append(f"{wf}: a Maven command builds '{value}', and the guards read pom.xml")
                    for value in settings_files(mvn_args(group) or []):
                        clean = posixpath.normpath(value)
                        if not clean.startswith(".github/") or "$" in clean:
                            found.append(f"{wf}: a Maven command takes the settings file '{value}', outside "
                                         ".github, so the guards cannot read it")
    # a profile in a settings file, committed or written by a workflow heredoc, can set surefire properties
    settings = [".github/workflows/maven.yml", ".github/workflows/weekly-integration.yml"]
    settings += sorted(f.relative_to(root).as_posix() for f in (root / ".github").rglob("*.xml"))
    for name in settings:
        if (root / name).is_file():
            live = uncommented((root / name).read_text(), yaml=name.endswith(".yml"))
            for hit in SETTINGS_PROFILE.finditer(live):
                found.append(f"{name}:{live.count(chr(10), 0, hit.start()) + 1}: <{hit.group(1)}> in Maven "
                             "settings can set surefire properties the guards do not model")
    for config in (".mvn/maven.config", ".mvn/jvm.config"):
        if (root / config).is_file():
            for n, what in maven_config_selection((root / config).read_text(), referenced):
                found.append(f"{config}:{n}: {what} applies to every Maven run and the guards do not model it")
    return found


ARGS = r'\s*\(((?:[^()"]|"(?:[^"\\]|\\.)*")*)\)'
DISABLED_ENV = re.compile(r'@(?:[\w.]+\.)?DisabledIfEnvironmentVariable' + ARGS)
ENABLED_ENV = re.compile(r'@(?:[\w.]+\.)?EnabledIfEnvironmentVariable' + ARGS)
DISABLED = re.compile(r'@(?:[\w.]+\.)?Disabled\b(?!\w)(?:' + ARGS + r')?')
REQUIRES_FX = re.compile(r'@(?:[\w.]+\.)?RequiresJavaFX\b')
CI_ENV_READ = re.compile(r'getenv\(\s*(?:"(?:CI|GITHUB_ACTIONS)"|CI_ENV)\s*\)|(?<!boolean )\bisRunningInCI\s*\(\s*\)')
REASON = re.compile(r'disabledReason\s*=\s*((?:"(?:[^"\\]|\\.)*"\s*\+\s*)*(?:"(?:[^"\\]|\\.)*"|[\w.]+))')
LITERAL = re.compile(r'"((?:[^"\\]|\\.)*)"')
# the ways a test source skips itself (or is skipped) so that its tests do not execute in CI
INVENTORY_KINDS = ("annotations", "env_reads", "disabled", "enabled_if_env", "requires_javafx", "assumes", "conditions")
# A read of CI that decides how a failure is reported, not whether a test runs, carries this marker, a real
# `//` comment on the line of the read or the line above it; the reason names the method that holds the read.
# The scan counts marked reads (the summary line prints the count). The marker is a FAIL, not a pass, when it
# is not a `//` comment (inside a string or a block comment it is ignored and the read stays a gate), has no
# reason, sits on no CI read, sits on a read outside a method (a field keeps the value for any later skip), or
# the reason does not name the method; and when the method that holds the read, or a method of the same file
# that calls it, contains assumeTrue, assumeFalse, assumingThat, abort or a bare `return;`. One hop of callers
# in the same file is the limit: a skip reached through two calls, or through another file, is not seen.
POLICY_MARK = re.compile(r"//\s*ci-policy-read:(.*)$")
ASSUME_CALL = re.compile(r"\bassum(?:eTrue|eFalse|ingThat)\s*\(")
ABORT_CALL = re.compile(r"\bAssumptions\s*\.\s*abort\s*\(")
BARE_ABORT = re.compile(r"(?<![\w.])abort\s*\(")
SKIP_FORMS = re.compile(r"\b(?:assumeTrue|assumeFalse|assumingThat|abort)\s*\(|\breturn\s*;")
# annotations that skip a test on a platform, a Java version, a system property or a condition method
CONDITION = re.compile(r'@(?:[\w.]+\.)?(?:Enabled|Disabled)(?:OnOs|OnJre|ForJreRange|IfSystemProperty|InNativeImage|If)\b(?:' + ARGS + r')?')
CONTROL_WORDS = {"if", "for", "while", "switch", "catch", "synchronized", "try", "else", "do"}
# an assumption whose condition probes the machine (a device, a display, the CI variable) skips on a runner that
# lacks it. The pattern is a heuristic on the first argument (assumeTrue(false, msg) is read from its message
# literals). False negatives, which the scan does not record: a condition held in a variable or a field
# (assumeFalse(ci)), assumeTrue(false, <variable message>), a helper whose name lacks the words of the pattern,
# and an assumption on a file, a property or a Java feature (a dataset, a surefire property).
PROBE = re.compile(r"(?i)opencl|gpu|glfw|\bgl\w*avail|headless|display|getVendor")


def line_comment_starts(raw):
    """Offsets in raw where a `//` line comment begins: not inside a string, a text block, a char literal or
    a block comment."""
    out, i, n = set(), 0, len(raw)
    while i < n:
        two = raw[i:i + 2]
        if two == "//":
            out.add(i)
            j = raw.find("\n", i)
            i = n if j < 0 else j
        elif two == "/*":
            j = raw.find("*/", i + 2)
            i = n if j < 0 else j + 2
        elif raw.startswith('"""', i):
            j = raw.find('"""', i + 3)
            while j > 0 and raw[j - 1] == "\\":
                j = raw.find('"""', j + 1)
            i = n if j < 0 else j + 3
        elif raw[i] in "\"'":
            c, j = raw[i], i + 1
            while j < n and raw[j] != c and raw[j] != "\n":
                j += 2 if raw[j] == "\\" else 1
            i = min(j + 1, n)
        else:
            i += 1
    return out


def method_blocks(blank):
    """-> [(open, close, name or None, header_start)] for every {} block of blank (comments stripped, strings
    blanked). name is the method or constructor name when the text before the '{' ends in a parameter list
    (and is no control statement, anonymous class or record header)."""
    blocks, stack, hs = [], [], 0
    for i, c in enumerate(blank):
        if c == "{":
            stack.append((i, hs))
            hs = i + 1
        elif c == "}":
            if stack:
                o, h = stack.pop()
                blocks.append((o, i, header_method_name(blank[h:o]), h))
            hs = i + 1
        elif c == ";":
            hs = i + 1
    return blocks


def header_method_name(header):
    t = re.sub(r"\bthrows\s+[\w.,\s<>]+$", "", header.rstrip()).rstrip()
    if not t.endswith(")"):
        return None
    depth, i = 0, len(t) - 1
    while i >= 0:
        depth += {")": 1, "(": -1}.get(t[i], 0)
        if depth == 0:
            break
        i -= 1
    if i < 0:
        return None
    before = t[:i].rstrip()
    m = re.search(r"(\w+)$", before)
    if not m or m.group(1) in CONTROL_WORDS:
        return None
    if re.search(r"\b(?:new|record)\s+$", before[:m.start()] + " "):
        return None
    return m.group(1)


def enclosing_method(blocks, offset):
    inside = [b for b in blocks if b[2] and b[0] < offset < b[1]]
    return max(inside, key=lambda b: b[0]) if inside else None


def balanced_args(blank, open_idx):
    """Text of the call arguments starting after the '(' at open_idx in blank, and the index of the matching ')'."""
    depth, i = 1, open_idx + 1
    while i < len(blank) and depth:
        depth += {"(": 1, ")": -1}.get(blank[i], 0)
        i += 1
    return blank[open_idx + 1:i - 1], i - 1


def split_first_arg(blank, a, b):
    """Index of the top-level comma that ends the first argument in blank[a:b], or b."""
    depth = 0
    for i in range(a, b):
        c = blank[i]
        depth += {"(": 1, ")": -1, "{": 1, "}": -1, "[": 1, "]": -1}.get(c, 0)
        if c == "," and depth == 0:
            return i
    return b


def unescape(lits):
    return "".join(lits).replace('\\"', '"').replace("\\\\", "\\")


def ci_gate_inventory(root, modules, policy=None):
    """-> {path relative to root: {"annotations": n, "env_reads": m, "disabled": d, "enabled_if_env": e,
    "requires_javafx": f, "reasons": [str], "no_reason": k}} for every test source file in which a test
    does not execute in CI: n @DisabledIfEnvironmentVariable(named = "CI") annotations (qualified or not),
    m reads of the CI or GITHUB_ACTIONS environment variable (an assumption or an early return), d
    @Disabled annotations (unconditional), e @EnabledIfEnvironmentVariable annotations (a test that
    needs a variable CI does not set, such as RUN_GPU_TESTS) and f @RequiresJavaFX annotations (a
    display the runner lacks). reasons holds each annotation's reason text in source order; no_reason
    counts the CI gate annotations that give none."""
    inv = {}
    policy = policy if policy is not None else {"count": 0, "problems": []}
    for m in modules:
        for sub in ("src/test/java", "src/integration-test/java"):
            base = root / m / sub
            if not base.is_dir():
                continue
            for f in sorted(base.rglob("*.java")):
                raw = f.read_text(errors="replace")
                src = strip_java_comments(raw)
                # annotations are found in the text with the string contents blanked (so an annotation
                # name inside a string is not one); the arguments are read from src, which has the same offsets
                blank = blank_string_literals(src)
                found, counts, no_reason = [], dict.fromkeys(INVENTORY_KINDS, 0), 0
                for a in DISABLED_ENV.finditer(blank):
                    if not CI_GATE.search(src[a.start():a.end()]):
                        continue
                    counts["annotations"] += 1
                    r = REASON.search(src[a.start(1):a.end(1)])
                    if not r:
                        no_reason += 1
                        continue
                    lits = LITERAL.findall(r.group(1))
                    found.append((a.start(), unescape(lits) if lits else r.group(1)))
                for a in ENABLED_ENV.finditer(blank):
                    counts["enabled_if_env"] += 1
                    r = REASON.search(src[a.start(1):a.end(1)])
                    if r:
                        lits = LITERAL.findall(r.group(1))
                        found.append((a.start(), unescape(lits) if lits else r.group(1)))
                for a in DISABLED.finditer(blank):
                    counts["disabled"] += 1
                    lits = LITERAL.findall(src[a.start(1):a.end(1)] if a.group(1) is not None else "")
                    if lits:
                        found.append((a.start(), unescape(lits)))
                counts["requires_javafx"] = len(REQUIRES_FX.findall(blank))
                for a in CONDITION.finditer(blank):
                    counts["conditions"] += 1
                    r = REASON.search(src[a.start(1):a.end(1)]) if a.group(1) is not None else None
                    if r:
                        lits = LITERAL.findall(r.group(1))
                        found.append((a.start(), unescape(lits) if lits else r.group(1)))
                raw_lines = raw.splitlines()
                line_off = [0]
                for ln in raw.splitlines(keepends=True):
                    line_off.append(line_off[-1] + len(ln))
                real_comments = line_comment_starts(raw)
                src_lines = src.splitlines()
                blocks = method_blocks(blank)
                marked = set()
                for n, line in enumerate(raw_lines):
                    mk = POLICY_MARK.search(line)
                    if not mk or line_off[n] + mk.start() not in real_comments:
                        continue        # no marker, or text that only looks like one (a string, a block comment)
                    here = f"{f.relative_to(root).as_posix()}:{n + 1}"
                    reads = [r for r in CI_ENV_READ.finditer(src)
                             if src.count("\n", 0, r.start()) in (n, n + 1)]
                    reason = mk.group(1).strip()
                    if len(reason) < 8:
                        policy["problems"].append(f"{here}: ci-policy-read marker without a reason (8 characters at least)")
                        continue
                    if not reads:
                        policy["problems"].append(f"{here}: ci-policy-read marker with no read of CI on its line or the next")
                        continue
                    bad = []
                    for r in reads:
                        meth = enclosing_method(blocks, r.start())
                        if meth is None:
                            bad.append("the read is outside a method (a field keeps the value for any later skip): "
                                       "move it into a method and name the method in the reason")
                            continue
                        name = meth[2]
                        if not re.search(r"\b" + re.escape(name) + r"\b", reason):
                            bad.append(f"the reason does not name the method '{name}' that holds the read")
                        if SKIP_FORMS.search(blank[meth[0]:meth[1]]):
                            bad.append(f"method '{name}' assumes, aborts or returns early: a read that can skip the test is a gate, not a policy")
                        for c in re.finditer(r"\b" + re.escape(name) + r"\s*\(", blank):
                            if meth[3] <= c.start() < meth[0]:
                                continue        # the declaration
                            caller = enclosing_method(blocks, c.start())
                            if caller and caller is not meth and SKIP_FORMS.search(blank[caller[0]:caller[1]]):
                                bad.append(f"method '{caller[2]}' calls '{name}' and assumes, aborts or returns early")
                    if bad:
                        for b in dict.fromkeys(bad):
                            policy["problems"].append(f"{here}: ci-policy-read marker refused: {b}")
                    else:
                        marked.update(r.start() for r in reads)
                        policy["count"] += len(reads)
                counts["env_reads"] = sum(1 for r in CI_ENV_READ.finditer(src) if r.start() not in marked)
                has_static_assumptions = bool(re.search(r"import\s+static\s+org\.junit\.jupiter\.api\.Assumptions\.(?:\*|abort)", src))
                for a in ASSUME_CALL.finditer(blank):
                    args, end = balanced_args(blank, a.end() - 1)
                    cut = split_first_arg(blank, a.end(), end)
                    first, rest = src[a.end():cut], src[cut + 1:end]
                    msg_lits = LITERAL.findall(rest)
                    probes = PROBE.search(first) or (first.strip() == "false" and PROBE.search(" ".join(msg_lits)))
                    if probes:
                        counts["assumes"] += 1
                        if msg_lits:
                            found.append((a.start(), unescape(msg_lits[:1])))
                for a in list(ABORT_CALL.finditer(blank)) + (list(BARE_ABORT.finditer(blank)) if has_static_assumptions else []):
                    counts["assumes"] += 1      # an abort skips wherever it runs; the call is the gate
                    args, end = balanced_args(blank, a.end() - 1)
                    msg_lits = LITERAL.findall(src[a.end():end])
                    if msg_lits:
                        found.append((a.start(), unescape(msg_lits[:1])))
                if any(counts.values()):
                    path = (root / m / sub / f.relative_to(base)).relative_to(root).as_posix()
                    inv[path] = {**counts, "reasons": [t for _, t in sorted(found)], "no_reason": no_reason}
    return inv


INVENTORY_ABOUT = ("Test source files with a test that does not execute in CI: a @DisabledIfEnvironmentVariable(named = "
                   "\"CI\") annotation, a read of the CI or GITHUB_ACTIONS environment variable (an assumption or an "
                   "early return, also through CIEnvironmentCheck.isRunningInCI()), a @Disabled, an "
                   "@EnabledIfEnvironmentVariable (RUN_GPU_TESTS and the like), a @RequiresJavaFX, an "
                   "Assumptions.assumeTrue/assumeFalse/assumingThat or Assumptions.abort on a hardware probe, or a "
                   "@DisabledOnOs, @EnabledOnOs, @DisabledOnJre, @EnabledOnJre, @EnabledForJreRange, "
                   "@DisabledForJreRange, @EnabledIfSystemProperty, @DisabledIfSystemProperty, @EnabledInNativeImage, "
                   "@DisabledInNativeImage, @EnabledIf or @DisabledIf (the `conditions` count), each with its reason text. "
                   "A CI read that chooses between failing and skipping carries a // ci-policy-read: marker and is not "
                   "recorded; the marker is refused when its reads sit in a method that can also skip. The counts and reasons are generated by "
                   "`scripts/check-ci-coverage.sh --write-ci-gates` and verified by scripts/check_ci_coverage.py, so a "
                   "new gate, or a changed gate reason, has to be recorded here in the same change: regenerate with "
                   "that command and commit the file. `decision` is written by hand and kept across regenerations: "
                   "every file here stays only with `proposed: <why this test may stay out of CI>`, which becomes "
                   "`accepted: <the same reason> (owner, <date>)` once the owner has agreed to it (the check reads only the prefix; regenerating turns an accepted decision "
                   "back into a proposal when its gate has changed); a test that can run "
                   "in CI is fixed and leaves this list, and a measurement carries @Tag(\"performance\") instead. "
                   "Policy: simulation/doc/DISABLED_TESTS_POLICY.md.")
DECISION_PREFIX = "proposed: "
# What a proposal becomes once the owner has agreed to it: the same reason, with who agreed and when.
ACCEPTED_PREFIX = "accepted: "


def inventory_document(inv, decisions=None):
    decisions = decisions or {}
    files = {p: {**{k: v[k] for k in INVENTORY_KINDS}, "reasons": v["reasons"], "decision": decisions.get(p, "")}
             for p, v in sorted(inv.items())}
    return {"about": INVENTORY_ABOUT, "files": files}


def failsafe_plugins(pom_root):
    return [pl for pl in descend(pom_root, "build", "plugins", "plugin")
            if any(text(a) == "maven-failsafe-plugin" for a in children(pl, "artifactId"))]


# The gates a GPU test can carry that are not written in its source as a variable, a condition or a device query: the
# repo's @GPUTest annotation and the extension behind it (esvo/gpu/test), and the base classes of gpu-test-framework
# that skip or need a device. The framework defines no annotation (checked in 1.0.8). The repo's GLComputeTestSupport
# is none: its RUN_GPU_TESTS annotation is not inherited, so its subclasses run in CI under Mesa.
GPU_ANNOTATION = re.compile(r"@(?:[\w.]+\.)?GPUTest\b|\bGPUTestExtension\.class\b")
GPU_BASE_CLASS = re.compile(r"\bextends\s+(?:[\w.]+\.)?"
                            r"(OpenCLHeadlessTest|GPUComputeHeadlessTest|CICompatibleGPUTest|GLComputeHeadlessTest)\b")


def gpu_gate(src, blank):
    """What in a test source needs a GPU, or None: a gate on RUN_GPU_TESTS, GPU_VENDOR or RUN_GPU_VENDOR, @GPUTest or
    its extension, a base class of the framework that needs a device, a condition or an assumption that names a GPU or
    OpenCL, or a query of the OpenCL devices."""
    annotated = GPU_ANNOTATION.search(blank)
    if annotated:
        return f"{annotated.group(0)}"
    base = GPU_BASE_CLASS.search(blank)
    if base:
        return f"the base class {base.group(1)}"
    named = re.search(r'(?:named\s*=\s*|getenv\s*\(\s*)"(RUN_GPU_TESTS|GPU_VENDOR|RUN_GPU_VENDOR)"', src)
    if named:
        return f"a gate on {named.group(1)}"
    device = re.compile(r"(?i)opencl|gpu")
    for m in re.finditer(r"@(?:[\w.]+\.)?(?:Enabled|Disabled)If\s*\(", blank):
        if device.search(src[m.end():balanced_args(blank, m.end() - 1)[1]]):
            return "an @EnabledIf or @DisabledIf on a GPU probe"
    for m in ASSUME_CALL.finditer(blank):
        if device.search(src[m.end():balanced_args(blank, m.end() - 1)[1]]):
            return "an assumption on an OpenCL device"
    probe = re.search(r"\b(clGetPlatformIDs|clGetDeviceIDs|isOpenCLAvailable|isGPUAvailable)\b", blank)
    return f"a device query ({probe.group(1)})" if probe else None


def gpu_census(root, classes, fail):
    """Check 17: every GPU-gated test class of the GPU modules is in the floor file, under "classes" (the weekly GPU
    job runs it) or "not_run" (with the reason it does not), and every class the file names has a source file.
    -> the number of GPU-gated classes."""
    listed = {}
    floor_file = root / GPU_FLOOR_FILE
    if floor_file.is_file():
        try:
            doc = json.loads(floor_file.read_text())
            listed = {**doc.get("classes", {}), **doc.get("not_run", {})}
        except (ValueError, AttributeError, TypeError) as e:
            fail(f"{GPU_FLOOR_FILE} cannot be read: {e}")
    gated = 0
    for m, sub, rel, _ in classes:
        if m not in GPU_MODULES or sub != "src/test/java":
            continue
        src = strip_java_comments((root / m / sub / rel).read_text(errors="replace"))
        why = gpu_gate(src, blank_string_literals(src))
        if not why:
            continue
        gated += 1
        name = rel[:-len(".java")].replace("/", ".")
        if name not in listed:
            fail(f"test class '{name}' is gated on a GPU ({why}) and {GPU_FLOOR_FILE} names it neither in "
                 '"classes" (the weekly GPU job runs it) nor in "not_run" (with the reason it does not)')
    for name in sorted(listed):
        if not any((root / m / "src/test/java" / (name.replace(".", "/") + ".java")).is_file() for m in GPU_MODULES):
            fail(f"'{name}' is in {GPU_FLOOR_FILE} and has no source file under "
                 f"{' or '.join(f'{m}/src/test/java' for m in GPU_MODULES)}")
    return gated


def main(argv):
    ap = argparse.ArgumentParser(description=(__doc__ or "").split("\n")[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--exclusions-json", help="test hook: JSON {exclusions:[[glob,reason,bead]], "
                    "unnamed:[[path,reason]], skipped_in_ci:[[glob,reason,bead]], "
                    "unselected:[[path,reason]], one_jvm:[[batch,glob,reason,bead]]} replacing the built-in lists")
    ap.add_argument("--write-ci-gates", action="store_true",
                    help="write .github/ci-gated-tests.json from the test sources and exit")
    for k, v in FLOORS.items():
        ap.add_argument("--min-" + k.replace("_", "-"), type=int, default=v)
    a = ap.parse_args(argv)
    floors = {k: getattr(a, "min_" + k) for k in FLOORS}
    exclusions, unnamed = SIMULATION_TEST_EXCLUSIONS, UNNAMED_TEST_ALLOWLIST
    skipped_in_ci = SKIPPED_IN_CI
    unselected = UNSELECTED_ALLOWLIST
    if a.exclusions_json:
        j = json.loads(Path(a.exclusions_json).read_text())
        exclusions = [tuple(e) for e in j.get("exclusions", [])]
        unnamed = [tuple(e) for e in j.get("unnamed", [])]
        skipped_in_ci = [tuple(e) for e in j.get("skipped_in_ci", [])]
        unselected = [tuple(e) for e in j.get("unselected", [])]
    unrun_groups, one_jvm = UNRUN_GROUPS, ONE_JVM_BATCHES
    if a.exclusions_json:
        unrun_groups = [tuple(e) for e in j.get("unrun_groups", [])]
        one_jvm = [tuple(e) for e in j.get("one_jvm", [])]

    root = Path(a.root)
    for rel in ("pom.xml", ".github/workflows/maven.yml", "simulation/pom.xml"):
        if not (root / rel).is_file():
            print(f"ERROR: missing input {root / rel}", file=sys.stderr); return 2

    failures, errors = [], []
    fail = failures.append

    # 1. modules with tests are in a CI test command
    modules = [text(m) for m in parse_xml(root / "pom.xml").iter() if local(m.tag) == "module"]
    modules = [m for m in modules if m]
    cmds = workflow_commands(root / ".github/workflows/maven.yml")
    ci_mods = set().union(*[c[0] for c in cmds if c[2]]) if cmds else set()
    with_tests = [m for m in modules if has_tests(root / m)]
    for m in with_tests:
        if m not in ci_mods:
            fail(f"module '{m}' has test sources but is in no -pl list of a test command "
                 "in .github/workflows/maven.yml")

    # 2. simulation batch profiles are invoked on one test command with -pl simulation
    batches, g_excl, b_excl = sim_pom_rules(root / "simulation/pom.xml")
    for b in sorted(batches):
        if not any("simulation" in c[0] and b in c[1] and c[2] for c in cmds):
            fail(f"profile '{b}' in simulation/pom.xml is invoked by no test command "
                 "(-pl simulation -P" + b + ", no -DskipTests) in .github/workflows/maven.yml")

    # 3-5. simulation test files
    inc_re = {b: [glob_to_regex(g) for g in gs] for b, gs in batches.items()}
    exc_re = {b: [glob_to_regex(g) for g in g_excl + b_excl[b]] for b in batches}

    def batches_of(rel):
        return [b for b in sorted(batches)
                if any(r.match(rel) for r in inc_re[b]) and not any(r.match(rel) for r in exc_re[b])]

    def covered(rel):
        return bool(batches_of(rel))

    files = {}  # rel path -> (full path, has @Test)
    for tr in ("src/test/java", "src/integration-test/java"):
        base = root / "simulation" / tr
        if base.is_dir():
            for f in sorted(base.rglob("*.java")):
                rel = f.relative_to(base).as_posix()
                files[rel] = (f, bool(TEST_ANNOTATION.search(strip_java_comments(f.read_text(errors="replace")))))
    test_files = [r for r in files if r.endswith("Test.java")]
    uncovered = [r for r in test_files if not covered(r)]

    excl_re = []
    for e in exclusions:
        if len(e) != 3 or not all(str(x).strip() for x in e) or not re.match(r"^Luciferase-[0-9a-z.]+$", e[2]):
            fail(f"SIMULATION_TEST_EXCLUSIONS entry {e!r} needs (glob, reason, bead id 'Luciferase-...')")
            continue
        excl_re.append((e, glob_to_regex(e[0])))
    for e, r in excl_re:
        matched = [t for t in test_files if r.match(t)]
        if not matched:
            fail(f"SIMULATION_TEST_EXCLUSIONS entry '{e[0]}' matches no file (stale)")
        elif not any(not covered(t) for t in matched):
            fail(f"SIMULATION_TEST_EXCLUSIONS entry '{e[0]}' matches only files a ci-batch already "
                 "covers (stale)")
    excluded = 0
    for t in uncovered:
        if any(r.match(t) for _, r in excl_re):
            excluded += 1
        else:
            fail(f"simulation test 'simulation/.../{t}' matches no ci-batch-N include and is not in "
                 "SIMULATION_TEST_EXCLUSIONS")

    duplicated = 0
    for t in test_files:
        bs = batches_of(t)
        if len(bs) > 1:
            duplicated += 1
            fail(f"simulation test 'simulation/.../{t}' matches {len(bs)} batches ({', '.join(bs)}) and "
                 "would run once per batch; narrow the includes so that each class is in exactly one")

    # 17. a one-JVM batch pins one surefire JVM and is the only batch of its classes
    forks, one_jvm_files = batch_forks(root / "simulation/pom.xml"), 0
    for batch, glob, why, _bead in one_jvm:
        if batch not in forks:
            fail(f"ONE_JVM_BATCHES names '{batch}', which simulation/pom.xml has no profile for ({why})")
        elif forks[batch] != ["1"]:
            fail(f"profile '{batch}' in simulation/pom.xml must pin <forkCount>1</forkCount> in its surefire "
                 f"configuration, found {', '.join(forks[batch]) or 'none'}: {why}. -Dtest.forks and "
                 "simulation.forkCount do not hold it")
        matched = [t for t in test_files if glob_to_regex(glob).match(t)]
        if not matched:
            fail(f"ONE_JVM_BATCHES glob '{glob}' matches no simulation test file (stale)")
        for t in matched:
            one_jvm_files += 1
            if batches_of(t) != [batch]:
                fail(f"simulation test 'simulation/.../{t}' must run in '{batch}' ({why}), but is selected by "
                     f"{', '.join(batches_of(t)) or 'no batch'}")

    skipped_checked = 0
    for e in skipped_in_ci:
        if len(e) != 3 or not all(str(x).strip() for x in e) or not re.match(r"^Luciferase-[0-9a-z.]+$", e[2]):
            fail(f"SKIPPED_IN_CI entry {e!r} needs (glob, reason, bead id 'Luciferase-...')")
            continue
        r = glob_to_regex(e[0])
        matched = [t for t in test_files if r.match(t)]
        if not matched:
            fail(f"SKIPPED_IN_CI entry '{e[0]}' matches no file (stale)")
            continue
        for t in matched:
            skipped_checked += 1
            if not covered(t):
                fail(f"SKIPPED_IN_CI entry '{e[0]}' matches '{t}', which no ci-batch-N covers (stale)")
            elif not CI_GATE.search(strip_java_comments(files[t][0].read_text(errors="replace"))):
                fail(f"SKIPPED_IN_CI entry '{e[0]}': '{t}' no longer carries "
                     "@DisabledIfEnvironmentVariable(named = \"CI\") (stale)")

    un_paths = set()
    for e in unnamed:
        if len(e) not in (2, 3) or not all(str(x).strip() for x in e[:2]):
            fail(f"UNNAMED_TEST_ALLOWLIST entry {e!r} needs (path, reason[, methods])"); continue
        un_paths.add(e[0])
        if e[0] not in files or not files[e[0]][1] or e[0].endswith("Test.java") or covered(e[0]):
            fail(f"UNNAMED_TEST_ALLOWLIST entry '{e[0]}' is stale (missing, no @Test, named *Test.java, "
                 "or covered by a batch)")
    unnamed_found = 0
    for rel, (_, has_t) in files.items():
        if has_t and not rel.endswith("Test.java") and not covered(rel):
            unnamed_found += 1
            if rel not in un_paths:
                fail(f"simulation file 'simulation/.../{rel}' contains @Test but matches no surefire "
                     "include; rename it, move it, or list it in UNNAMED_TEST_ALLOWLIST")

    # 8. every test source file's package statement agrees with its directory
    pkg_examined, pkg_bad = 0, 0
    for m in modules:
        n, bad = package_mismatches(root / m)
        pkg_examined += n
        for path, declared, expected in bad:
            pkg_bad += 1
            fail(f"'{m}/{path}' declares package '{declared or '(none)'}' but sits in the directory for "
                 f"'{expected or '(the source root)'}': surefire selects the compiled class by that package, so "
                 "no batch include may match it; fix the package statement or move the file")

    # 9. a test file declares a top-level type named like the file (Luciferase-vhgu7)
    name_examined, name_bad = 0, 0
    for m in modules:
        n, bad = class_name_mismatches(root / m)
        name_examined += n
        for path, types in bad:
            name_bad += 1
            fail(f"'{m}/{path}' has test methods but declares no top-level type named like the file "
                 f"(declares {', '.join(types) or 'none'}): surefire selects the class by its own name, "
                 "checks 3 and 7 and the include patterns match the file name; rename the class or the file")

    # 10. every module's effective surefire <excludes> keeps the nested-class exclusion (Luciferase-8znoq.70)
    wf_props = workflow_properties(root / ".github/workflows/maven.yml")
    excl_checked = 0
    for m in with_tests:
        eff = effective_surefire(root, m, wf_props)
        excl_checked += 1
        # no <excludes> anywhere: surefire's own default list applies, and it excludes nested classes
        if eff["excludes_configured"] and NESTED_EXCLUDE not in eff["excludes"]:
            fail(f"module '{m}': the effective surefire <excludes> ({', '.join(eff['excludes']) or 'none'}; "
                 f"{eff['excludes_source']} list) lack '{NESTED_EXCLUDE}': a configured <excludes> replaces "
                 "surefire's default exclusion of nested classes, so a @Nested class named *Tests would run "
                 "twice; state it in the module's <excludes>")

    # 11. failsafe: -DskipTests must still skip it, and every module with integration tests is in the weekly run
    root_el = parse_xml(root / "pom.xml")
    root_props = pom_properties(root_el)
    weekly_path = root / ".github/workflows/weekly-integration.yml"
    weekly_cmds = commands_of_text(weekly_path.read_text()) if weekly_path.is_file() else []
    weekly_mods = set().union(*[c[0] for c in weekly_cmds if c[2] and c[4] & FAILSAFE_GOALS]) if weekly_cmds else set()
    failsafe_checked = 0
    for m in modules:
        pom = root / m / "pom.xml"
        el = parse_xml(pom) if pom.is_file() else None
        for pl in (failsafe_plugins(el) if el is not None else []):
            failsafe_checked += 1
            skips = [text(x) for cfg in children(pl, "configuration") for x in children(cfg, "skipTests")]
            if "${skipTests}" not in skips:
                fail(f"module '{m}' configures maven-failsafe-plugin without <skipTests>${{skipTests}}</skipTests>: "
                     "since failsafe 3.6.0 -DskipTests no longer skips it, so the compile job "
                     "(`install -DskipTests`) would run the integration tests")
            elif "skipTests" not in root_props:
                fail(f"module '{m}' binds failsafe's <skipTests> to ${{skipTests}} but the root pom defines no "
                     "skipTests property")
        has_it = any(((root / m / "src/integration-test/java").rglob("*.java"))) if \
            (root / m / "src/integration-test/java").is_dir() else False
        if has_it and m not in weekly_mods:
            fail(f"module '{m}' has sources under src/integration-test/java but .github/workflows/weekly-integration.yml "
                 "runs no failsafe goal for it: surefire never runs them")
    if exclusions and "simulation" not in weekly_mods:
        fail("SIMULATION_TEST_EXCLUSIONS names tests that only failsafe runs, but "
             ".github/workflows/weekly-integration.yml " + ("has no command that runs a failsafe goal "
             "(failsafe:integration-test, verify) with -pl simulation and no -DskipTests"
             if weekly_path.is_file() else "does not exist") + ": those tests would run nowhere")

    # 12. every job that runs tests is in the needs of build-status; a targeted run leaves no report behind
    wf_raw = read_workflow(root / ".github/workflows/maven.yml")
    jobs = workflow_jobs(wf_raw)
    needed = job_needs(jobs.get("build-status", ""))
    test_jobs = [j for j, body in sorted(jobs.items()) if any(c[2] for c in commands_of_text(body))]
    if "build-status" not in jobs:
        fail("maven.yml has no build-status job: nothing gates the test jobs or checks the test floors")
    for j in test_jobs:
        if j != "build-status" and "build-status" in jobs and j not in needed:
            fail(f"job '{j}' runs tests but is not in the needs of build-status: a red or lost run of it "
                 "would not fail the build or enter the per-module floors")
    warm_checked = 0
    for j, body in sorted(jobs.items()):
        if "check-test-floors.sh summarize" in body:
            continue                      # this job's own reports are summarized on purpose
        for script in run_scripts(body):
            lines = joined_lines(script)
            for i, line in enumerate(lines):
                for c in mvn_commands(line):
                    if not c[3]:
                        continue
                    warm_checked += 1
                    for mod in sorted(c[0]):
                        if not any(re.search(r"\brm\s+-\w*\s+\S*" + re.escape(mod) + r"/target/surefire-reports\b", l)
                                   for l in lines[i + 1:]):
                            fail(f"job '{j}' runs a targeted test of module '{mod}' (-Dtest) without a later "
                                 f"`rm -rf {mod}/target/surefire-reports` in the same step: the job saves "
                                 "**/target/ for the test jobs, and their summaries would count this report")

    # 13. every test source with a test that does not execute in CI is recorded with its reasons and
    #     a decision (Luciferase-8znoq.61, Luciferase-8znoq.85)
    policy = {"count": 0, "problems": []}
    inv = ci_gate_inventory(root, modules, policy)
    inv_path = root / ".github/ci-gated-tests.json"
    regenerate = "scripts/check-ci-coverage.sh --write-ci-gates"
    try:
        recorded = json.loads(inv_path.read_text())["files"]
        if not isinstance(recorded, dict):
            raise TypeError("files is not an object")
    except (OSError, ValueError, KeyError, TypeError) as e:
        if not a.write_ci_gates:
            print(f"ERROR: cannot read the CI gate inventory {inv_path}: {e} (write it with {regenerate})",
                  file=sys.stderr)
            return 2
        recorded = {}
    if a.write_ci_gates:
        decisions = {p: v.get("decision", "") for p, v in recorded.items() if isinstance(v, dict)}
        # The owner accepted a gate as it was: when its counts or reasons change, the decision is a proposal again.
        gate = lambda v: {k: v.get(k) for k in (*INVENTORY_KINDS, "reasons")}   # noqa: E731
        reopened = [p for p, dec in decisions.items()
                    if isinstance(dec, str) and dec.startswith(ACCEPTED_PREFIX) and p in inv and gate(recorded[p]) != gate(inv[p])]
        for p in reopened:
            decisions[p] = DECISION_PREFIX + re.sub(r"\s*\(owner, [^)]*\)\s*$", "", decisions[p][len(ACCEPTED_PREFIX):])
        inv_path.write_text(json.dumps(inventory_document(inv, decisions), indent=1, sort_keys=False) + "\n")
        todo = [p for p in inv if not decisions.get(p)]
        for problem in policy["problems"]:
            print(f"  problem: {problem}")
        print(f"wrote {inv_path}: {len(inv)} files, {sum(v['annotations'] for v in inv.values())} CI gate annotations, "
              f"{sum(v['env_reads'] for v in inv.values())} CI reads, {sum(v['disabled'] for v in inv.values())} @Disabled, "
              f"{sum(v['enabled_if_env'] for v in inv.values())} @EnabledIfEnvironmentVariable, "
              f"{sum(v['requires_javafx'] for v in inv.values())} @RequiresJavaFX, "
              f"{sum(v['assumes'] for v in inv.values())} hardware assumptions, "
              f"{sum(v['conditions'] for v in inv.values())} platform or version conditions, {policy['count']} marked CI policy reads")
        for p in reopened:
            print(f"  accepted decision is a proposal again, its gate changed: {p}")
        for p in todo:
            print(f"  no decision yet: {p} (add \"decision\": \"{DECISION_PREFIX}<why it may stay out of CI>\" to its "
                  "entry, or make the test run in CI and regenerate)")
        return 0
    for problem in policy["problems"]:
        fail(problem)
    for path, v in sorted(inv.items()):
        if v["no_reason"]:
            fail(f"'{path}': {v['no_reason']} @DisabledIfEnvironmentVariable(named = \"CI\") without a disabledReason "
                 "(the policy needs the reason: simulation/doc/DISABLED_TESTS_POLICY.md)")
    want = inventory_document(inv)["files"]
    facts = lambda v: {k: v.get(k) for k in (*INVENTORY_KINDS, "reasons")}   # noqa: E731  (the decision is hand-written)
    for path in sorted(set(want) | set(recorded)):
        if path not in recorded:
            fail(f"'{path}' has a test that does not execute in CI ({want[path]['annotations']} CI gate annotation(s), "
                 f"{want[path]['env_reads']} CI read(s), {want[path]['disabled']} @Disabled, "
                 f"{want[path]['enabled_if_env']} @EnabledIfEnvironmentVariable, {want[path]['requires_javafx']} "
                 f"@RequiresJavaFX, {want[path]['assumes']} hardware assumption(s), {want[path]['conditions']} platform or version "
                 f"condition(s)) but is not in .github/ci-gated-tests.json: run `{regenerate}`, then add a "
                 f"decision (\"{DECISION_PREFIX}<why>\") to its entry, or make the test run in CI")
        elif path not in want:
            fail(f"'{path}' is in .github/ci-gated-tests.json but no test in it skips itself any more (stale): run "
                 f"`{regenerate}` and commit the file")
        else:
            rec = recorded[path] if isinstance(recorded[path], dict) else {}
            changes = [f"{k}: {rec.get(k)!r} recorded, {want[path][k]!r} in the source"
                       for k in (*INVENTORY_KINDS, "reasons") if rec.get(k) != want[path][k]]
            if changes:
                fail(f"'{path}': the gate changed since .github/ci-gated-tests.json was written ({'; '.join(changes)}): "
                     f"run `{regenerate}` and commit the file (it keeps the decision of each entry; an accepted "
                     f"decision becomes a proposal again, for the owner to accept as the gate now is)")
            dec = rec.get("decision")
            prefix = next((x for x in (DECISION_PREFIX, ACCEPTED_PREFIX) if isinstance(dec, str) and dec.startswith(x)), None)
            if prefix is None or len(dec) <= len(prefix) + 8:
                fail(f"'{path}' has no decision in .github/ci-gated-tests.json: add \"decision\": "
                     f"\"{DECISION_PREFIX}<why this test may stay out of CI>\" to its entry (or make the test run "
                     "in CI)")

    # 14. surefire settings reach the build only through command lines the guards parse
    hidden_args = 0
    for wf in (".github/workflows/maven.yml", ".github/workflows/weekly-integration.yml"):
        if not (root / wf).is_file():
            continue
        for n, text_line in maven_args_outside_run(read_workflow(root / wf)):
            hidden_args += 1
            fail(f"{wf}:{n}: `{text_line}` sets MAVEN_ARGS or an excludedGroups argument outside a `run:` "
                 "command line (an env: entry, a with: input): the guards read -D arguments only from run: "
                 "commands, so this would change which tests run without them seeing it; put the argument "
                 "on the mvnw command line")

    # 15. the default run of every module selects each of its test classes (Luciferase-8znoq.70)
    poms = [(rel, parse_xml(root / rel)) for rel in ["pom.xml"] + [f"{m}/pom.xml" for m in modules]
            if (root / rel).is_file()]
    for message in unmodelled_selection(poms) + command_line_selection(root, selection_properties(poms)):
        fail(message)
    for c in cmds:
        if c[2]:
            for prof in sorted(c[1]):
                if not CI_COMMAND_PROFILE.match(prof):
                    fail(f"a test command of maven.yml activates the profile '{prof}': only ci-batch-N and "
                         "ci-build are modelled")

    allowed, launchers = {}, {}
    for e in unselected:
        if len(e) not in (2, 3) or not all(str(x).strip() for x in e[:2]):
            fail(f"UNSELECTED_ALLOWLIST entry {e!r} needs (path, reason)"); continue
        allowed[e[0]] = e[1]
        launchers[e[0]] = set(e[2]) if len(e) == 3 else set()
    for e in unnamed:
        if len(e) in (2, 3):
            launchers[f"simulation/src/test/java/{e[0]}"] = set(e[2]) if len(e) == 3 else set()

    selection_examined, outside_tagged, outside_listed, used = 0, 0, 0, set()
    outside_gated, unmodelled = 0, set()
    has_performance = any(profile_id(pr) == "performance" for _, x in poms[:1] for pr in profiles_of(x))
    gated_files = set()
    if (root / ".github/ci-gated-tests.json").is_file():
        gated_files = set(json.loads((root / ".github/ci-gated-tests.json").read_text()).get("files", {}))

    def compiled(m, patterns):
        out = []
        for g in patterns:
            r = selection_regex(g)
            if r is None:
                unmodelled.add((m, g))
            else:
                out.append((g, r))
        return out

    classes, unrun, selection_counts, methods = test_selection(root, with_tests)
    tagged_counts = tagged_run_figures(root, classes, methods, fail)

    def listed(key, runs_under_performance):
        """A listed class runs only as far as its list entry says: every other test method is @Disabled,
        or tagged performance in a class -Pperformance runs."""
        for name, disabled, tags, _ in methods.get(key, ()):
            if not (disabled or name in launchers.get(key, ()) or ("performance" in tags and runs_under_performance)):
                fail(f"listed test class '{key}' has the test method '{name}', which no run executes: mark it "
                     "@Disabled with its reason, move it to a class that runs, or name it in the entry")

    default, performance = {}, {}
    for m in with_tests:
        eff = effective_surefire(root, m, wf_props)
        default[m] = (compiled(m, eff["includes"]), compiled(m, eff["excludes"]), eff["property_excludes"])
        performance[m] = None
        if has_performance:
            perf_eff = effective_surefire(root, m, wf_props, "performance")
            if "performance" in perf_eff["only_groups"]:
                performance[m] = (compiled(m, perf_eff["includes"]), compiled(m, perf_eff["excludes"]))

    def under_performance(m, rel):
        if performance[m] is None:
            return False
        inc, exc = performance[m]
        return matches([r for _, r in inc], rel) and not matches([r for _, r in exc], rel)

    for m, path, name, why in unrun:
        key = f"{path}::{name}"
        if key in allowed:
            outside_listed += 1
            used.add(key)
            listed(key, False)
        else:
            fail(f"tests of '{name}' in '{path}' never run: {why} (give them a concrete top-level or "
                 f"@Nested home, or add an UNSELECTED_ALLOWLIST entry '{key}')")
    for m in with_tests:
        includes, excludes, from_property = default[m]
        for _, sub, rel, perf in (c for c in classes if c[0] == m):
            selection_examined += 1
            hit = [g for g, r in excludes if matches([r], rel)]
            if not hit and matches([r for _, r in includes], rel):
                continue
            path = f"{m}/{sub}/{rel}"
            if perf and under_performance(m, rel):
                outside_tagged += 1
                if m == "simulation" and rel in un_paths:
                    listed(path, True)
            elif m == "simulation" and any(r.match(rel) for _, r in excl_re):
                outside_listed += 1
            elif m == "simulation" and rel in un_paths:
                outside_listed += 1
                listed(path, under_performance(m, rel))
            elif path in allowed:
                outside_listed += 1
                used.add(path)
                listed(path, under_performance(m, rel))
            elif hit and set(hit) <= from_property and path in gated_files:
                outside_gated += 1
            else:
                if hit and set(hit) <= from_property:
                    why = (f"a property makes it a surefire exclude in CI ({', '.join(hit)}), and it is not in "
                           ".github/ci-gated-tests.json")
                elif hit:
                    why = f"the effective surefire <excludes> pattern {', '.join(hit)} matches it"
                else:
                    why = "its name matches no surefire <includes>"
                fail(f"test class '{path}' is outside the default test run of module '{m}': {why}, so its "
                     "tests would not run; rename the class or narrow the pattern (a deliberate exception "
                     "is a class-level @Tag(\"performance\") on a class -Pperformance runs, or an "
                     "UNSELECTED_ALLOWLIST entry)")
    # each CI test command's -P profiles apply to its -pl modules: a class the plain configuration selects
    # must still be selected by one of the commands that run its module. simulation's batches are checks 2-5.
    for m in (x for x in with_tests if x != "simulation"):
        runs = {frozenset(c[1]) for c in cmds if c[2] and (not c[0] or m in c[0])}
        if not runs or frozenset() in runs:
            continue
        selections = []
        for profs in runs:
            eff = effective_surefire(root, m, wf_props, profs)
            selections.append(([r for _, r in compiled(m, eff["includes"])], [r for _, r in compiled(m, eff["excludes"])]))
        includes, excludes, _ = default[m]
        for _, sub, rel, _ in (c for c in classes if c[0] == m):
            if (matches([r for _, r in includes], rel) and not matches([r for _, r in excludes], rel)
                    and not any(matches(inc, rel) and not matches(exc, rel) for inc, exc in selections)):
                fail(f"test class '{m}/{sub}/{rel}' is run by no CI test command of module '{m}': each activates "
                     f"-P {' / '.join(sorted(','.join(sorted(p)) for p in runs))}, which leaves it out")
    for hit in selection_counts["opaque tags"]:
        fail(f"{hit}: a @Tag whose value is not a string literal: the guards cannot tell which tag it is")

    for path in sorted(set(allowed) - used):
        fail(f"UNSELECTED_ALLOWLIST entry '{path}' is stale (missing, has no tests, is selected by the "
             "default run, or runs under -Pperformance)")
    for m, pattern in sorted(unmodelled):
        fail(f"module '{m}': surefire pattern '{pattern}' is a form these guards do not model; write it as a "
             "path glob (**/Name*.java)")

    # a tag that CI excludes is run by some profile's <groups>, or is listed with its reason
    profile_groups = set()
    for _, pom_root in poms:
        for pr in profiles_of(pom_root):
            for el in pr.iter():
                if local(el.tag) == "groups":
                    profile_groups |= group_tags(text(el))
    listed_groups = {}
    for e in unrun_groups:
        if len(e) != 4 or not str(e[2]).strip():
            fail(f"UNRUN_GROUPS entry {e!r} needs (module, tag, reason, classes)"); continue
        listed_groups[(e[0], e[1])] = set(e[3])
    excluded_tags, unrun_tagged = set(), 0
    for m in with_tests:
        eff = effective_surefire(root, m, wf_props)
        if re.search(r"[!&()]", eff["groups_expression"]):
            fail(f"module '{m}': excludedGroups '{eff['groups_expression']}' is a tag expression these guards "
                 "do not model; separate tags with |")
        for tag in sorted(eff["groups"] - profile_groups):
            excluded_tags.add((m, tag))
            carriers = {f"{m}/{sub}/{rel}" for cm, sub, rel, _ in classes
                        if cm == m and any(tag in tags for _, _, tags, _ in methods[f"{m}/{sub}/{rel}"])}
            listed_here = listed_groups.get((m, tag))
            if listed_here is None:
                fail(f"tag '{tag}' is excluded in module '{m}' and no profile's <groups> runs it: add a profile "
                     f"that does, or an UNRUN_GROUPS entry naming the classes ({', '.join(sorted(carriers)) or 'none'})")
                continue
            unrun_tagged += len(carriers)
            for path in sorted(carriers - listed_here):
                fail(f"test class '{path}' carries the tag '{tag}', which CI excludes from module '{m}' and no "
                     "profile runs: drop the tag, or add the class to the UNRUN_GROUPS entry")
            for path in sorted(listed_here - carriers):
                fail(f"UNRUN_GROUPS entry ({m}, {tag}) lists '{path}', which has no test with that tag: stale")
    for m, tag in sorted(set(listed_groups) - excluded_tags):
        fail(f"UNRUN_GROUPS entry ({m}, {tag}) is stale (the module does not exclude the tag)")

    gpu_examined = gpu_census(root, classes, fail)

    # non-vacuity floors
    for key, have in (("modules", len(modules)), ("modules_with_tests", len(with_tests)),
                      ("batches", len(batches)), ("sim_tests", len(test_files)),
                      ("pkg_files", pkg_examined), ("ci_gate_files", len(inv)),
                      ("selection_classes", selection_examined), ("gpu_classes", gpu_examined)):
        if have < floors[key]:
            errors.append(f"examined {have} {key.replace('_', ' ')}, floor is {floors[key]} "
                          f"(check parsing, or lower the floor in {Path(__file__).name} in a PR that says why)")

    print(f"check-ci-coverage: modules={len(modules)} with-tests={len(with_tests)} "
          f"test-commands={sum(1 for c in cmds if c[2])} batches={len(batches)}; simulation *Test.java "
          f"examined={len(test_files)} uncovered={len(uncovered)} on-exclusion-list={excluded}; "
          f"in-two-batches={duplicated}; one-jvm batches={len(one_jvm)} one-jvm test files={one_jvm_files}; "
          f"test files package-checked={pkg_examined} "
          f"package-mismatches={pkg_bad}; test classes name-checked={name_examined} name-mismatches={name_bad}; "
          f"surefire configurations checked={excl_checked} failsafe plugins checked={failsafe_checked} "
          f"test jobs={len(test_jobs)} targeted runs checked={warm_checked}; MAVEN_ARGS outside run:={hidden_args}; CI gates: files={len(inv)} "
          f"annotations={sum(v['annotations'] for v in inv.values())} CI reads={sum(v['env_reads'] for v in inv.values())} "
          f"@Disabled={sum(v['disabled'] for v in inv.values())} "
          f"@EnabledIf={sum(v['enabled_if_env'] for v in inv.values())} @RequiresJavaFX={sum(v['requires_javafx'] for v in inv.values())} "
          f"hardware assumptions={sum(v['assumes'] for v in inv.values())} "
          f"conditions={sum(v['conditions'] for v in inv.values())} CI policy reads={policy['count']}; "
          f"GPU-gated classes={gpu_examined} "
          f"unnamed @Test files found={unnamed_found}; skipped-in-CI entries checked={skipped_checked}; "
          f"test classes selection-checked={selection_examined} outside-default-run: "
          f"performance-tagged={outside_tagged} listed={outside_listed} ci-gated-by-property={outside_gated} unrun-tagged={unrun_tagged}; {' '.join(f'{tag} tests={n}' for tag, n in tagged_counts)}; member classes with tests={selection_counts['members']} abstract test types={selection_counts['abstract']}")
    for m in errors:
        print("ERROR:", m, file=sys.stderr)
    if errors:
        return 2
    for f in failures:
        print("FAIL:", f)
    if failures:
        print(f"check-ci-coverage: {len(failures)} problem(s)")
        return 1
    print("check-ci-coverage: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
