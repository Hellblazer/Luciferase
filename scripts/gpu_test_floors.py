#!/usr/bin/env python3
"""Per-class executed-test floors for the weekly GPU run (Luciferase-8znoq.71).

The tests that need a GPU skip themselves on a GitHub runner, and they skip the same way on a
self-hosted host that has lost its device: an unset variable, an @EnabledIf probe or a JUnit
assumption, and surefire still reports BUILD SUCCESS. So .github/workflows/weekly-gpu.yml
counts what executed, class by class, against .github/gpu-test-floors.json
({"about": ..., "classes": {"<fully qualified class>": <executed tests>}}).

  list    print the classes, comma separated, for surefire's -Dtest: the floor file is the one
          list of what the job runs.
  check   read **/target/surefire-reports/TEST-*.xml under --root and exit 1 when a class
          executed (tests minus skipped, its @Nested classes included) fewer than its floor, when
          any test failed or errored, when a report does not parse or when there is no report.
          Skips are allowed: a listed class holds tests for other vendors and for GL 4.3, which
          this host cannot run. A count above a floor passes and says to raise it.

Exit 2: the floor file cannot be read or is not the shape above.
Raise a floor when tests are added; never lower one to make a run pass.
"""
import argparse
import json
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_FLOORS = ".github/gpu-test-floors.json"


def read_floors(path):
    try:
        doc = json.loads(Path(path).read_text())
    except (OSError, ValueError) as e:
        print(f"ERROR: cannot read floor file {path}: {e}", file=sys.stderr)
        return None
    floors = doc.get("classes") if isinstance(doc, dict) else None
    if not isinstance(floors, dict) or not floors:
        print(f"ERROR: {path} must be {{\"classes\": {{class: executed tests}}}} with at least one class",
              file=sys.stderr)
        return None
    if not all(isinstance(v, int) and not isinstance(v, bool) and v >= 1 for v in floors.values()):
        print(f"ERROR: {path}: every floor must be an integer >= 1", file=sys.stderr)
        return None
    return floors


def read_reports(root):
    """-> (report count, {outer class: [executed, skipped]}, failing test names, unparseable reports)"""
    counts, failed, unreadable = {}, [], []
    reports = sorted(Path(root).glob("**/target/surefire-reports/TEST-*.xml"))
    for path in reports:
        try:
            cases = list(ET.parse(path).getroot().iter("testcase"))
        except (ET.ParseError, OSError) as e:
            unreadable.append(f"report {path.name} does not parse: {e}")
            continue
        for case in cases:
            name = case.get("classname") or path.stem[len("TEST-"):]
            row = counts.setdefault(name.split("$", 1)[0], [0, 0])
            row[1 if case.find("skipped") is not None else 0] += 1
            if case.find("failure") is not None or case.find("error") is not None:
                failed.append(f"{name}.{case.get('name')}")
    return len(reports), counts, failed, unreadable


def check(floors, root):
    reports, counts, failed, problems = read_reports(root)
    if reports == 0:
        problems.append(f"no surefire report under {root}: the run verified nothing")
    raise_to = []
    lines = ["## GPU tests", "", "| Class | Executed | Floor | Skipped |", "|---|---|---|---|"]
    for cls in sorted(floors):
        executed, skipped = counts.get(cls, [0, 0])
        floor = floors[cls]
        lines.append(f"| {cls.rsplit('.', 1)[-1]} | {executed} | {floor} | {skipped} |")
        if executed < floor:
            problems.append(f"{cls} executed {executed}, floor {floor}")
        elif executed > floor:
            raise_to.append(f"raise the floor of {cls} from {floor} to {executed}")
    problems += [f"failed: {name}" for name in failed]
    total = sum(counts.get(c, [0, 0])[0] for c in floors)
    head = (f"{total} executed in {len(floors)} listed classes, {reports} report files, "
            f"{len(failed)} failed.")
    lines += ["", ("FAIL: " if problems else "PASS: ") + head]
    lines += [f"- {p}" for p in problems]
    lines += [f"- {r}" for r in raise_to]
    text = "\n".join(lines) + "\n"
    print(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as out:
            out.write(text)
    if problems:
        print(f"::error::GPU tests: {len(problems)} problem(s), see the job summary")
    for r in raise_to:
        print(f"::warning::{r}")
    return 1 if problems else 0


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", choices=("list", "check"))
    ap.add_argument("--floors", default=DEFAULT_FLOORS)
    ap.add_argument("--root", default=".")
    a = ap.parse_args(argv)
    floors = read_floors(a.floors)
    if floors is None:
        return 2
    if a.command == "list":
        print(",".join(sorted(floors)))
        return 0
    return check(floors, a.root)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
