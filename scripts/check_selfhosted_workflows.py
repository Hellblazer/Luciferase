#!/usr/bin/env python3
"""Guard for workflows that run on the self-hosted runner pool (Luciferase-8znoq.71).

This repository is public. A job on a self-hosted runner executes code on a machine the owner
runs, so a pull request or a push must never be able to start one. For every workflow under
.github/workflows (or --dir) this script finds the jobs whose `runs-on` is not a GitHub-hosted
label (ubuntu-*, macos-*, windows-*) and checks that

  1. the workflow's triggers are only `schedule` and `workflow_dispatch`
     (no pull_request, pull_request_target, push, workflow_run, issue_comment, ...);
  2. the job has an `if:` that compares github.repository with a repository, so a fork's
     scheduled run does nothing;
  3. the job's `permissions` are exactly `contents: read`.

  check_selfhosted_workflows.py [--dir DIR] [--expect-selfhosted N]

--expect-selfhosted N makes it exit 1 when fewer than N self-hosted jobs were found, so a run
that examined nothing (a wrong directory, a parse that lost the jobs) cannot pass.
Exit codes: 0 all checks passed; 1 a rule is broken or too few self-hosted jobs; 2 a workflow
cannot be read.
"""
import argparse
import re
import sys
from pathlib import Path

import yaml

HOSTED = re.compile(r"^(ubuntu|macos|windows)-")
ALLOWED_TRIGGERS = {"schedule", "workflow_dispatch"}


def labels(runs_on):
    if isinstance(runs_on, str):
        return [runs_on]
    if isinstance(runs_on, list):
        return [x for x in runs_on if isinstance(x, str)]
    if isinstance(runs_on, dict):  # runs-on: {group: ..., labels: ...}
        return ["group:" + str(runs_on.get("group", "?"))] + labels(runs_on.get("labels", []))
    return []


def self_hosted(runs_on):
    ls = labels(runs_on)
    if not ls:
        return True  # a runs-on this script cannot read is treated as self-hosted
    for lab in ls:
        if lab == "self-hosted" or lab.startswith("group:"):
            return True
        if "${{" in lab:
            continue  # an expression (a matrix of hosted images) is not judged here
        if not HOSTED.match(lab):
            return True
    return False


def triggers(doc):
    on = doc.get("on", doc.get(True))  # PyYAML reads the key `on` as the boolean True
    if isinstance(on, str):
        return {on}
    if isinstance(on, list):
        return set(on)
    if isinstance(on, dict):
        return set(on)
    return set()


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", default=".github/workflows")
    ap.add_argument("--expect-selfhosted", type=int, default=0)
    a = ap.parse_args(argv)

    files = sorted(Path(a.dir).glob("*.yml")) + sorted(Path(a.dir).glob("*.yaml"))
    problems, examined, jobs_found = [], 0, 0
    for f in files:
        try:
            doc = yaml.safe_load(f.read_text())
        except (OSError, yaml.YAMLError) as e:
            print(f"ERROR: cannot read {f}: {e}", file=sys.stderr)
            return 2
        if not isinstance(doc, dict) or not isinstance(doc.get("jobs"), dict):
            print(f"ERROR: {f} has no jobs mapping", file=sys.stderr)
            return 2
        examined += 1
        for name, job in doc["jobs"].items():
            if not isinstance(job, dict) or not self_hosted(job.get("runs-on")):
                continue
            jobs_found += 1
            bad = triggers(doc) - ALLOWED_TRIGGERS
            if bad or not triggers(doc):
                problems.append(f"{f}: job '{name}' runs on {labels(job.get('runs-on'))}, so the workflow may only be "
                                f"triggered by schedule and workflow_dispatch; it is also triggered by "
                                f"{sorted(bad) or 'nothing readable'}")
            cond = str(job.get("if", ""))
            if not re.search(r"github\.repository\s*==\s*['\"][^'\"]+/[^'\"]+['\"]", cond):
                problems.append(f"{f}: job '{name}' has no `if: github.repository == 'owner/repo'`, so a fork's "
                                "schedule would run it")
            perms = job.get("permissions")
            if perms != {"contents": "read"}:
                problems.append(f"{f}: job '{name}' permissions are {perms!r}, they must be exactly "
                                "{contents: read}")
    for p in problems:
        print("FAIL: " + p)
    if jobs_found < a.expect_selfhosted:
        print(f"FAIL: found {jobs_found} self-hosted job(s) in {examined} workflow(s), expected at least "
              f"{a.expect_selfhosted}")
        problems.append("too few")
    print(f"check-selfhosted-workflows: {examined} workflow(s) examined, {jobs_found} self-hosted job(s), "
          f"{len(problems)} problem(s)")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
