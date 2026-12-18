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
              (.github/test-floors.json: {"modules": {module: executed tests}}).

The figure is EXECUTIONS summed over the jobs, not distinct tests. A class that two
jobs both run counts twice. No class does today (scripts/check_ci_coverage.py fails
on a simulation class matched by two ci-batch profiles); the table still shows how
many classes ran in more than one job and the executions they add ("dup").

  lowered     run in the build-status job of a pull request: compare the floor file with
              the base branch's and, when a floor is lower or removed, require a
              Luciferase-<id> bead in the PR title or description (env PR_TITLE, PR_BODY).

Exit 1: a module is below its floor, has no floor, or a job's summary is missing,
unreadable or empty (non-vacuity: a job that executed nothing must not pass); or a module
is ABOVE its floor on a pull request that changes test sources, a pom.xml or maven.yml.
Exit 2: an input (floor file, needs file, base file, changed-files file) cannot be read
or parsed.

The floors are EXACT: a module's count equals its floor. Below the floor, tests were lost:
always a failure. Above it, tests were added without raising the floor and the unrecorded
headroom would hide a later loss of the same size. That fails only on a pull request whose
--changed list (`git diff --name-status` of the PR) touches */src/test/*, any pom.xml or
.github/workflows/maven.yml, where the PR itself can have moved the count. Elsewhere (a
push to main, which has no --changed list, or a PR that touches none of those) the count
can be above because another PR landed first, so it is a ::warning:: annotation that carries
the module, count, floor and the line to write. To change a floor, edit
.github/test-floors.json in the PR; a PR that lowers a floor must name a bead (`lowered`).

Classes named in the failure output skip what CI is expected not to run. That list is
mirrored here by hand from the root pom.xml surefire configuration and the workflow's
test-other-modules command; EXPECTED_ABSENT below is the one place to update.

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

HELP_BELOW = (
    "Usual causes of a module below its floor: a deleted or renamed test; a test newly tagged "
    "performance (or another excluded group); a test newly skipped in CI (@Disabled, or an "
    "assumption or @EnabledIf/@DisabledIf that evaluates differently on the runner); an "
    "excludedGroups/<excludes> change; a module removed from a CI job's -pl list."
)
HELP_ABOVE = (
    "Added tests: raise the floor. The floors are exact, so a count above the floor on a PR that "
    "changes tests, a pom.xml or maven.yml means the PR added tests without recording them; set the "
    "floor to the executed count. If you added none, rebase: main's floor may have moved."
)
HELP_CHANGE = (
    "To change a floor: edit .github/test-floors.json in the PR. A PR that LOWERS a floor must "
    "name the bead that justifies the loss (Luciferase-<id>) in the PR title or description, and "
    "in the commit message. Never lower a floor to make a run pass."
)
ABOVE_WHY = ("tests were added, a skip no longer applies, or main's floor moved since this branch was "
             "cut; rebase and take the count from this run")
LIST_CAP = 20
TEST_ANNOTATION = re.compile(r"@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")
BEAD = re.compile(r"\bLuciferase-[a-z0-9]{3,}(?:\.[0-9]+)*")

# What CI is expected NOT to run, so that a class like it with no report is not news.
# Mirrors the root pom.xml surefire <excludes>/<excludedGroups> and the test-other-modules
# command in .github/workflows/maven.yml (-Drender.excludedGroups, -Dportal.excludedGroups).
# Update this block when those change.
EXPECTED_ABSENT = {
    # class-level @Tag values excluded in CI: ${test.excluded.groups}, render, portal
    "tags": ("performance", "memory-intensive", "javafx"),
    # surefire <excludes>, matched against the declared class name
    "name_excludes": re.compile(r"Benchmark|PerformanceTest$|PerformanceProfilerTest$"),
    # surefire's default <includes>: a class not matching any is never selected
    "name_includes": re.compile(r"^(?:Test.*|.*Test|.*Tests|.*TestCase)$"),
    # run by maven-failsafe only (simulation pom, Luciferase-8znoq.7)
    "path_excludes": ("/integration/multiprocess/",),
}
# Conditions under which a class that did run reports 0 executed tests.
SELF_SKIP = re.compile(r"@(?:Enabled|Disabled)(?:If|On|For|IfEnvironmentVariable|IfSystemProperty)\w*"
                       r"|\bassume(?:True|False|That|NotNull)\b|\bAssumptions\b|\bAssume\.")
TOP_DECL = re.compile(r"^(?:@\w+(?:\([^)\n]*\))?[ \t]+)*(?:(?:public|final|abstract|sealed|non-sealed|strictfp)\s+)*"
                      r"(class|interface|enum|record)\s+(\w+)", re.M)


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
    """-> ({class key: class name}, {class name: info}) from the test sources of one module.
    The names registered are the file-derived name AND every top-level class the file
    declares (a file may declare a class named differently), plus Outer$Inner for nested
    classes, as the reports name them. info is kept for classes with a test annotation:
    {"path", "absent": reason or None, "selfskip": bool, "keys": [class keys]}."""
    base = Path(src_root) / mod / "src" / "test" / "java"
    names, tests = {}, {}
    tagged, parent = set(), {}    # simple class names with an excluded class-level tag; extends
    if not base.is_dir():
        return names, tests
    for p in sorted(base.rglob("*.java")):
        rel = p.relative_to(base)
        file_fq = ".".join(rel.with_suffix("").parts)
        try:
            text = p.read_text(errors="replace")
        except OSError:
            continue
        pm = re.search(r"^package\s+([\w.]+)\s*;", text, re.M)
        pkg = pm.group(1) if pm else ".".join(rel.parts[:-1])
        decls = list(TOP_DECL.finditer(text))
        declared = [(f"{pkg}.{m.group(2)}" if pkg else m.group(2)) for m in decls]
        inner_names = re.findall(r"\bclass\s+(\w+)", text)
        for fq in [file_fq] + declared:
            names.setdefault(class_key(fq), fq)
            for inner in inner_names:
                names.setdefault(class_key(f"{fq}${inner}"), f"{fq}${inner}")
        header = ""
        if decls:
            head_start = max(text.rfind("\n}\n", 0, decls[0].start()), 0)
            header = text[head_start:decls[0].end()]
            simple = decls[0].group(2)
            if any(re.search(r'@Tag\(\s*"%s"\s*\)' % re.escape(t), header) for t in EXPECTED_ABSENT["tags"]):
                tagged.add(simple)
            em = re.match(r"\s*(?:<[^>]*>\s*)?extends\s+(\w+)", text[decls[0].end():decls[0].end() + 200])
            if em:
                parent[simple] = em.group(1)
        if not TEST_ANNOTATION.search(text):
            continue
        main = declared[0] if declared else file_fq
        stem = main.rsplit(".", 1)[-1]
        absent = None
        if any(x in "/" + rel.as_posix() for x in EXPECTED_ABSENT["path_excludes"]):
            absent = "failsafe-only"
        elif EXPECTED_ABSENT["name_excludes"].search(stem):
            absent = "excluded by name"
        elif not EXPECTED_ABSENT["name_includes"].match(stem):
            absent = "name not selected by surefire"
        elif decls and re.search(r"\babstract\b", text[decls[0].start():decls[0].end()]):
            absent = "abstract"
        elif re.search(r"@Disabled\b", header):
            absent = "@Disabled"
        elif any(re.search(r'@Tag\(\s*"%s"\s*\)' % re.escape(t), header) for t in EXPECTED_ABSENT["tags"]):
            absent = "excluded tag"
        tests[main] = {"path": f"{mod}/src/test/java/{rel.as_posix()}", "absent": absent,
                       "selfskip": bool(SELF_SKIP.search(text)),
                       "keys": [class_key(main), class_key(file_fq)]}
    for c, i in tests.items():      # a tag inherited from a base class in this module
        up, depth = parent.get(c.rsplit(".", 1)[-1]), 0
        while i["absent"] is None and up and depth < 6:
            if up in tagged:
                i["absent"] = "excluded tag (inherited)"
            up, depth = parent.get(up), depth + 1
    return names, tests


def read_changed(path):
    """-> {"removed": [paths], "touched": {paths}, "strict": bool} from `git diff --name-status`
    lines, or None on error. removed = deleted or renamed away; touched = paths now present
    and changed; strict = the change touches */src/test/*, a pom.xml or maven.yml."""
    out = {"removed": [], "touched": set(), "strict": False}
    if not path:
        return out
    try:
        text = Path(path).read_text()
    except OSError as e:
        print(f"ERROR: cannot read changed-files file {path}: {e}", file=sys.stderr)
        return None
    for line in text.splitlines():
        f = line.split("\t")
        if len(f) < 2:
            continue
        if f[0][:1] in ("D", "R"):
            out["removed"].append(f[1])
        out["touched"].add(f[-1])
        for q in f[1:]:
            if "/src/test/" in q or q.rsplit("/", 1)[-1] == "pom.xml" or q == ".github/workflows/maven.yml":
                out["strict"] = True
    return out


def listed(heading, items, ordered=False):
    items = list(items) if ordered else sorted(items)
    shown = ", ".join(items[:LIST_CAP]) + (f", ... and {len(items) - LIST_CAP} more" if len(items) > LIST_CAP else "")
    return f"  {heading} ({len(items)}): {shown}"


def cmd_check(a):
    floors = read_floors(a.floors, "floor file")
    needs = load_json(a.needs, "needs file")
    changed = read_changed(a.changed)
    if floors is None or needs is None or changed is None:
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

    rows, below, warnings = [], [], []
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
            msg = (f"module '{mod}' executed {ex} tests, floor is {fl}: change \"{mod}\": {fl} to "
                   f"\"{mod}\": {ex} in {a.floors} ({ABOVE_WHY})")
            (below if changed["strict"] else warnings).append(msg)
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
    for mod in set(totals) | set(seen) | set(floors):
        names[mod], tests[mod] = scan_sources(a.src_root, mod)
    for mod, ex, sk, fl, hr, dp, st in rows:
        if st != "BELOW":
            continue
        ran = seen.get(mod, {})
        info = tests.get(mod, {})
        gone, hidden = [], {}
        for c, i in info.items():
            if any(k in ran for k in i["keys"]):
                continue
            if i["absent"]:
                hidden[i["absent"]] = hidden.get(i["absent"], 0) + 1
            else:
                gone.append(c)
        zero = []
        for k, (jobs, n) in ran.items():
            if n != 0:
                continue
            c = names[mod].get(k, "#" + k)
            i = info.get(c)
            if i and (i["absent"] or i["selfskip"]):
                hidden["skips itself by condition"] = hidden.get("skips itself by condition", 0) + 1
            else:
                zero.append(c)
        first = {c for c in info if info[c]["path"] in changed["touched"]}
        gone = [c + " [changed]" if c in first else c for c in sorted(gone, key=lambda c: (c not in first, c))]
        dropped = [r for r in changed["removed"] if mod != "." and r.startswith(mod + "/src/test/")]
        print(f"module '{mod}' is below its floor: where the tests may have gone")
        if mod not in totals:
            print(f"  no report at all for this module in any job: all {len(info)} of its test classes "
                  "have no report" + ("" if info else f" (no test sources under {a.src_root}/{mod}/src/test/java)"))
        if gone:
            print(listed("test classes in the source tree with no report in any job", gone, ordered=True))
        if zero:
            print(listed("test classes whose reports executed 0 tests", zero))
        if hidden:
            print(f"  left out as not expected to run in CI ({sum(hidden.values())}): "
                  + ", ".join(f"{n} {why}" for why, n in sorted(hidden.items())))
        if dropped:
            print(listed("test sources removed or renamed by this change", dropped))
        if not (gone or zero or dropped) and mod in totals:
            print("  no test class is missing from the reports; compare the per-class counts below "
                  "with the last green main run")
    print("::group::per-class executed tests: module, class, executed (a lost class shows as a diff "
          "against the same group in the last green main run)")
    for mod in sorted(seen):
        for name, ex, jobs in sorted((names[mod].get(k, "#" + k), c[1], c[0]) for k, c in seen[mod].items()):
            print(f"{mod.ljust(w)}  {name}  {ex}" + (f"  [{jobs} jobs]" if jobs > 1 else ""))
    print("::endgroup::")
    for w_ in warnings:
        print("::warning::" + w_)
    if failures:
        for f in failures:
            print("FAIL:", f)
        print(f"check-test-floors: {len(failures)} problem(s)")
        if any(r[6] == "BELOW" for r in rows):
            print(HELP_BELOW)
        if any(r[6] == "ABOVE" for r in rows) and changed["strict"]:
            print(HELP_ABOVE)
        print(HELP_CHANGE)
        return 1
    print("check-test-floors: OK" + (f" ({len(warnings)} warning(s))" if warnings else ""))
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
