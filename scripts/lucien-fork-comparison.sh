#!/usr/bin/env bash
# Compare surefire fork counts on the lucien module (Luciferase-aubon): runs the module's tests at
# each count in FORK_COUNTS (default "15 6 4"), one after the other, and writes one line per count
# to forkcmp/summary.txt: wall seconds, the module time of the Reactor Summary, the summed class
# time and the longest class, with the load average at the start of the run. Logs are
# forkcmp/lucien-<n>.log; the surefire XML of each run is kept in forkcmp/reports-<n>/.
#
# Run it from the repository root on a quiet host, through the lab wrapper, for example
#   lab-remote --host hellmini -c lab-mac-m --fetch forkcmp -- bash scripts/lucien-fork-comparison.sh
# `-am` builds the upstream modules from this worktree, so no installed snapshot is used.
# Exit 0 when every count ran; 1 when a count had a build failure (the line says so).
set -u
cd "$(dirname "$0")/.." || exit 2
counts="${FORK_COUNTS:-15 6 4}"
out=forkcmp
rm -rf "$out"
mkdir -p "$out"
status=0
for n in $counts; do
    load="$(sysctl -n vm.loadavg 2>/dev/null || uptime)"
    start="$(date +%s)"
    ./mvnw -B -pl lucien -am test -Dtest.forks="$n" -Dsurefire.rerunFailingTestsCount=0 \
        > "$out/lucien-$n.log" 2>&1
    rc=$?
    end="$(date +%s)"
    mkdir -p "$out/reports-$n"
    cp lucien/target/surefire-reports/TEST-*.xml "$out/reports-$n/" 2>/dev/null || true
    python3 -I - "$n" "$rc" "$((end - start))" "$load" "$out/lucien-$n.log" "$out/reports-$n" >> "$out/summary.txt" <<'PY'
import glob, re, sys
import xml.etree.ElementTree as ET
n, rc, wall, load, log, reports = sys.argv[1:7]
total, classes, longest, unreadable = 0.0, 0, (0.0, "none"), 0
for f in glob.glob(reports + "/TEST-*.xml"):
    try:
        suite = ET.parse(f).getroot()
        secs = float(suite.get("time", "0").replace(",", ""))
    except (ET.ParseError, OSError, ValueError):
        unreadable += 1
        continue
    name = suite.get("name", "?")
    if ".lucien.distributed." in name or ".lucien." not in name:
        continue
    total += secs
    classes += 1
    if secs > longest[0]:
        longest = (secs, name.rsplit(".", 1)[-1])
text = open(log, errors="replace").read()
m = re.search(r"Lucien - Asset Stewardship[ .]+\w+ \[\s*([^\]]+?)\s*\]", text)
print(f"forks={n} mvn_exit={rc} wall={wall}s lucien_reactor={m.group(1) if m else 'n/a'} "
      f"summed_class_time={total:.0f}s classes={classes} longest={longest[1]}:{longest[0]:.0f}s "
      f"unreadable={unreadable} load_at_start={load}")
PY
    if [ "$rc" -ne 0 ]; then status=1; fi
done
cat "$out/summary.txt"
exit "$status"
