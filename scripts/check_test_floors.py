#!/usr/bin/env python3
"""Per-module executed-test floors (Luciferase-8znoq.52). Entry point:
scripts/check-test-floors.sh.

check_ci_coverage.py proves every test is *reachable* from a CI job. It cannot see
tests lost by selection: a tag, an excludedGroups override, a module <excludes>, a
renamed class, @Disabled. This tool counts what surefire actually executed.

  summarize   run in each test job after Maven (if: always()): read
              **/target/surefire-reports/TEST-*.xml and emit one line
              "summary=<json>" for $GITHUB_OUTPUT (the job's output). Never fails
              the job: a missing or empty report set is reported by `check`.
  check       run in the build-status job: sum, per module, tests minus skipped over
              every job in `needs`, and compare with the committed floor file
              (.github/test-floors.json: {"modules": {module: minimum executed}}).

The figure is EXECUTIONS summed over the jobs, not distinct tests. A class that two
jobs both run (simulation: 23 classes match two ci-batch profiles) counts twice, so
removing a duplicate include from a profile lowers the count. The table shows how
many classes ran in more than one job and the executions they add ("dup").

  lowered     run in the build-status job of a pull request: compare the floor file with
              the base branch's and, when a floor is lower or removed, require a
              Luciferase-<id> bead in the PR title or description (env PR_TITLE, PR_BODY).

Exit 1: a module is below its floor, ABOVE it, has no floor, or a job's summary is
missing, unreadable or empty (non-vacuity: a job that executed nothing must not pass).
Exit 2: an input (floor file, needs file, base file, changed-files file) cannot be read
or parsed.

The floors are EXACT: a module's count must equal its floor. Below the floor, tests were
lost. Above it, a PR added tests without raising the floor, and the unrecorded headroom
would hide a later loss of the same size. The failure names the line to change and the
number to put in it. To change a floor, edit .github/test-floors.json in the PR; a PR
that lowers a floor must name a bead (checked by `lowered`).

Two floor sources exist on purpose. This file counts tests EXECUTED in CI. The constants
FLOORS in scripts/check_ci_coverage.py are non-vacuity minimums for what that script
examines (modules, batches, simulation test files). A change can need both.
"""
import argparse
import hashlib
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

FLOOR_HELP = [
    "Usual causes of a module below its floor: a deleted or renamed test; a test newly tagged "
    "performance (or another excluded group); a test newly skipped in CI (@Disabled, or an "
    "assumption or @EnabledIf/@DisabledIf that evaluates differently on the runner); an "
    "excludedGroups/<excludes> change; a module removed from a CI job's -pl list; a class "
    "matched by two ci-batch profiles that lost one of its includes (a duplicated class counts "
    "once per job, so removing the duplicate lowers the count).",
    "Added tests: raise the floor. The floors are exact, so a count above the floor means the PR "
    "added tests without recording them; set the floor to the executed count.",
    "To change a floor: edit .github/test-floors.json in the PR. A PR that LOWERS a floor must "
    "name the bead that justifies the loss (Luciferase-<id>) in the PR title or description, and "
    "in the commit message. Never lower a floor to make a run pass.",
]
LIST_CAP = 20
TEST_ANNOTATION = re.compile(r"@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")
BEAD = re.compile(r"\bLuciferase-[a-z0-9]{3,}(?:\.[0-9]+)*")


def class_key(name):
    """Short stable id of a test class name (keeps the job output small)."""
    return hashlib.sha1(name.encode()).hexdigest()[:8]


def local(tag):
    return tag.rsplit("}", 1)[-1]


def read_suite_counts(path):
    """-> (name, tests, skipped, failures, errors) from the <testsuite> elements of a report.
    The counts come from the `tests` attribute, never from the number of <testcase>
    elements (@Nested and parameterised reports repeat testcases)."""
    root = ET.parse(path).getroot()
    suites = [root] if local(root.tag) == "testsuite" else [e for e in root if local(e.tag) == "testsuite"]
    if not suites:
        raise ValueError("no <testsuite> element")
    tot = [0, 0, 0, 0]
    for s in suites:
        for i, k in enumerate(("tests", "skipped", "failures", "errors")):
            tot[i] += int(s.get(k, "0"))
    return (suites[0].get("name") or path.name, *tot)


def summarize(root, job):
    root = Path(root)
    modules, unreadable = {}, []
    for rep in sorted(root.rglob("TEST-*.xml")):
        if rep.parent.name != "surefire-reports" or rep.parent.parent.name != "target":
            continue
        mod = rep.parent.parent.parent.relative_to(root).as_posix() or "."
        m = modules.setdefault(mod, {"tests": 0, "skipped": 0, "failures": 0, "errors": 0, "files": 0,
                                     "classes": {}})
        try:
            name, t, s, f, e = read_suite_counts(rep)
        except (ET.ParseError, OSError, ValueError) as ex:
            unreadable.append(f"{rep.relative_to(root).as_posix()}: {ex}")
            continue
        m["tests"] += t; m["skipped"] += s; m["failures"] += f; m["errors"] += e; m["files"] += 1
        k = class_key(name)
        m["classes"][k] = m["classes"].get(k, 0) + t - s
    return {"job": job, "modules": modules, "unreadable": unreadable}


def executed(m):
    return m["tests"] - m["skipped"]


def cmd_summarize(a):
    summary = summarize(a.root, a.job)
    total = sum(executed(m) for m in summary["modules"].values())
    print(f"test-summary[{a.job}]: modules={len(summary['modules'])} executed={total} "
          f"unreadable-reports={len(summary['unreadable'])}", file=sys.stderr)
    for mod, m in sorted(summary["modules"].items()):
        print(f"  {mod}: executed={executed(m)} (tests={m['tests']} skipped={m['skipped']} "
              f"failures={m['failures']} errors={m['errors']} files={m['files']})", file=sys.stderr)
    for u in summary["unreadable"]:
        print(f"  unreadable report: {u}", file=sys.stderr)
    line = json.dumps(summary, separators=(",", ":"), sort_keys=True)
    print(("summary=" + line) if a.github_output else line)
    return 0


def load_json(path, what):
    try:
        return json.loads(Path(path).read_text())
    except (OSError, ValueError) as e:
        print(f"ERROR: cannot read {what} {path}: {e}", file=sys.stderr)
        return None


def read_floors(path, what):
    """-> {module: floor} from a floor file, or None after printing why not."""
    doc = load_json(path, what)
    if doc is None:
        return None
    floors = doc.get("modules") if isinstance(doc, dict) else None
    if (not isinstance(floors, dict) or not floors
            or not all(isinstance(v, int) and not isinstance(v, bool) and v >= 1 for v in floors.values())):
        print(f"ERROR: {path} must be {{\"modules\": {{module: integer >= 1}}}} with at least "
              "one module", file=sys.stderr)
        return None
    return floors


def scan_sources(src_root, mod):
    """-> ({class key: class name}, [names of classes with a test annotation]) from the test
    sources of one module. Nested classes are named Outer$Inner, as in the reports."""
    base = Path(src_root) / mod / "src" / "test" / "java"
    names, tests = {}, []
    if not base.is_dir():
        return names, tests
    for p in sorted(base.rglob("*.java")):
        fq = ".".join(p.relative_to(base).with_suffix("").parts)
        try:
            text = p.read_text(errors="replace")
        except OSError:
            continue
        names[class_key(fq)] = fq
        for inner in re.findall(r"\bclass\s+(\w+)", text):
            names.setdefault(class_key(f"{fq}${inner}"), f"{fq}${inner}")
        if TEST_ANNOTATION.search(text):
            tests.append(fq)
    return names, tests


def read_removed(path):
    """-> paths a change deleted or renamed away, from `git diff --name-status` lines; None on error."""
    try:
        text = Path(path).read_text()
    except OSError as e:
        print(f"ERROR: cannot read changed-files file {path}: {e}", file=sys.stderr)
        return None
    removed = []
    for line in text.splitlines():
        f = line.split("\t")
        if len(f) >= 2 and f[0][:1] in ("D", "R"):
            removed.append(f[1])
    return removed


def listed(heading, items):
    items = sorted(items)
    shown = ", ".join(items[:LIST_CAP]) + (f", ... and {len(items) - LIST_CAP} more" if len(items) > LIST_CAP else "")
    return f"  {heading} ({len(items)}): {shown}"


def cmd_check(a):
    floors = read_floors(a.floors, "floor file")
    needs = load_json(a.needs, "needs file")
    removed = read_removed(a.changed) if a.changed else []
    if floors is None or needs is None or removed is None:
        return 2
    if not isinstance(needs, dict) or not needs:
        print(f"ERROR: {a.needs} must be a non-empty object (toJSON(needs)); examined no jobs",
              file=sys.stderr)
        return 2

    failures = []
    totals = {}   # module -> [executed, skipped]
    seen = {}     # module -> {class key: [jobs running it, executions summed]}
    job_rows = []
    for job in sorted(needs):
        info = needs[job] if isinstance(needs[job], dict) else {}
        result = info.get("result")
        raw = (info.get("outputs") or {}).get("summary") if isinstance(info.get("outputs"), dict) else None
        if result != "success":
            failures.append(f"job '{job}' result is '{result}', not success")
        if not raw:
            failures.append(f"job '{job}' published no test summary: its surefire reports are missing "
                            "(did the summarize step run, and did Maven reach the test phase?)")
            job_rows.append((job, 0, 0))
            continue
        try:
            s = json.loads(raw)
            mods = s["modules"]
            unreadable = s.get("unreadable", [])
            label = s.get("job")
            assert isinstance(mods, dict)
            for m in mods.values():
                executed(m)
        except (ValueError, KeyError, TypeError, AssertionError) as e:
            failures.append(f"job '{job}' test summary is not parseable ({e!r})")
            job_rows.append((job, 0, 0))
            continue
        if label != job:
            failures.append(f"job '{job}' published a summary labelled '{label}': the summary came "
                            "from another job's slot (check the --job argument of the summarize step)")
        for u in unreadable:
            failures.append(f"job '{job}' has an unreadable surefire report: {u}")
        n = sum(executed(m) for m in mods.values())
        job_rows.append((job, len(mods), n))
        if n <= 0:
            failures.append(f"job '{job}' executed 0 tests (reports missing or all skipped)")
        for mod, m in mods.items():
            t = totals.setdefault(mod, [0, 0])
            t[0] += executed(m); t[1] += m["skipped"]
            for k, ex in (m.get("classes") or {}).items():
                c = seen.setdefault(mod, {}).setdefault(k, [0, 0])
                c[0] += 1; c[1] += ex

    def dup(mod):
        """-> (classes run by more than one job, executions beyond each class's first job)."""
        multi = [(jobs, ex) for jobs, ex in seen.get(mod, {}).values() if jobs > 1]
        return len(multi), sum(ex - ex // jobs for jobs, ex in multi)

    rows, below = [], []
    for mod in sorted(set(floors) | set(totals)):
        ex, sk = totals.get(mod, [0, 0])
        fl = floors.get(mod)
        dc, de = dup(mod)
        if fl is None:
            status = "NO FLOOR"
            below.append(f"module '{mod}' has reports ({ex} executed, {sk} skipped) but no floor in "
                         f"{a.floors}; add it")
        elif ex < fl:
            status = "BELOW"
            below.append(f"module '{mod}' executed {ex} tests, floor is {fl}"
                         + (" (no reports found for it)" if mod not in totals else ""))
        elif ex > fl:
            status = "ABOVE"
            below.append(f"module '{mod}' executed {ex} tests, floor is {fl}: change \"{mod}\": {fl} to "
                         f"\"{mod}\": {ex} in {a.floors} (tests were added; the floors are exact, so one "
                         "left behind would hide a later loss of the same size)")
        else:
            status = "ok"
        rows.append((mod, ex, sk, "-" if fl is None else fl, "-" if fl is None else ex - fl,
                     f"{dc}/+{de}" if dc else "0", status))
    failures += below

    w = max([len("module")] + [len(r[0]) for r in rows])
    print("executions per module, summed over the test jobs (a class run by two jobs counts twice; "
          "dup = classes in >1 job / extra executions)")
    print(f"{'module'.ljust(w)}  {'executed':>8}  {'skipped':>7}  {'floor':>6}  {'headroom':>8}  {'dup':>9}  status")
    for mod, ex, sk, fl, hr, dp, st in rows:
        print(f"{mod.ljust(w)}  {ex:>8}  {sk:>7}  {str(fl):>6}  {str(hr):>8}  {dp:>9}  {st}")
    print(f"{'total'.ljust(w)}  {sum(r[1] for r in rows):>8}  {sum(r[2] for r in rows):>7}  "
          f"{sum(r[3] for r in rows if isinstance(r[3], int)):>6}")
    print("jobs: " + ", ".join(f"{j}={n} tests/{m} modules" for j, m, n in job_rows))

    names, tests = {}, {}
    for mod in set(totals) | set(seen):
        names[mod], tests[mod] = scan_sources(a.src_root, mod)
    for mod, ex, sk, fl, hr, dp, st in rows:
        if st != "BELOW":
            continue
        ran = seen.get(mod, {})
        gone = [c for c in tests.get(mod, []) if class_key(c) not in ran]
        zero = [names[mod].get(k, "#" + k) for k, (jobs, n) in ran.items() if n == 0]
        dropped = [r for r in removed if mod != "." and r.startswith(mod + "/src/test/")]
        print(f"module '{mod}' is below its floor: where the tests may have gone")
        if gone:
            print(listed("test classes in the source tree with no report in any job", gone))
        if zero:
            print(listed("test classes whose reports executed 0 tests", zero))
        if dropped:
            print(listed("test sources removed or renamed by this change", dropped))
        if not (gone or zero or dropped):
            print("  no test class is missing from the reports; compare the per-class counts below "
                  "with the last green main run")
    print("::group::per-class executed tests: module, class, executed (a lost class shows as a diff "
          "against the same group in the last green main run)")
    for mod in sorted(seen):
        for name, ex, jobs in sorted((names[mod].get(k, "#" + k), c[1], c[0]) for k, c in seen[mod].items()):
            print(f"{mod.ljust(w)}  {name}  {ex}" + (f"  [{jobs} jobs]" if jobs > 1 else ""))
    print("::endgroup::")
    if failures:
        for f in failures:
            print("FAIL:", f)
        print(f"check-test-floors: {len(failures)} problem(s)")
        for line in FLOOR_HELP:
            print(line)
        return 1
    print("check-test-floors: OK")
    return 0


def cmd_lowered(a):
    new = read_floors(a.floors, "floor file")
    base = read_floors(a.base, "base floors file")
    if new is None or base is None:
        return 2
    lowered = [(m, v, new.get(m)) for m, v in sorted(base.items()) if m not in new or new[m] < v]
    if not lowered:
        print("check-test-floors lowered: no floor lowered against the base: OK")
        return 0
    ids = sorted(set(BEAD.findall(os.environ.get("PR_TITLE", "") + "\n" + os.environ.get("PR_BODY", ""))))
    for m, old, now in lowered:
        print(f"floor of '{m}' lowered from {old} to " + ("none (removed)" if now is None else str(now)))
    if ids:
        print(f"check-test-floors lowered: {len(lowered)} floor(s) lowered; the PR names {', '.join(ids)}: OK")
        return 0
    print("FAIL: a PR that lowers a floor must name the bead that justifies it. Put Luciferase-<id> "
          "(for example Luciferase-8znoq.58) in the PR title or description, then push a commit so the "
          "run reads the edited text. Never lower a floor to make a run pass.")
    return 1


def main(argv):
    ap = argparse.ArgumentParser(description=(__doc__ or "").split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("summarize", help="summarize surefire reports under --root")
    s.add_argument("--root", default=".")
    s.add_argument("--job", default="job")
    s.add_argument("--github-output", action="store_true", help="print 'summary=<json>'")
    s.set_defaults(fn=cmd_summarize)
    c = sub.add_parser("check", help="compare summaries with the floor file")
    c.add_argument("--floors", default=".github/test-floors.json")
    c.add_argument("--needs", required=True, help="JSON file holding toJSON(needs)")
    c.add_argument("--src-root", default=".", help="repository root, to name classes from the test sources")
    c.add_argument("--changed", help="`git diff --name-status` of the change, to name removed test sources")
    c.set_defaults(fn=cmd_check)
    lo = sub.add_parser("lowered", help="a lowered floor must name a bead in PR_TITLE or PR_BODY")
    lo.add_argument("--floors", default=".github/test-floors.json")
    lo.add_argument("--base", required=True, help="the base branch's floor file")
    lo.set_defaults(fn=cmd_lowered)
    a = ap.parse_args(argv)
    return a.fn(a)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
