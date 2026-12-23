#!/usr/bin/env python3
"""Per-class executed and skipped counts for the weekly GPU run (Luciferase-8znoq.71).

The tests that need a GPU skip themselves on a GitHub runner, and they skip the same way on a
self-hosted host that has lost its device: an unset variable, an @EnabledIf probe or a JUnit
assumption, and surefire still reports BUILD SUCCESS. So .github/workflows/weekly-gpu.yml
counts what executed and what skipped, class by class, against .github/gpu-test-floors.json:

  {"about": ...,
   "classes": {"<fully qualified class>": {"executed": <n>, "skipped": <m>}},
   "not_run": {"<fully qualified class>": "<why the job does not run it>"}}

  list    print the classes, comma separated, for surefire's -Dtest: the floor file is the one
          list of what the job runs. maven.yml runs it on every pull request, so a malformed
          entry or a class in both maps fails there and not on the next Saturday.
  check   read **/target/surefire-reports/TEST-*.xml under --root and exit 1 when a class's
          executed (tests minus skipped, its @Nested classes included) or skipped count differs
          from its entry, when any test failed or errored, when a report does not parse or when
          there is no report. A recorded skip is a test for another vendor or for GL 4.3, which
          this host cannot run; one more is a test that stopped running. The job runs on no pull
          request, so the counts are exact in both directions.

Exit 2: the floor file cannot be read or is not the shape above. scripts/check_ci_coverage.py
checks that every GPU-gated test class of render and portal (its check 17 says which gates
it reads) is in "classes" or "not_run".
Change an entry when the tests change; never to make a run pass.
"""
import argparse
import json
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_FLOORS = ".github/gpu-test-floors.json"


def read_floors(path):
    """-> {class: (executed, skipped)}, or None after saying why"""
    def error(message):
        print(f"ERROR: {message}", file=sys.stderr)

    try:
        doc = json.loads(Path(path).read_text())
    except (OSError, ValueError) as e:
        return error(f"cannot read floor file {path}: {e}")
    classes = doc.get("classes") if isinstance(doc, dict) else None
    if not isinstance(classes, dict) or not classes:
        return error(f"{path} must have \"classes\": {{class: counts}} with at least one class")

    def count(entry, key, least):
        v = entry.get(key) if isinstance(entry, dict) else None
        return v if isinstance(v, int) and not isinstance(v, bool) and v >= least else None

    floors = {}
    for cls, entry in classes.items():
        floors[cls] = (count(entry, "executed", 1), count(entry, "skipped", 0))
        if None in floors[cls]:
            return error(f"{path}: {cls} needs {{\"executed\": n, \"skipped\": m}} with integers, "
                         "executed >= 1 and skipped >= 0")
    not_run = doc.get("not_run", {})
    if not isinstance(not_run, dict) or not all(isinstance(v, str) and v.strip() for v in not_run.values()):
        return error(f"{path}: \"not_run\" must map each class to the reason the job does not run it")
    both = sorted(set(classes) & set(not_run))
    if both:
        return error(f"{path}: listed both in \"classes\" and in \"not_run\": {', '.join(both)}")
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
    lines = ["## GPU tests", "", "| Class | Executed | Expected | Skipped | Expected |", "|---|---|---|---|---|"]
    for cls in sorted(floors):
        executed, skipped = counts.get(cls, [0, 0])
        floor, skips = floors[cls]
        lines.append(f"| {cls.rsplit('.', 1)[-1]} | {executed} | {floor} | {skipped} | {skips} |")
        if executed < floor:
            problems.append(f"{cls} executed {executed}, floor {floor}")
        elif executed > floor:
            problems.append(f"{cls} executed {executed}, floor {floor}: raise the floor in the floor file")
        if skipped != skips:
            problems.append(f"{cls} skipped {skipped}, expected {skips}")
    problems += [f"failed: {name}" for name in failed]
    total = sum(counts.get(c, [0, 0])[0] for c in floors)
    head = (f"{total} executed in {len(floors)} listed classes, {reports} report files, "
            f"{len(failed)} failed.")
    lines += ["", ("FAIL: " if problems else "PASS: ") + head]
    lines += [f"- {p}" for p in problems]
    text = "\n".join(lines) + "\n"
    print(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as out:
            out.write(text)
    if problems:
        print(f"::error::GPU tests: {len(problems)} problem(s), see the job summary")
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
