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

Exit 1: a module is below its floor, has no floor, or a job's summary is missing,
unreadable or empty (non-vacuity: a job that executed nothing must not pass).
Exit 2: an input (floor file, needs file) cannot be read or parsed.

Counts that rise never fail. To change a floor, edit .github/test-floors.json; a PR
that lowers a floor must name a bead in its description and commit message.
"""
import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

FLOOR_HELP = (
    "To change a floor: edit .github/test-floors.json in the PR (raise it when tests are "
    "added). A PR that LOWERS a floor must name the bead that justifies the loss, in the PR "
    "description and the commit message. Never lower a floor to make a run pass."
)


def local(tag):
    return tag.rsplit("}", 1)[-1]


def read_suite_counts(path):
    """-> (tests, skipped, failures, errors) summed over the <testsuite> elements of a report."""
    root = ET.parse(path).getroot()
    suites = [root] if local(root.tag) == "testsuite" else [e for e in root if local(e.tag) == "testsuite"]
    if not suites:
        raise ValueError("no <testsuite> element")
    tot = [0, 0, 0, 0]
    for s in suites:
        for i, k in enumerate(("tests", "skipped", "failures", "errors")):
            tot[i] += int(s.get(k, "0"))
    return tuple(tot)


def summarize(root, job):
    root = Path(root)
    modules, unreadable = {}, []
    for rep in sorted(root.rglob("TEST-*.xml")):
        if rep.parent.name != "surefire-reports" or rep.parent.parent.name != "target":
            continue
        mod = rep.parent.parent.parent.relative_to(root).as_posix() or "."
        m = modules.setdefault(mod, {"tests": 0, "skipped": 0, "failures": 0, "errors": 0, "files": 0})
        try:
            t, s, f, e = read_suite_counts(rep)
        except (ET.ParseError, OSError, ValueError) as ex:
            unreadable.append(f"{rep.relative_to(root).as_posix()}: {ex}")
            continue
        m["tests"] += t; m["skipped"] += s; m["failures"] += f; m["errors"] += e; m["files"] += 1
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


def cmd_check(a):
    floors_doc = load_json(a.floors, "floor file")
    needs = load_json(a.needs, "needs file")
    if floors_doc is None or needs is None:
        return 2
    floors = floors_doc.get("modules") if isinstance(floors_doc, dict) else None
    if (not isinstance(floors, dict) or not floors
            or not all(isinstance(v, int) and not isinstance(v, bool) and v >= 1 for v in floors.values())):
        print(f"ERROR: {a.floors} must be {{\"modules\": {{module: integer >= 1}}}} with at least "
              "one module", file=sys.stderr)
        return 2
    if not isinstance(needs, dict) or not needs:
        print(f"ERROR: {a.needs} must be a non-empty object (toJSON(needs)); examined no jobs",
              file=sys.stderr)
        return 2

    failures = []
    totals = {}   # module -> [executed, skipped]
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
            assert isinstance(mods, dict)
            for m in mods.values():
                executed(m)
        except (ValueError, KeyError, TypeError, AssertionError) as e:
            failures.append(f"job '{job}' test summary is not parseable ({e!r})")
            job_rows.append((job, 0, 0))
            continue
        for u in unreadable:
            failures.append(f"job '{job}' has an unreadable surefire report: {u}")
        n = sum(executed(m) for m in mods.values())
        job_rows.append((job, len(mods), n))
        if n <= 0:
            failures.append(f"job '{job}' executed 0 tests (reports missing or all skipped)")
        for mod, m in mods.items():
            t = totals.setdefault(mod, [0, 0])
            t[0] += executed(m); t[1] += m["skipped"]

    rows, below = [], []
    for mod in sorted(set(floors) | set(totals)):
        ex, sk = totals.get(mod, [0, 0])
        fl = floors.get(mod)
        if fl is None:
            status = "NO FLOOR"
            if ex > 0:
                below.append(f"module '{mod}' executed {ex} tests but has no floor in {a.floors}; add it")
        elif ex < fl:
            status = "BELOW"
            below.append(f"module '{mod}' executed {ex} tests, floor is {fl}"
                         + (" (no reports found for it)" if mod not in totals else ""))
        else:
            status = "ok"
        rows.append((mod, ex, sk, "-" if fl is None else fl, status))
    failures += below

    w = max([len("module")] + [len(r[0]) for r in rows])
    print(f"{'module'.ljust(w)}  {'executed':>8}  {'skipped':>7}  {'floor':>6}  status")
    for mod, ex, sk, fl, st in rows:
        print(f"{mod.ljust(w)}  {ex:>8}  {sk:>7}  {str(fl):>6}  {st}")
    print(f"{'total'.ljust(w)}  {sum(r[1] for r in rows):>8}  {sum(r[2] for r in rows):>7}  "
          f"{sum(r[3] for r in rows if isinstance(r[3], int)):>6}")
    print("jobs: " + ", ".join(f"{j}={n} tests/{m} modules" for j, m, n in job_rows))
    if failures:
        for f in failures:
            print("FAIL:", f)
        print(f"check-test-floors: {len(failures)} problem(s)")
        print(FLOOR_HELP)
        return 1
    print("check-test-floors: OK")
    return 0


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
    c.set_defaults(fn=cmd_check)
    a = ap.parse_args(argv)
    return a.fn(a)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
