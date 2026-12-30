#!/usr/bin/env python3
"""Summarise one test step from its JUnit XML reports and decide red or green.

Used by .github/workflows/weekly-integration.yml (once per test step) and by the ESVT step of
gpu-shader-validation.yml. Red (exit 1) when the
step verified too little (no test executed, any skipped, fewer executed than
MIN_EXECUTED_TESTS, a count other than EXACT_EXECUTED_TESTS where that is set, fewer report files than MIN_REPORT_FILES, a report that does not
parse, a skipped or cancelled step, a failed step whose reports show no failing test),
and red on any test failure while
FAIL_ON_TEST_FAILURE is "true".

Environment: REPORT_GLOB, MIN_EXECUTED_TESTS, MIN_REPORT_FILES (required); STEP_OUTCOME,
REPORT_TITLE, REPORT_LABEL, FAIL_ON_TEST_FAILURE, EXACT_EXECUTED_TESTS, GITHUB_STEP_SUMMARY
(optional).

weekly-javafx.yml uses it too, and sets EXACT_EXECUTED_TESTS.
"""
import glob, os, sys
import xml.etree.ElementTree as ET

outcome = os.environ.get("STEP_OUTCOME", "unknown")
title = os.environ.get("REPORT_TITLE", "Weekly failsafe integration tests")
label = os.environ.get("REPORT_LABEL", "failsafe")
fail_on_test_failure = os.environ.get("FAIL_ON_TEST_FAILURE", "false") == "true"
min_executed = int(os.environ["MIN_EXECUTED_TESTS"])
min_files = int(os.environ["MIN_REPORT_FILES"])
exact = os.environ.get("EXACT_EXECUTED_TESTS")
exact = int(exact) if exact else None
report_glob = os.environ["REPORT_GLOB"]

total = skipped = failed = 0
per_class = {}   # classname -> [tests, failed, skipped, seconds]
bad = []
harness = []     # reasons the harness verified nothing / too little
reports = sorted(glob.glob(report_glob))
for path in reports:
    try:
        root = ET.parse(path).getroot()
        cases = list(root.iter("testcase"))
    except Exception as exc:
        harness.append(f"report {os.path.basename(path)} does not parse: {exc}")
        continue
    for case in cases:
        cls = case.get("classname") or os.path.basename(path)
        row = per_class.setdefault(cls, [0, 0, 0, 0.0])
        total += 1
        row[0] += 1
        try:
            row[3] += float(case.get("time") or 0)
        except ValueError:
            harness.append(f"report {os.path.basename(path)} has a non-numeric time")
        if case.find("skipped") is not None:
            skipped += 1
            row[2] += 1
        for kind in ("failure", "error"):
            node = case.find(kind)
            if node is not None:
                failed += 1
                row[1] += 1
                bad.append((f"{cls}.{case.get('name')}", kind, (node.get("message") or "").strip()[:300]))
executed = total - skipped

if executed == 0:
    harness.append("no test executed")
if skipped > 0:
    harness.append(f"{skipped} test(s) skipped (an environment variable, condition or assumption turned them off)")
if 0 < executed < min_executed:
    harness.append(f"only {executed} executed, floor is {min_executed}")
if exact is not None and executed != exact:
    harness.append(f"{executed} executed, expected exactly {exact} (the census of the tagged tests)")
if len(reports) < min_files:
    harness.append(f"only {len(reports)} report file(s), floor is {min_files}")
if outcome in ("skipped", "cancelled"):
    harness.append(f"{label} step outcome was {outcome}")
if outcome == "failure" and failed == 0:
    harness.append(f"{label} step failed with no failing test in its reports")

red = bool(harness) or (fail_on_test_failure and failed > 0)
lines = [f"## {title}", ""]
if harness:
    lines.append("HARNESS FAILURE (this run verified less than it should): " + "; ".join(harness) + ".")
elif failed > 0 or outcome != "success":
    gate = "gating" if fail_on_test_failure else "non-gating"
    lines.append(f"TEST FAILURES ({gate}): {failed} failed of {executed} executed ({label} step outcome: {outcome}).")
else:
    lines.append(f"PASS: {executed} executed, 0 skipped, 0 failed, {len(reports)} report files.")
if per_class:
    lines += ["", "| Class | Tests | Failed | Skipped | Seconds |", "|---|---|---|---|---|"]
    for cls in sorted(per_class):
        t, f, k, sec = per_class[cls]
        lines.append(f"| {cls.rsplit('.', 1)[-1]} | {t} | {f} | {k} | {sec:.1f} |")
if bad:
    lines += ["", "| Failing test | Kind | Message |", "|---|---|---|"]
    lines += [f"| {n} | {k} | {m.replace('|', '/').replace(chr(10), ' ')} |" for n, k, m in bad]
text = "\n".join(lines) + "\n"
print(text)
summary = os.environ.get("GITHUB_STEP_SUMMARY")
if summary:
    with open(summary, "a") as out:
        out.write(text)
if harness:
    print(f"::error::{label} harness verified too little; see job summary")
elif failed > 0 or outcome != "success":
    print(f"::warning::{label} tests failed; see job summary")
sys.exit(1 if red else 0)
