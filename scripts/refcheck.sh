#!/usr/bin/env bash
# R-CHECK steps 2 to 4 for one class or resource file (Luciferase-8znoq.26).
# Run with --help for the usage and the exact counting rules.
set -uo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/refcheck.sh [--header] [--verbose] [--all] [--] <SimpleName|path>...
       scripts/refcheck.sh --header
       scripts/refcheck.sh --help

Runs R-CHECK steps 2 to 4 on the current working tree and prints one markdown
table row per subject. Read-only, no network, works from any directory inside
the repository. It searches tracked files only (git grep), so `git add` a new
file first.

THE VERDICT IS AN INPUT TO A DECISION, NEVER THE DECISION. Step 1, the
symbol-aware search (Serena find_referencing_symbols), is not done here and
still has to be run. The build and the tests still have to pass. Reflection,
ServiceLoader, FXML, exec-plugin mainClass and PrimeMover-transformed classes
can load a class by a name no grep finds.

Subject
  <SimpleName>  A tracked file named SimpleName.java, or a file with exactly
                that name (app.properties). Searched by basename in the whole
                tree. When several files match, one row is printed per file and
                the exit status is 3, unless --all is given. The other files of
                the same name count as references in each row, because a
                simple-name search cannot tell them apart.
  <path>        A tracked file, relative to the current directory or to the
                repository root. Anything containing a slash is a path.
  A name that is only a nested class, or a file that is not tracked, does not
  exist as far as this script is concerned (exit 2).

Counts
  Java subject (X.java), the columns are:
   main refs     git grep -n -w -F X outside markdown, in .java files that are
                 not under src/test/ (a .java file outside any src/test counts
                 as main).
   test refs     the same search, in .java files under src/test/.
   non-Java refs the same search, in every other non-markdown file: xml, yml,
                 sh, properties, json, html, js, META-INF/services, anything.
   FQN refs      git grep -F package.X (the package from the file's package
                 declaration), outside markdown. "-" when the file has no
                 package. A subset of the three columns above, shown so that a
                 qualified name in a string or service file is visible on its
                 own.
   doc mentions  number of *.md files that mention X as a word.
  -w makes the search word-based: Tet does not match Tetree, TetKey or Tet_1.
  -F makes every pattern literal: regex metacharacters match themselves.

  Excluded from every count: the subject's own file, and its own test class.
  For Foo.java the own test is a file named FooTest.java, in any directory.
  FooTests.java, FooIT.java, FooTestCase.java and TestFoo.java are NOT own
  tests: their hits are counted as test refs.

  Resource or other non-Java subject (path ending in anything but .java):
  step 4. git grep -F for the file name and for the path below the last
  resources/ directory (the full path when there is none), outside the file
  itself and outside markdown. Hits are split into the same main, test and
  non-Java columns; FQN refs is "-". Whether any code lists the containing
  directory is out of scope: the output says "directory listing: not checked".

Verdict, computed from the counts only
  main-refs   main refs, non-Java refs or FQN refs above zero
  test-only   test refs above zero and nothing above
  no-refs     all counts zero (doc mentions never change the verdict)

Options
  --header    print the table header row first (alone: header only)
  --verbose   after the rows, list the hit locations and the markdown files
  --all       with an ambiguous simple name, print every match and exit 0

Exit status
  0  every subject was found and checked
  1  usage error
  2  a subject does not exist in the tree (prints nothing on stdout for it)
  3  a simple name matched several files and --all was not given
  4  not in a git work tree, or git failed
  When several conditions occur, the highest status is returned.
EOF
}

die_usage() { echo "refcheck: $*" >&2; echo "refcheck: try --help" >&2; exit 1; }

header=0; verbose=0; all=0
subjects=()
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --header) header=1 ;;
    -v|--verbose) verbose=1 ;;
    --all) all=1 ;;
    --) shift; subjects+=("$@"); break ;;
    -*) die_usage "unknown option: $1" ;;
    *) subjects+=("$1") ;;
  esac
  shift
done

HEADER='| subject | path | main refs | test refs | non-Java refs | FQN refs | doc mentions | verdict |'
SEP='|---|---|---|---|---|---|---|---|'

if [ ${#subjects[@]} -eq 0 ]; then
  [ "$header" = 1 ] || die_usage "no subject given"
  printf '%s\n%s\n' "$HEADER" "$SEP"
  exit 0
fi
for s in "${subjects[@]}"; do [ -n "$s" ] || die_usage "empty subject"; done

root="$(git rev-parse --show-toplevel 2>/dev/null)" || { echo "refcheck: not inside a git work tree" >&2; exit 4; }
[ -n "$root" ] || { echo "refcheck: not inside a git work tree" >&2; exit 4; }

NL=$'\n'
status=0
tail_out=""          # notes and hit listings, printed after the rows

raise() { [ "$1" -gt "$status" ] && status="$1"; return 0; }

# run_grep GIT-GREP-ARGS... : sets HITS. Exit 1 of git grep (no match) is fine.
run_grep() {
  local rc
  HITS="$(git -C "$root" grep "$@")"; rc=$?
  if [ "$rc" -gt 1 ]; then echo "refcheck: git grep failed (exit $rc)" >&2; exit 4; fi
  return 0
}

# filter HITS : drop hit lines from the subject's own file and own test class
# (RC_OWN, RC_OWNTEST in the environment; hit lines are path:line:text).
filter() {
  printf '%s\n' "$1" | awk -F: '
    BEGIN { own = ENVIRON["RC_OWN"]; ot = ENVIRON["RC_OWNTEST"] }
    $0 == "" { next }
    { n = split($1, a, "/"); if ($1 == own || (ot != "" && a[n] == ot)) next; print }'
}

# classify HITS : "main test nonjava"
classify() {
  printf '%s\n' "$1" | awk -F: '
    $0 == "" { next }
    $1 ~ /\.java$/ { if ($1 ~ /(^|\/)src\/test\//) t++; else m++; next }
    { n++ }
    END { printf "%d %d %d\n", m, t, n }'
}

# labelled LABELMODE HITS : verbose lines; LABELMODE "split" labels main/test/non-java by path.
labelled() {
  printf '%s\n' "$2" | awk -F: -v mode="$1" '
    $0 == "" { next }
    {
      l = mode
      if (mode == "split") {
        if ($1 ~ /\.java$/) l = ($1 ~ /(^|\/)src\/test\//) ? "test" : "main"; else l = "non-java"
      }
      s = $0; if (length(s) > 160) s = substr(s, 1, 157) "..."
      printf "  %-8s %s\n", l, s
    }'
}

count() { if [ -z "$1" ]; then echo 0; else printf '%s\n' "$1" | grep -c ''; fi; }

# resolve SUBJECT : repo-relative paths of the matching tracked files, one per line.
resolve() {
  local arg="$1" rel=""
  case "$arg" in
    */*)
      if [ -f "$arg" ]; then
        rel="$(git --literal-pathspecs -c core.quotepath=off ls-files --full-name -- "$arg" 2>/dev/null | head -1)"
      elif [ -f "$root/$arg" ]; then
        rel="$(git -C "$root" --literal-pathspecs -c core.quotepath=off ls-files -- "$arg" 2>/dev/null | head -1)"
      fi
      [ -n "$rel" ] && printf '%s\n' "$rel"
      ;;
    *)
      git -C "$root" -c core.quotepath=off ls-files | RC_NAME="$arg" awk '
        { n = split($0, a, "/"); b = a[n]
          if (b == ENVIRON["RC_NAME"] ".java" || b == ENVIRON["RC_NAME"]) print }'
      ;;
  esac
  return 0
}

verdict() {  # verdict MAIN TEST NONJAVA FQN
  local f="$4"; [ "$f" = "-" ] && f=0
  if [ "$1" -gt 0 ] || [ "$3" -gt 0 ]; then echo main-refs
  elif [ "$f" -gt 0 ] && [ "$2" -eq 0 ]; then echo main-refs
  elif [ "$2" -gt 0 ]; then echo test-only
  else echo no-refs; fi
}

# check_subject REL : print the row, queue notes.
check_subject() {
  local rel="$1" base name ownt="" kind m t n fqn docs pkg q
  base="${rel##*/}"
  case "$base" in
    *.java) kind=class; name="${base%.java}"; ownt="${name}Test.java" ;;
    *)      kind=resource; name="$base" ;;
  esac
  export RC_OWN="$rel" RC_OWNTEST="$ownt"

  local hits3="" hits_doc="" hits2=""
  if [ "$kind" = class ]; then
    run_grep -n -I -w -F -e "$name" -- . ':!*.md'
    hits2="$(filter "$HITS")"
    pkg="$(sed -n 's/^[[:space:]]*package[[:space:]][[:space:]]*\([A-Za-z0-9_.][A-Za-z0-9_.]*\)[[:space:]]*;.*/\1/p' "$root/$rel" | head -1)"
    if [ -n "$pkg" ]; then
      run_grep -n -I -F -e "$pkg.$name" -- . ':!*.md'
      hits3="$(filter "$HITS")"
      fqn="$(count "$hits3")"
    else
      fqn="-"
    fi
    run_grep -l -I -w -F -e "$name" -- '*.md'
    hits_doc="$(filter "$HITS")"
  else
    local below="" tmp="/$rel"
    below="${tmp##*/resources/}"
    [ "$below" = "$tmp" ] && below="$rel"
    local args=(-e "$name")
    [ "$below" != "$name" ] && args+=(-e "$below")
    run_grep -n -I -F "${args[@]}" -- . ':!*.md'
    hits2="$(filter "$HITS")"
    fqn="-"
    run_grep -l -I -F "${args[@]}" -- '*.md'
    hits_doc="$(filter "$HITS")"
    tail_out="${tail_out}directory listing: not checked ($rel)${NL}"
  fi

  read -r m t n <<EOF
$(classify "$hits2")
EOF
  docs="$(count "$hits_doc")"
  local v; v="$(verdict "$m" "$t" "$n" "$fqn")"
  printf '| %s | %s | %s | %s | %s | %s | %s | %s |\n' "$name" "$rel" "$m" "$t" "$n" "$fqn" "$docs" "$v"

  if [ "$verbose" = 1 ]; then
    tail_out="${tail_out}hits for $rel:${NL}"
    local blk
    blk="$(labelled split "$hits2")"; [ -n "$blk" ] && tail_out="${tail_out}${blk}${NL}"
    if [ -n "$hits3" ]; then blk="$(labelled fqn "$hits3")"; tail_out="${tail_out}${blk}${NL}"; fi
    if [ -n "$hits_doc" ]; then blk="$(labelled doc "$hits_doc")"; tail_out="${tail_out}${blk}${NL}"; fi
    [ -z "$hits2$hits3$hits_doc" ] && tail_out="${tail_out}  (no hits)${NL}"
  fi
}

if [ "$header" = 1 ]; then printf '%s\n%s\n' "$HEADER" "$SEP"; fi

for subj in "${subjects[@]}"; do
  found="$(resolve "$subj")"
  if [ -z "$found" ]; then
    echo "refcheck: not found in the tree: $subj" >&2
    raise 2
    continue
  fi
  nfound="$(count "$found")"
  if [ "$nfound" -gt 1 ] && [ "$all" = 0 ]; then
    echo "refcheck: $subj is ambiguous, $nfound files match (rerun with --all or pass a path):" >&2
    printf '%s\n' "$found" | sed 's/^/  /' >&2
    raise 3
  fi
  while IFS= read -r rel; do
    check_subject "$rel"
  done <<EOF
$found
EOF
done

if [ -n "$tail_out" ]; then
  printf '\n%s' "$tail_out"
fi
exit "$status"
