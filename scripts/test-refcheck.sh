#!/usr/bin/env bash
# Fixture tests for scripts/refcheck.sh (Luciferase-8znoq.26).
# Builds one small git tree under a temp dir (git init + add, no commit needed,
# because git grep reads tracked files) and checks the row, exit code and output
# of each case. Expected counts come from the fixture, never from the real tree.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOL="$HERE/refcheck.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
pass=0; bad=0

ok()   { echo "ok - $1"; pass=$((pass + 1)); }
fail() { echo "not ok - $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; bad=$((bad + 1)); }

# put PATH CONTENT : write a file under the fixture root, creating directories.
put() { mkdir -p "$(dirname "$R/$1")"; printf '%s\n' "$2" > "$R/$1"; }

R="$TMP/repo"; mkdir -p "$R"
git -C "$R" init -q . 2>/dev/null || { echo "git init failed"; exit 3; }

M=mod/src/main/java/a/b
T=mod/src/test/java/a/b

# Live: used from main by User, from a nested file by name.
put $M/Live.java        'package a.b; public class Live { }'
put $M/User.java        'package a.b; class User { Live l = new Live(); String c = "conf/app.properties"; String o = "odd[1]+.txt"; }'
# Word boundary: Tet is a name inside TetTest only; Tetree and TetKey must not match.
put $M/Tet.java         'package a.b; public class Tet { }'
put $M/Tetree.java      'package a.b; public class Tetree { Tetree self; TetKey k; }'
put $T/TetTest.java     'package a.b; class TetTest { Tet t = new Tet(); }'
# Own file and own test excluded; FooTests, FooIT and TestFoo are not.
put $M/Dead.java        'package a.b; public class Dead { }'
put $T/DeadTest.java    'package a.b; class DeadTest { Dead d = new Dead(); }'
put $M/Pair.java        'package a.b; public class Pair { }'
put $T/PairTest.java    'package a.b; class PairTest { Pair p; }'
put $T/PairTests.java   'package a.b; class PairTests { Pair p; }'
put $T/PairIT.java      'package a.b; class PairIT { Pair p; }'
put $T/TestPair.java    'package a.b; class TestPair { Pair p; }'
# Test-only: main class used by a test helper only.
put $M/OnlyTested.java  'package a.b; public class OnlyTested { }'
put $T/Helper.java      'package a.b; class Helper { OnlyTested o; }'
# Fully qualified name in a string in another file (a service file and a Java string).
put $M/Reflected.java   'package a.b; public class Reflected { }'
put mod/src/main/resources/META-INF/services/x.Spi 'a.b.Reflected'
put $M/Loader.java      'package a.b; class Loader { String n = "a.b.Strung"; }'
put $M/Strung.java      'package a.b; public class Strung { }'
# Non-Java reference by simple name in an xml file.
put $M/Xmlish.java      'package a.b; public class Xmlish { }'
put mod/src/main/resources/beans.xml '<bean class="Xmlish"/>'
# Markdown mention: counted, never blocking.
put $M/Documented.java  'package a.b; public class Documented { }'
put docs/guide.md       'See Documented and a.b.Documented for details.'
put docs/other.md       'Documented again.'
# Default package: no FQN.
put mod/src/main/java/Bare.java 'public class Bare { }'
# Resources: referenced, unreferenced, with regex and glob metacharacters.
put mod/src/main/resources/conf/app.properties 'k=v'
put mod/src/main/resources/conf/lonely.properties 'k=v'
put 'mod/src/main/resources/odd[1]+.txt' 'x'
put mod/src/test/resources/fixture.json '{}'
put docs/res.md         'conf/lonely.properties is described here.'
# Ambiguous simple name.
put m1/src/main/java/x/Dup.java 'package x; public class Dup { }'
put m2/src/main/java/y/Dup.java 'package y; public class Dup { }'
# A name that only exists inside a file, never as a file of its own.
put mod/src/main/java/a/b/Inner.java 'package a.b; class Inner { class Hidden { } }'

# Binary file containing a class name (NUL byte), a formatted resource name, an FQN
# prefix collision, CRLF source, spaces in a path, integration-test sources.
put $M/Binned.java      'package a.b; public class Binned { }'
printf 'abc\0 Binned xyz\n' > "$R/mod/src/main/resources/blob.bin"
put $M/Tuner.java       'package a.b; class Tuner { String f(String v) { return String.format("/tuning/%s-profile.json", v); } }'
put mod/src/main/resources/tuning/amd-profile.json '{}'
put $M/Prefixed.java    'package a.b; public class Prefixed { }'
put $M/Longer.java      'package a.b; class Longer { String s = "a.b.PrefixedMore"; }'
printf 'package a.b;\r\npublic class Crlf { }\r\n' > "$R/$M/Crlf.java"
printf 'package a.b;\r\nclass CrlfUser { Crlf c; }\r\n' > "$R/$M/CrlfUser.java"
put 'mod/src/main/resources/sp ace/my file.txt' 'x'
put $M/SpUser.java      'package a.b; class SpUser { String s = "sp ace/my file.txt"; }'
put $M/Integrated.java  'package a.b; public class Integrated { }'
put mod/src/integration-test/java/a/b/ItCase.java 'package a.b; class ItCase { Integrated i; }'
# Reference outside the module of the subject; same-named test in another module.
put $M/Remote.java      'package a.b; public class Remote { }'
put other/src/main/java/Z.java 'class Z { a.b.Remote r; }'
put $M/Modal.java       'package a.b; public class Modal { }'
put $T/ModalTest.java   'package a.b; class ModalTest { Modal m; }'
put other/src/test/java/a/b/ModalTest.java 'package a.b; class ModalTest { Modal m; }'
# Present at the first commit, removed afterwards (--at).
put $M/Gone.java        'package a.b; public class Gone { }'
put $M/GoneUser.java    'package a.b; class GoneUser { Gone g; }'
# A resource named only by a test; a class in a directory whose name holds a colon (it mentions
# its own name); a markdown file that exists only at the first commit.
put mod/src/test/resources/only-test.json '{}'
put $T/OnlyTestUser.java 'package a.b; class OnlyTestUser { String s = "only-test.json"; }'
put mod/src/main/java/q:r/Colo.java 'package q.r; public class Colo { }'
put docs/old-note.md    'Gone was documented here.'
# Unreadable file, added last and used only by the final case.
put mod/src/main/resources/secret.txt 'Secrety'

git -C "$R" add -A >/dev/null 2>&1
git -C "$R" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q -m fixture >/dev/null 2>&1 || { echo "fixture commit failed"; exit 3; }
C1="$(git -C "$R" rev-parse HEAD)"; C1S="$(git -C "$R" rev-parse --short HEAD)"
before="$(git -C "$R" status --porcelain)"

# row_of SUBJECT_ARGS... : the data columns of the one row, "main test nonjava fqn docs verdict".
# Sets OUT, ERR and RC.
run() {
  OUT="$(cd "${CWD:-$R}" && bash "$TOOL" "$@" 2>"$TMP/err")"; RC=$?
  ERR="$(cat "$TMP/err")"
}
cols() {  # cols : the six data columns of the first table row in OUT
  printf '%s\n' "$OUT" | awk -F'|' '$2 !~ /subject|---/ && NF > 8 { for (i = 4; i <= 9; i++) { gsub(/^ +| +$/, "", $i); printf "%s%s", $i, (i < 9 ? " " : "\n") } exit }'
}

# expect_row NAME WANT_COLS ARGS... : exit 0 and exactly the wanted columns.
expect_row() {
  local name="$1" want="$2"; shift 2
  run "$@"
  local got; got="$(cols)"
  if [ "$RC" = 0 ] && [[ "$got" == $want ]]; then ok "$name"; else
    fail "$name" "exit $RC, columns '$got', wanted 0 / '$want'" "$OUT" "$ERR"; fi
}

# ---- class rows ------------------------------------------------------------
# live class: User.java uses it twice on one line -> one hit line, main 1.
expect_row "a live class reports main hits"                    "1 0 0 0 0 text-refs" Live
expect_row "a path subject gives the same row as the simple name" "1 0 0 0 0 text-refs" "$M/Live.java"
expect_row "word boundary: Tet does not match Tetree or TetKey" "0 0 0 0 0 no-text-refs" Tet
expect_row "own file and own test class are excluded"           "0 0 0 0 0 no-text-refs" Dead
expect_row "FooTests, FooIT and TestFoo are not own tests"      "0 3 0 0 0 test-text-refs" Pair
expect_row "a class used only by a test helper is test-text-refs"    "0 1 0 0 0 test-text-refs" OnlyTested
expect_row "an FQN in a service file counts as non-Java and FQN" "0 0 1 1 0 text-refs" Reflected
expect_row "an FQN in a Java string counts as a main ref and FQN" "1 0 0 1 0 text-refs" Strung
expect_row "a non-Java reference by simple name is counted"     "0 0 1 0 0 text-refs" Xmlish
expect_row "markdown mentions are counted and do not block"     "0 0 0 0 2 no-text-refs (docs: 2)" Documented
expect_row "a class in the default package has no FQN column"   "0 0 0 - 0 no-text-refs" Bare

# ---- absent and malformed subjects ----------------------------------------
run NoSuchClass
if [ "$RC" = 2 ] && [ -z "$OUT" ]; then ok "a name absent from the tree exits 2 and prints nothing on stdout"; else fail "absent name" "exit $RC" "$OUT"; fi
case "$ERR" in *NoSuchClass*) ok "the absent name is reported on stderr";; *) fail "stderr names the absent subject" "$ERR";; esac
run Hidden
if [ "$RC" = 2 ] && [ -z "$OUT" ]; then ok "a nested class with no file of its own is not found"; else fail "nested class" "exit $RC" "$OUT"; fi
run 'T.t'
if [ "$RC" = 2 ] && [ -z "$OUT" ]; then ok "regex metacharacters in the subject are literal (T.t does not match Tet)"; else fail "metachar subject" "exit $RC" "$OUT"; fi
run "$M/Missing.java"
if [ "$RC" = 2 ]; then ok "a path that does not exist exits 2"; else fail "missing path" "exit $RC"; fi
run mod/src
if [ "$RC" = 2 ]; then ok "a directory is not a subject"; else fail "directory" "exit $RC"; fi
printf 'x' > "$R/untracked.txt"
run untracked.txt
if [ "$RC" = 2 ]; then ok "an untracked file does not exist in the tree"; else fail "untracked" "exit $RC"; fi
rm -f "$R/untracked.txt"

run
if [ "$RC" = 1 ]; then ok "no subject is a usage error (exit 1)"; else fail "no subject" "exit $RC"; fi
run --bogus Live
if [ "$RC" = 1 ]; then ok "an unknown option is a usage error (exit 1)"; else fail "unknown option" "exit $RC"; fi
run --help
if [ "$RC" = 0 ] && printf '%s\n' "$OUT" | grep -q 'symbol-aware' && printf '%s\n' "$OUT" | grep -q 'FooTests' && printf '%s\n' "$OUT" | grep -q 'directory listing: not checked'; then
  ok "--help prints the usage, the own-test rule and the symbol-aware warning"; else fail "--help" "exit $RC" "$OUT"; fi

# ---- resources --------------------------------------------------------------
expect_row "a referenced resource reports its main hit"        "1 0 0 - 0 text-refs" mod/src/main/resources/conf/app.properties
expect_row "an unreferenced resource is not-checked, with the docs count in the cell"  "0 0 0 - 1 not-checked*"   mod/src/main/resources/conf/lonely.properties
expect_row "resource names with regex and glob characters are literal" "1 0 0 - 0 text-refs" 'mod/src/main/resources/odd[1]+.txt'
expect_row "a test resource nobody names is not-checked"          "0 0 0 - 0 not-checked*"   mod/src/test/resources/fixture.json
run mod/src/main/resources/conf/lonely.properties
case "$OUT" in *'directory listing: not checked'*) ok "resource rows say the directory listing was not checked";; *) fail "directory listing note" "$OUT";; esac
run Live
case "$OUT" in *'directory listing'*) fail "a class row carries no directory-listing note" "$OUT";; *) ok "a class row carries no directory-listing note";; esac

# ---- ambiguity --------------------------------------------------------------
run Dup
rows="$(printf '%s\n' "$OUT" | grep -c '^| Dup ')"
if [ "$RC" = 3 ] && [ "$rows" = 2 ]; then ok "an ambiguous simple name prints one row per file and exits 3"; else fail "ambiguous" "exit $RC, rows $rows" "$OUT"; fi
case "$ERR" in *m1/src/main/java/x/Dup.java*m2/src/main/java/y/Dup.java*|*m2/src/main/java/y/Dup.java*m1/src/main/java/x/Dup.java*) ok "the ambiguity message lists both files";; *) fail "ambiguity message" "$ERR";; esac
run --all Dup
rows="$(printf '%s\n' "$OUT" | grep -c '^| Dup ')"
if [ "$RC" = 0 ] && [ "$rows" = 2 ]; then ok "--all prints every match and exits 0"; else fail "--all" "exit $RC, rows $rows" "$OUT"; fi
run "m1/src/main/java/x/Dup.java"
rows="$(printf '%s\n' "$OUT" | grep -c '^| Dup ')"
if [ "$RC" = 0 ] && [ "$rows" = 1 ]; then ok "a path disambiguates"; else fail "path disambiguates" "exit $RC, rows $rows" "$OUT"; fi

# ---- output modes -----------------------------------------------------------
run --header
hdr="$(printf '%s\n' "$OUT" | grep '^| subject ')"
[ "$hdr" = '| subject | path | main refs | test refs | non-Java refs | FQN refs | doc mentions | verdict |' ] && ok "--header alone prints the header row and exits 0 (rc $RC)" || fail "--header" "$OUT"
[ "$RC" = 0 ] && [ "$(printf '%s\n' "$OUT" | grep -c .)" = 3 ] && ok "--header alone prints the note, the header and the separator only" || fail "--header lines" "$OUT"
case "$OUT" in *'symbol-aware search and a green build are still required'*"Searched: working tree (HEAD $C1S); working tree clean."*) ok "--header note: symbol-aware step, build, HEAD and clean tree";; *) fail "--header note" "$OUT";; esac
run --header Live
if [ "$(printf '%s\n' "$OUT" | grep -c '^| subject ')" = 1 ] && printf '%s\n' "$OUT" | grep -q '^| Live | mod/src/main/java/a/b/Live.java | 1 | 0 | 0 | 0 | 0 | text-refs |$'; then
  ok "--header with a subject prints header, separator and the row"; else fail "--header + row" "$OUT"; fi
run Live Dead
if [ "$RC" = 0 ] && [ "$(printf '%s\n' "$OUT" | grep -c '^| \(Live\|Dead\) ')" = 2 ]; then ok "several subjects give several rows"; else fail "several subjects" "exit $RC" "$OUT"; fi
run Live NoSuchClass
if [ "$RC" = 2 ] && printf '%s\n' "$OUT" | grep -q '^| Live '; then ok "a missing subject among found ones still prints the found rows and exits 2"; else fail "mixed subjects" "exit $RC" "$OUT"; fi

run --verbose Live
if printf '%s\n' "$OUT" | grep -q 'main .*mod/src/main/java/a/b/User.java:1'; then ok "--verbose lists the hit locations"; else fail "--verbose" "$OUT"; fi
run --verbose Documented
if printf '%s\n' "$OUT" | grep -q 'doc .*docs/guide.md' && printf '%s\n' "$OUT" | grep -q 'doc .*docs/other.md'; then ok "--verbose lists the markdown files"; else fail "--verbose docs" "$OUT"; fi
run --verbose Reflected
if printf '%s\n' "$OUT" | grep -q 'fqn .*x.Spi'; then ok "--verbose lists FQN hits"; else fail "--verbose fqn" "$OUT"; fi

# ---- environment ------------------------------------------------------------
CWD="$R/mod/src/main/java/a/b" expect_row "works from a subdirectory (name)" "1 0 0 0 0 text-refs" Live
CWD="$R/mod/src/main/java/a/b" expect_row "works from a subdirectory (cwd-relative path)" "1 0 0 0 0 text-refs" ./Live.java
CWD="$R/mod/src/main/java/a/b" expect_row "works from a subdirectory (root-relative path)" "1 0 0 0 0 text-refs" "$M/Live.java"
OUT="$(cd "$TMP" && bash "$TOOL" Live 2>&1)"; RC=$?
if [ "$RC" = 4 ]; then ok "outside a git work tree exits 4"; else fail "outside repo" "exit $RC" "$OUT"; fi


# ---- blocker 1: binary files -----------------------------------------------------
expect_row "a tracked binary file that contains the name counts as a non-Java ref" "0 0 1 0 0 text-refs" Binned

# ---- blocker 2b: a colour setting must not corrupt the parsed paths -------------------
git -C "$R" config color.grep always; git -C "$R" config color.ui always
expect_row "color.grep=always does not change the counts" "1 0 0 0 0 text-refs" Live
git -C "$R" config --unset color.grep; git -C "$R" config --unset color.ui

# ---- a resource that only a test names, and a path with a colon ----------------------------------
expect_row "a resource named only by a test is test-text-refs and carries the run-time-name caveat" "0 1 0 - 0 test-text-refs (no literal hit in main code; names built at run time are invisible)" mod/src/test/resources/only-test.json
expect_row "a class in a directory whose name holds a colon is not its own reference" "0 0 0 0 0 no-text-refs" mod/src/main/java/q:r/Colo.java
expect_row "a colon in a path does not change a plain row" "1 0 0 0 0 text-refs" Live

# ---- blocker 3: resources named at run time ---------------------------------------
expect_row "a resource loaded by a formatted name is not-checked, never no-refs" "0 0 0 - 0 not-checked*" mod/src/main/resources/tuning/amd-profile.json
case "$OUT" in *'names built at run time are invisible'*) ok "the not-checked reason is inside the row";; *) fail "not-checked reason in the row" "$OUT";; esac

# ---- verdict cell ----------------------------------------------------------------
expect_row "docs mentions show in the verdict cell" "0 0 0 0 2 no-text-refs (docs: 2)" Documented
expect_row "FQN hit without a test ref is text-refs (a.b.Prefixed matches a.b.PrefixedMore)" "0 0 0 1 0 text-refs" Prefixed
expect_row "CRLF sources: package parsed, reference found"  "1 0 0 0 0 text-refs" Crlf
expect_row "a path with spaces, a resource named with spaces" "1 0 0 - 0 text-refs" 'mod/src/main/resources/sp ace/my file.txt'
expect_row "src/integration-test/ Java files count as main"  "1 0 0 0 0 text-refs" Integrated

# ---- blocker 5: unsupported subjects ----------------------------------------------
for bad_subject in now Outer.Inner 'Foo#bar' 'foo()' 'Foo::bar'; do
  run "$bad_subject"
  if [ "$RC" = 1 ] && [ -z "$OUT" ] && printf '%s\n' "$ERR" | grep -q 'not supported'; then ok "unsupported subject '$bad_subject' is rejected with a message (exit 1)"; else fail "unsupported $bad_subject" "exit $RC" "$ERR"; fi
done
run Live now
if [ "$RC" = 1 ] && [ -z "$OUT" ]; then ok "a rejected subject stops the run before any row is printed"; else fail "rejection prints no rows" "exit $RC" "$OUT"; fi

# ---- blocker 8: own test is per module ------------------------------------------
expect_row "a same-named test in another module is a reference, the own one is not" "0 1 0 0 0 test-text-refs" Modal

# ---- item 9: references outside the cwd subtree ---------------------------------------
CWD="$R/mod/src/main/java/a/b" expect_row "a reference outside the cwd subtree is found from a subdirectory" "1 0 0 1 0 text-refs" Remote
CWD="$R/mod/src/main/java/a/b" expect_row "the same from a path argument" "1 0 0 1 0 text-refs" ./Remote.java

# ---- verbose: excluded paths and markdown hits with line numbers -----------------------
run --verbose Dead
if printf '%s\n' "$OUT" | grep -q "own-file .*$M/Dead.java" && printf '%s\n' "$OUT" | grep -q "own-test .*$T/DeadTest.java"; then ok "--verbose lists the excluded own file and own test"; else fail "verbose own paths" "$OUT"; fi
run --verbose Modal
if printf '%s\n' "$OUT" | grep -q "own-test .*$T/ModalTest.java" && ! printf '%s\n' "$OUT" | grep -q 'own-test .*other/'; then ok "--verbose lists only the same-module own test"; else fail "verbose own test per module" "$OUT"; fi
run --verbose Documented
if printf '%s\n' "$OUT" | grep -q 'doc .*docs/guide.md:1:' && printf '%s\n' "$OUT" | grep -q 'doc .*docs/other.md:1:'; then ok "--verbose prints markdown hits with line numbers"; else fail "verbose md lines" "$OUT"; fi

# ---- the working tree stays untouched so far -------------------------------------------
after="$(git -C "$R" status --porcelain)"
if [ "$before" = "$after" ]; then ok "the tree is unchanged after all runs"; else fail "tree changed" "$before" "$after"; fi

# ---- --at REV ------------------------------------------------------------------------
git -C "$R" rm -q -f "$M/Gone.java" "$M/GoneUser.java"
put $M/Newer.java 'package a.b; public class Newer { }'; git -C "$R" add "$M/Newer.java"
run Gone
if [ "$RC" = 2 ]; then ok "a class removed from the working tree exits 2"; else fail "Gone in the working tree" "exit $RC" "$OUT"; fi
git -C "$R" rm -q -f docs/old-note.md
expect_row "--at finds the class at the earlier commit with its references" "1 0 0 0 1 text-refs (docs: 1)" --at "$C1" Gone
expect_row "--at accepts a symbolic revision and a path subject" "1 0 0 0 1 text-refs (docs: 1)" --at HEAD "$M/Gone.java"
expect_row "--at: a markdown file that exists only at the revision is counted (and not in the working tree)" "1 0 0 0 1 text-refs (docs: 1)" --at "$C1" Gone
expect_row "--at: a tracked binary file that contains the name counts as a non-Java ref" "0 0 1 0 0 text-refs" --at "$C1" Binned
run --at HEAD Newer
if [ "$RC" = 2 ] && [ -z "$OUT" ] && printf '%s\n' "$ERR" | grep -q 'at HEAD'; then ok "--at: a subject that does not exist at the revision exits 2"; else fail "--at missing subject" "exit $RC" "$OUT $ERR"; fi
run --at no-such-rev Live
if [ "$RC" = 1 ]; then ok "--at with an unknown revision is a usage error"; else fail "--at unknown rev" "exit $RC"; fi
run --header --at "$C1"
case "$OUT" in *"Searched: commit $C1S; working tree dirty."*) ok "--header --at prints the short commit id and the dirty state";; *) fail "--at header" "$OUT";; esac
run --at "$C1" Documented
if printf '%s\n' "$OUT" | grep -q 'no-text-refs (docs: 2)'; then ok "--at counts markdown at the revision"; else fail "--at docs" "$OUT"; fi
run --at "$C1" --verbose Live
if printf '%s\n' "$OUT" | grep -q 'main .*mod/src/main/java/a/b/User.java:1:'; then ok "--at --verbose strips the revision from hit paths"; else fail "--at verbose" "$OUT"; fi
git -C "$R" reset -q --hard HEAD >/dev/null 2>&1

# ---- blocker 2: git errors are not zero counts -----------------------------------------
if [ "$(id -u)" = 0 ]; then
  echo "skip - unreadable file case (running as root)"
else
  chmod 000 "$R/mod/src/main/resources/secret.txt"
  run Live
  chmod 644 "$R/mod/src/main/resources/secret.txt"
  if [ "$RC" = 4 ] && [ -z "$OUT" ] && printf '%s\n' "$ERR" | grep -q 'git grep failed' && ! printf '%s\n' "$ERR" | grep -q 'git grep failed (exit [01])'; then ok "an unreadable tracked file is exit 4 with the git message (not '(exit 0)'), not a zero count"; else fail "unreadable file" "exit $RC" "$OUT" "$ERR"; fi
  run Live
  if [ "$RC" = 0 ]; then ok "readable again, the same query succeeds"; else fail "readable again" "exit $RC" "$ERR"; fi
fi

# ---- a sparse checkout is refused (exit 4) unless --at names a commit --------------------------------
SP="$TMP/sparse"; mkdir -p "$SP"; git -C "$SP" init -q . 2>/dev/null
printf 'public class Kept { }\n' > "$SP/Kept.java"; printf 'class Away { Kept k; }\n' > "$SP/Away.java"
git -C "$SP" add Kept.java Away.java; git -C "$SP" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q -m s
git -C "$SP" update-index --skip-worktree Away.java; rm -f "$SP/Away.java"
OUT="$(cd "$SP" && bash "$TOOL" Kept 2>"$TMP/err")"; RC=$?; ERR="$(cat "$TMP/err")"
if [ "$RC" = 4 ] && [ -z "$OUT" ] && printf '%s\n' "$ERR" | grep -q 'sparse checkout'; then ok "a sparse work tree exits 4 instead of printing a low count"; else fail "sparse checkout" "exit $RC" "$OUT" "$ERR"; fi
OUT="$(cd "$SP" && bash "$TOOL" --at HEAD Kept 2>&1)"; RC=$?
if [ "$RC" = 0 ] && printf '%s\n' "$OUT" | grep -q '^| Kept | Kept.java | 1 | 0 | 0 | - | 0 | text-refs |$'; then ok "--at HEAD searches the whole commit in a sparse checkout"; else fail "sparse --at" "exit $RC" "$OUT"; fi
# ONE skip-worktree entry is enough, even with the file still on disk: git grep skips every
# skip-worktree entry whether or not the file is present, so the count would be low (Luciferase-8znoq.61)
ONE="$TMP/sparseone"; mkdir -p "$ONE"; git -C "$ONE" init -q . 2>/dev/null
printf 'public class Kept { }\n' > "$ONE/Kept.java"; printf 'class Away { Kept k; }\n' > "$ONE/Away.java"
git -C "$ONE" add Kept.java Away.java; git -C "$ONE" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q -m s
git -C "$ONE" update-index --skip-worktree Away.java
if [ -e "$ONE/Away.java" ] && ! git -C "$ONE" grep -q Kept -- Away.java; then ok "git grep does not read a skip-worktree file that is on disk"; else fail "premise" "git grep read Away.java"; fi
OUT="$(cd "$ONE" && bash "$TOOL" Kept 2>"$TMP/err")"; RC=$?; ERR="$(cat "$TMP/err")"
if [ "$RC" = 4 ] && [ -z "$OUT" ] && printf '%s\n' "$ERR" | grep -q 'sparse checkout'; then ok "one skip-worktree file, present on disk, still exits 4"; else fail "one skip-worktree" "exit $RC" "$OUT" "$ERR"; fi
# a listing larger than the pipe buffer: grep -q would exit at the first S entry and git would
# die of SIGPIPE, so under pipefail the sparse tree went unnoticed
BIG="$TMP/sparsebig"; mkdir -p "$BIG"; git -C "$BIG" init -q . 2>/dev/null
printf 'public class Kept { }\n' > "$BIG/Kept.java"; git -C "$BIG" add Kept.java
BLOB="$(git -C "$BIG" hash-object -w "$BIG/Kept.java")"
python3 -I - "$BLOB" > "$BIG/index-info" <<'P'
import sys
blob = sys.argv[1]
for i in range(6000):
    area = "aa-sparse-area" if i < 4500 else "zz-present-area"
    print(f"100644 {blob} 0\t{area}/some/deeply/nested/package/directory/with/long/name/LongFileName{i:05d}Test.java")
P
git -C "$BIG" update-index --index-info < "$BIG/index-info"
git -C "$BIG" ls-files | grep '^aa-sparse-area/' | git -C "$BIG" update-index --skip-worktree --stdin
git -C "$BIG" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q -m big
SIZE="$(git -C "$BIG" ls-files -v | wc -c | tr -d ' ')"
if [ "$SIZE" -gt 200000 ]; then ok "the large sparse fixture lists $SIZE bytes (more than a pipe buffer)"; else fail "large sparse fixture" "only $SIZE bytes"; fi
for n in 1 2 3 4 5 6; do
  OUT="$(cd "$BIG" && bash "$TOOL" Kept 2>"$TMP/err")"; RC=$?; ERR="$(cat "$TMP/err")"
  if [ "$RC" != 4 ] || ! printf '%s\n' "$ERR" | grep -q 'sparse checkout'; then break; fi
done
if [ "$RC" = 4 ] && [ "$n" = 6 ]; then ok "a sparse work tree with a listing larger than the pipe buffer exits 4 in 6 of 6 runs"; else fail "large sparse checkout" "run $n: exit $RC" "$OUT" "$ERR"; fi
run --help
if printf '%s\n' "$OUT" | grep -q 'nested layout'; then ok "--help says the own-test exclusion is per top-level directory"; else fail "--help nested layout"; fi

echo "$pass passed, $bad failed"
[ "$bad" = 0 ]
