#!/usr/bin/env python3
"""Compare a -Pperformance run with a committed baseline (Luciferase-8znoq.71).

The @Tag("performance") tests are excluded from the default build and no workflow runs them,
so their bounds are unwatched. This script reads the surefire XML reports of one
`./mvnw test -Pperformance` run (run it with -Dmaven.test.failure.ignore=true so every module
reports) and says what changed against a baseline taken on the same host.

  perf_baseline_check.py --root DIR [--root DIR ...] [--baseline FILE] [--min-executed N]
                         [--tolerance FRACTION] [--min-delta SECONDS] [--fail]
  perf_baseline_check.py --root DIR [--root DIR ...] --write-baseline FILE

--root may be given more than once, one directory per run of the same command. The runs are
combined: a test is in the result when any run executed it, its time is the largest of the
runs' times, and it is failing when any run failed it. A baseline written from several runs
therefore lists every test that failed in one of them as known failing, and its times allow
the noise between the runs; compare a later run against it with one --root.

Reports: every DIR/**/target/surefire-reports/TEST-*.xml. A test is identified as
classname.name. A test is EXECUTED when its testcase has no <skipped> child.

Checks
  executed    fewer than --min-executed executed tests exits 1 whatever --fail says: a run that
              executed nothing, or far less than the baseline, verified nothing and is not a report.
              The default is 1 without --baseline, and with --baseline ceil(0.9 * the baseline's
              test count), so a run of 1 test against a baseline of 500 fails. Pass --min-executed
              to set it yourself (a deliberately narrower run needs a smaller number).
  failing     an executed test with a <failure> or <error> child. Reported always; a test that
              also failed in the baseline is "known", any other is "new".
  slower      a test in both runs whose time exceeds the baseline by more than --tolerance
              (default 0.5, that is 50 percent) AND by more than --min-delta seconds (default
              0.25), so a 2 ms test doubling is not a finding. Timing on a shared host is noisy:
              compare runs from the same host only.
  new/missing tests present in only one of the two runs, listed with counts.

Exit codes
  0  report printed (findings are not failures unless --fail)
  1  the executed minimum was not met; or --fail was given and there is a new failing test or a
     slower test
  2  an input cannot be read (no baseline with --fail, an unparseable report or baseline)

--write-baseline writes the reports of this run as the baseline (JSON: executed tests with their
times, and the failing ones) and exits 0; commit the file together with the host and the date in
its "about" text.
"""
import argparse
import json
import math
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def parse_seconds(text):
    """Surefire writes a time of 1000 s or more with a thousands separator, as 1,234.5."""
    return float((text or "0").replace(",", "") or 0)


def read_baseline(path):
    try:
        doc = json.loads(Path(path).read_text())
        return doc["tests"], set(doc.get("failing", []))
    except (OSError, ValueError, KeyError) as e:
        print(f"ERROR: cannot read baseline {path}: {e}", file=sys.stderr)
        return None


def read_reports(root):
    tests, failing, skipped, files = {}, set(), 0, 0
    for f in sorted(Path(root).glob("**/target/surefire-reports/TEST-*.xml")):
        try:
            suite = ET.parse(f).getroot()
        except (ET.ParseError, OSError) as e:
            print(f"ERROR: cannot read {f}: {e}", file=sys.stderr)
            raise SystemExit(2) from None
        files += 1
        for case in suite.iter("testcase"):
            tid = f"{case.get('classname', '?')}.{case.get('name', '?')}"
            kids = {c.tag for c in case}
            if "skipped" in kids:
                skipped += 1
                continue
            tests[tid] = tests.get(tid, 0.0) + parse_seconds(case.get("time"))
            if kids & {"failure", "error"}:
                failing.add(tid)
    return tests, failing, skipped, files


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", action="append", help="directory searched for target/surefire-reports; "
                    "repeat for several runs of the same command (default: .)")
    ap.add_argument("--baseline", help="baseline JSON file")
    ap.add_argument("--write-baseline", metavar="FILE", help="write this run as the baseline")
    ap.add_argument("--min-executed", type=int, default=None,
                    help="fewest executed tests accepted; default 1, or 90 percent of the baseline's tests")
    ap.add_argument("--tolerance", type=float, default=0.5)
    ap.add_argument("--min-delta", type=float, default=0.25)
    ap.add_argument("--fail", action="store_true", help="exit 1 on a new failing or a slower test")
    a = ap.parse_args(argv)

    tests, failing, skipped, files = {}, set(), 0, 0
    for root in a.root or ["."]:
        t, f, sk, n = read_reports(root)
        for tid, secs in t.items():
            tests[tid] = max(tests.get(tid, 0.0), secs)
        failing |= f
        skipped += sk
        files += n
    print(f"perf-baseline: {files} report file(s), {len(tests)} executed, {skipped} skipped, {len(failing)} failing")

    base = None
    if a.baseline and not a.write_baseline:
        base = read_baseline(a.baseline)
        if base is None:
            return 2
    min_executed = a.min_executed
    if min_executed is None:
        min_executed = max(1, math.ceil(0.9 * len(base[0]))) if base else 1
    if len(tests) < min_executed:
        print(f"FAIL: {len(tests)} test(s) executed, fewer than the minimum {min_executed}"
              + (f" (90 percent of the baseline's {len(base[0])})" if a.min_executed is None and base else "")
              + ": the run verified nothing (wrong profile, no reports, or every test skipped)")
        return 1

    if a.write_baseline:
        doc = {"about": "performance baseline: set the host, the date and the command here",
               "tests": {k: round(v, 3) for k, v in sorted(tests.items())},
               "failing": sorted(failing)}
        Path(a.write_baseline).write_text(json.dumps(doc, indent=1) + "\n")
        print(f"wrote {a.write_baseline}: {len(tests)} tests, {len(failing)} failing")
        return 0

    if base is None:
        print("no baseline given: failing tests only")
        if a.fail:
            print("ERROR: --fail needs --baseline", file=sys.stderr)
            return 2
        for t in sorted(failing):
            print(f"  failing: {t}")
        return 0

    base_tests, base_failing = base
    new_failing = sorted(failing - base_failing)
    known_failing = sorted(failing & base_failing)
    slower = []
    for t, secs in tests.items():
        if t in base_tests:
            was = parse_seconds(str(base_tests[t]))
            if secs > was * (1 + a.tolerance) and secs - was > a.min_delta:
                slower.append((t, was, secs))
    slower.sort(key=lambda x: x[2] - x[1], reverse=True)
    new = sorted(set(tests) - set(base_tests))
    missing = sorted(set(base_tests) - set(tests))

    print(f"baseline: {len(base_tests)} tests, {len(base_failing)} failing; tolerance {a.tolerance:.0%} and {a.min_delta} s")
    for t in new_failing:
        print(f"  NEW FAILING: {t}")
    for t in known_failing:
        print(f"  failing (also in the baseline): {t}")
    for t, was, now in slower:
        print(f"  SLOWER: {t}: {was:.3f} s -> {now:.3f} s")
    print(f"  {len(new)} test(s) not in the baseline, {len(missing)} baseline test(s) not run")
    findings = bool(new_failing or slower)
    print("findings: " + ("yes" if findings else "none"))
    return 1 if (findings and a.fail) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
