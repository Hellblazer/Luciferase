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
Exit 2 when an input cannot be read or parsed (a truncated pom, a missing file) or a
non-vacuity floor is not met (a check that examined too little must not pass).

Poms are parsed as XML (comments are ignored by the parser). Only
.github/workflows/maven.yml is read; the other workflows (weekly-integration,
gpu-*, release) do not count as test coverage here. Only the text of `run:` values
is read, as shell: full-line comments dropped, backslash continuations joined, each
mvnw command tokenised with shlex. A step's `name:` line is never a command.

Glob semantics follow surefire (Ant patterns) against the path relative to the
test source root: "**/" matches zero or more directories, "*" matches within one
path segment, "?" one character.
"""
import argparse
import json
import re
import shlex
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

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
    (f"com/hellblazer/luciferase/simulation/{MP}/{name}.java", MP_REASON, "Luciferase-8znoq.7")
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
# *Test.java that contain @Test but match no surefire include, so their test
# methods never run in CI. Listed, not renamed or deleted, by Luciferase-8znoq.5;
# each needs a decision (rename to *Test, move out of the test tree, or drop the
# @Test annotations). Not tracked by a bead yet: see the finding in PR #301.
_P = "com/hellblazer/luciferase/simulation/"
_UNNAMED = "contains @Test but its name matches no surefire include, so the methods never run"
UNNAMED_TEST_ALLOWLIST = [
    (_P + "topology/DynamicTopologyDemo.java", _UNNAMED),
    (_P + "von/SpatialNeighborIndexBaselineBenchmark.java", _UNNAMED),
    (_P + "von/TetreeKNearestColdCacheBenchmark.java", _UNNAMED),
    (_P + "distributed/integration/PerformanceStabilityTestValidation.java", _UNNAMED),
    (_P + "distributed/grid/PerformanceBenchmark.java", _UNNAMED),
    (_P + "animation/VolumeAnimatorBenchmark.java", _UNNAMED),
    (_P + "viz/PredatorPreyGridWebDemo.java", _UNNAMED),
    (_P + "viz/render/OctreeBuilderBenchmark.java", _UNNAMED),
    (_P + "viz/render/RegionStreamerBatchingBenchmark.java", _UNNAMED),
    (_P + "viz/render/RegionStreamerPoolingBenchmark.java", _UNNAMED),
]

# --- Non-vacuity floors (today's counts, 2026-12-17) ----------------------------
# These bound what THIS script examines (modules, batches, test files), so that a check
# that looked at too little cannot pass. They are not executed-test counts: those are in
# .github/test-floors.json, checked by scripts/check_test_floors.py against the surefire
# reports. The two measure different things and stay separate; a PR that merges or
# removes a module, or deletes many tests, may have to change both.
# modules in the root pom: 8; of those with test sources: 7; ci-batch profiles: 5;
# simulation *Test.java: 419 (floor 400 leaves room for deletions); test source files
# whose package is compared with their directory: 1302, 2026-12-19 (floor 1200). A change that
# legitimately lowers one of these (SU-4.1 merged geometry into common: modules
# 10 to 9, with tests 9 to 8; SU-4.4 moved dyada-java to its own repository:
# modules 9 to 8, with tests 8 to 7) lowers the floor in the same PR; raise a
# floor when the count grows.
FLOORS = {"modules": 8, "modules_with_tests": 7, "batches": 5, "sim_tests": 400, "pkg_files": 1200}

TEST_GOALS = {"surefire:test", "test", "verify", "integration-test", "install", "package"}
SEPARATORS = {"&&", "||", ";", "|", "&"}


def local(tag):
    return tag.rsplit("}", 1)[-1]


def children(el, name):
    return [c for c in el if local(c.tag) == name]


def descend(el, *path):
    cur = [el]
    for name in path:
        cur = [c for e in cur for c in children(e, name)]
    return cur


def text(el):
    return (el.text or "").strip()


def glob_to_regex(glob):
    out, i = [], 0
    while i < len(glob):
        if glob.startswith("**/", i):
            out.append("(?:.*/)?"); i += 3
        elif glob.startswith("**", i):
            out.append(".*"); i += 2
        elif glob[i] == "*":
            out.append("[^/]*"); i += 1
        elif glob[i] == "?":
            out.append("[^/]"); i += 1
        else:
            out.append(re.escape(glob[i])); i += 1
    return re.compile("^" + "".join(out) + "$")


def parse_xml(path):
    try:
        return ET.parse(path).getroot()
    except (ET.ParseError, OSError) as e:
        print(f"ERROR: cannot parse {path}: {e}", file=sys.stderr)
        raise SystemExit(2) from None


def surefire_config(plugins_parent):
    """<configuration> elements of maven-surefire-plugin under a <build><plugins>."""
    cfgs = []
    for plugin in descend(plugins_parent, "build", "plugins", "plugin"):
        if any(text(a) == "maven-surefire-plugin" for a in children(plugin, "artifactId")):
            cfgs.extend(children(plugin, "configuration"))
    return cfgs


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


RUN_KEY = re.compile(r"^(\s*)(-\s+)?run:[ \t]*(.*)$")
BLOCK_HEADER = re.compile(r"^[|>][+-]?[0-9]?[ \t]*(#.*)?$")


def run_scripts(raw):
    """The text of every `run:` value of a workflow, one list of lines per value (inline
    value plus any more-indented continuation lines, or a | / > block). Nothing else is
    returned, so a step's `name:` or `env:` text that mentions mvnw is not a command."""
    lines, out, i = raw.splitlines(), [], 0
    while i < len(lines):
        m = RUN_KEY.match(lines[i])
        if not m:
            i += 1
            continue
        key_col = len(m.group(1)) + len(m.group(2) or "")
        rest = m.group(3)
        i += 1
        cont = []
        while i < len(lines) and (not lines[i].strip() or len(lines[i]) - len(lines[i].lstrip()) > key_col):
            cont.append(lines[i]); i += 1
        out.append(cont if BLOCK_HEADER.match(rest) else [rest] + cont)
    return out


def workflow_commands(path):
    """-> list of (modules set, profiles set, runs_tests bool) per mvnw command."""
    try:
        raw = Path(path).read_text()
    except OSError as e:
        print(f"ERROR: cannot read {path}: {e}", file=sys.stderr)
        raise SystemExit(2) from None
    joined = []
    for body in run_scripts(raw):
        buf = ""
        for l in body:
            if l.lstrip().startswith("#"):
                continue
            if l.rstrip().endswith("\\"):
                buf += l.rstrip()[:-1] + " "
            else:
                joined.append(buf + l); buf = ""
        if buf:
            joined.append(buf)
    cmds = []
    for line in joined:
        if "mvnw" not in line and "mvn " not in line:
            continue
        try:
            toks = shlex.split(line, comments=True, posix=True)
        except ValueError:
            continue
        group = []
        for t in toks + [";"]:
            if t in SEPARATORS:
                if group:
                    c = parse_mvn(group)
                    if c:
                        cmds.append(c)
                group = []
            else:
                group.append(t)
    return cmds


def parse_mvn(toks):
    idx = [i for i, t in enumerate(toks) if re.search(r"(^|/)mvnw?$", t)]
    if not idx:
        return None
    args = toks[idx[0] + 1:]
    mods, profs, goals, skip, targeted = set(), set(), set(), False, False
    i = 0
    while i < len(args):
        a = args[i]
        if a in ("-pl", "--projects") and i + 1 < len(args):
            mods |= {m for m in args[i + 1].split(",") if m}; i += 2; continue
        if a.startswith("--projects="):
            mods |= {m for m in a.split("=", 1)[1].split(",") if m}
        elif a == "-P" and i + 1 < len(args):
            profs |= {p for p in args[i + 1].split(",") if p}; i += 2; continue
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
    return mods, profs, runs


# JUnit 5 annotations that make a method a test, plain or fully qualified.
TEST_ANNOTATION = re.compile(
    r"@(?:org\.junit\.jupiter\.api\.)?(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")

# @DisabledIfEnvironmentVariable( ... named = "CI" ... ), allowing a long disabledReason before or after.
CI_GATE = re.compile(r'@DisabledIfEnvironmentVariable\s*\((?:[^()"]|"[^"]*")*?named\s*=\s*"CI"')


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


def strip_java_comments(src):
    src = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    return re.sub(r"//[^\n]*", "", src)


def main(argv):
    ap = argparse.ArgumentParser(description=(__doc__ or "").split("\n")[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--exclusions-json", help="test hook: JSON {exclusions:[[glob,reason,bead]], "
                    "unnamed:[[path,reason]], skipped_in_ci:[[glob,reason,bead]]} replacing the "
                    "built-in lists")
    for k, v in FLOORS.items():
        ap.add_argument("--min-" + k.replace("_", "-"), type=int, default=v)
    a = ap.parse_args(argv)
    floors = {k: getattr(a, "min_" + k) for k in FLOORS}
    exclusions, unnamed = SIMULATION_TEST_EXCLUSIONS, UNNAMED_TEST_ALLOWLIST
    skipped_in_ci = SKIPPED_IN_CI
    if a.exclusions_json:
        j = json.loads(Path(a.exclusions_json).read_text())
        exclusions = [tuple(e) for e in j.get("exclusions", [])]
        unnamed = [tuple(e) for e in j.get("unnamed", [])]
        skipped_in_ci = [tuple(e) for e in j.get("skipped_in_ci", [])]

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
        if len(e) != 2 or not all(str(x).strip() for x in e):
            fail(f"UNNAMED_TEST_ALLOWLIST entry {e!r} needs (path, reason)"); continue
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

    # non-vacuity floors
    for key, have in (("modules", len(modules)), ("modules_with_tests", len(with_tests)),
                      ("batches", len(batches)), ("sim_tests", len(test_files)),
                      ("pkg_files", pkg_examined)):
        if have < floors[key]:
            errors.append(f"examined {have} {key.replace('_', ' ')}, floor is {floors[key]} "
                          f"(check parsing, or lower the floor in {Path(__file__).name} in a PR that says why)")

    print(f"check-ci-coverage: modules={len(modules)} with-tests={len(with_tests)} "
          f"test-commands={sum(1 for c in cmds if c[2])} batches={len(batches)}; simulation *Test.java "
          f"examined={len(test_files)} uncovered={len(uncovered)} on-exclusion-list={excluded}; "
          f"in-two-batches={duplicated}; test files package-checked={pkg_examined} "
          f"package-mismatches={pkg_bad}; unnamed @Test files found={unnamed_found}; skipped-in-CI entries checked={skipped_checked}")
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
