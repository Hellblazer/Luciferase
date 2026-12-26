#!/bin/sh
# Temporary: Prism timings of main and of this tree at three caps, run in turn three times in one job. Not committed.
set -eu
root=${PWD:?}
dest=lucien/src/test/java/com/hellblazer/luciferase/lucien/zbench
[ -e "$root/target/mainwt/pom.xml" ] || git worktree add --detach "$root/target/mainwt" 14acc1b8 >/dev/null

build() {
    tree=$2
    mkdir -p "$tree/$dest"
    cp "$root/bench-tmp/GeometryBenchHarness.java" "$tree/$dest/"
    rm -f "${tree:?}/lucien/bench.txt"
    (cd "$tree" && ./mvnw -q install -DskipTests -pl lucien -am > "$root/bench-tmp/$1-inst.log" 2>&1) \
        || { echo "$1 build failed"; tail -30 "$root/bench-tmp/$1-inst.log"; exit 1; }
}

# run label tree pass [cap property]
run() {
    log="$root/bench-tmp/$1-$3.log"
    (cd "$2" && timeout 1800 ./mvnw test -pl lucien \
        -Dtest='GeometryBenchHarness,StandardCullNarrowFrustumTimingTest' -Dsurefire.failIfNoSpecifiedTests=false \
        -Dsurefire.rerunFailingTestsCount=0 -DenableAssertions=false -Dbench.label="$1-$3" ${4:-} > "$log" 2>&1) \
        || { echo "$1 pass $3 failed"; tail -30 "$log"; exit 1; }
    grep "standard cull narrow" "$log" | sed "s/^/NARROW $1-$3 /"
    (cd "$2" && timeout 900 ./mvnw test -pl lucien \
        -Dtest='DsocConcurrentCullTest,DsocDeferralConcurrencyTest,DsocOcclusionCorrectnessTest' \
        -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0 ${4:-} > "$log.dsoc" 2>&1) \
        || { echo "$1 pass $3 DSOC classes failed"; grep -E "FAIL|ERROR|expected" "$log.dsoc" | head -20; }
    grep -E "Tests run: .*Time elapsed" "$log.dsoc" | sed "s/^/DSOC $1-$3 /"
    cat "$2/lucien/bench.txt"
    rm -f "${2:?}/lucien/bench.txt"
    echo "$1 pass $3 done"
}

build main "$root/target/mainwt"
build after "$root"
for pass in 1 2 3; do
    run main "$root/target/mainwt" $pass
    run after "$root" $pass
done

# leave no checkout or harness behind in this copy
rm -f "${root:?}/target/mainwt/$dest/GeometryBenchHarness.java" "${root:?}/$dest/GeometryBenchHarness.java"
rm -f "${root:?}/target/mainwt/lucien/profile.txt" "${root:?}/lucien/profile.txt"
git worktree remove "$root/target/mainwt" && echo "removed target/mainwt" || { echo "target/mainwt left"; git -C "$root/target/mainwt" status --short | head; }
