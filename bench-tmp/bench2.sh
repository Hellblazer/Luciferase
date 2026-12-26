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

# run label tree pass
run() {
    log="$root/bench-tmp/$1-$3.log"
    rm -f "${2:?}/lucien/bench.txt"
    (cd "$2" && timeout 1800 ./mvnw test -pl lucien -Dtest=GeometryBenchHarness -Dsurefire.failIfNoSpecifiedTests=false \
        -Dsurefire.rerunFailingTestsCount=0 -DenableAssertions=false -Dbench.label="$1-$3" > "$log" 2>&1) \
        || { echo "$1 pass $3 failed"; tail -30 "$log"; exit 1; }
    cat "$2/lucien/bench.txt"
    rm -f "${2:?}/lucien/bench.txt"
    echo "$1 pass $3 done"
}

[ -e "$root/target/r8wt/pom.xml" ] || git worktree add --detach "$root/target/r8wt" 97d9596d >/dev/null
build main "$root/target/mainwt"
build r8 "$root/target/r8wt"
build after "$root"
for pass in 1 2 3; do
    run main "$root/target/mainwt" $pass
    run r8 "$root/target/r8wt" $pass
    run after "$root" $pass
done

# leave no checkout or harness behind in this copy
rm -f "${root:?}/target/mainwt/$dest/GeometryBenchHarness.java" "${root:?}/target/r8wt/$dest/GeometryBenchHarness.java"
rm -f "${root:?}/$dest/GeometryBenchHarness.java"
for t in mainwt r8wt; do
    rm -f "${root:?}/target/$t/lucien/profile.txt"
    git worktree remove "$root/target/$t" && echo "removed target/$t" || echo "target/$t left"
done
