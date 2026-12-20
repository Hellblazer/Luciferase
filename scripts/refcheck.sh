#!/usr/bin/env bash
# R-CHECK steps 2 to 4 for one class or resource file (Luciferase-8znoq.26).
# Run with --help for the usage and the exact counting rules.
set -uo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/refcheck.sh [--header] [--verbose] [--all] [--at REV] [--] <SimpleName|path>...
       scripts/refcheck.sh --header
       scripts/refcheck.sh --help

Runs R-CHECK steps 2 to 4 and prints one markdown table row per subject. Read-only,
no network, works from any directory inside the repository.

THE VERDICT IS AN INPUT TO A DECISION, NEVER THE DECISION. This is a text search.
Step 1, the symbol-aware search (Serena find_referencing_symbols), is not done here
and still has to be run, and the build and tests still have to pass.

Subject
  <SimpleName>  A tracked file named SimpleName.java, or a file of exactly that name
                (app.properties). Matched by basename in the whole tree. Several
                matches: one row per file and exit 3, unless --all is given.
  <path>        A tracked file, relative to the current directory or the repository
                root. Anything containing a slash is a path.
  Methods and nested classes are not supported subjects: `refcheck.sh now` and
  `refcheck.sh Outer.Inner` are rejected (exit 1). Pass the file of the top-level
  class. A name with no such file exits 2.

Counts for a Java subject X.java
  main refs      git grep -n -w -F X outside *.md, in .java files not under src/test/.
                 A .java file under src/integration-test/ counts as main.
  test refs      the same search, in .java files under src/test/.
  non-Java refs  the same search in every other non-markdown file: xml, yml, sh,
                 properties, json, html, js, META-INF/services, anything. A binary
                 file that contains the name ("Binary file ... matches") counts as
                 one non-Java ref.
  FQN refs       git grep -F package.X outside *.md; the package comes from the file's
                 package declaration ("-" when there is none). It has no word boundary,
                 so a.b.X also matches a.b.XYZ and the column can over-count.
  doc mentions   number of *.md files that mention X as a word.
  Matching is case-sensitive. -w makes it word-based (Tet does not match Tetree or
  Tet_1); -F makes every pattern literal.

  Excluded from every count: the subject's own file and its own test class. For
  Foo.java the own test is FooTest.java in the same module (the same top-level
  directory). A FooTest.java in another top-level directory is a reference. The rule is per
  top-level directory, not per module: in a nested layout (parent/child-module/...) a sibling
  module's FooTest.java under the same top-level directory is hidden as an own test, so the
  count can be one low there; --verbose lists every excluded path. FooTests.java,
  FooIT.java, FooTestCase.java and TestFoo.java are not own tests either; their hits
  count as test refs. --verbose lists the excluded paths.

Resource or other non-Java subject (a path that does not end in .java): step 4.
  git grep -F for the file name and for the path below the last resources/ directory
  (the full path when there is none), outside the file itself and outside markdown.
  Hits are split into the same main, test and non-Java columns; FQN refs is "-".
  When there is no literal hit the verdict is not-checked, because a name built at
  run time (String.format("/tuning/%s-profile.json", v)) is invisible to a text search.
  The same caveat is written into the verdict cell whenever there is no main hit
  (test-text-refs, or text-refs from a non-Java file only), for the same reason.
  Whether any code lists the containing directory is out of scope:
  directory listing: not checked.

Verdict, computed from the counts only
  text-refs       main refs, non-Java refs or FQN refs above zero
  test-text-refs  test refs above zero and nothing above
  no-text-refs    all counts zero (Java subject)
  not-checked     resource with no literal hit; the reason is in the cell
  When *.md files mention the subject the cell ends with (docs: N). Docs never change
  the verdict. Mapping to the plan's vocabulary, as inputs only: text-refs points at
  LIVE, test-text-refs at TEST-ONLY, no-text-refs at DEAD. DEAD also needs the
  symbol-aware search and a green build; not-checked says nothing.

What the search cannot see
  Reflection, Class.forName, ServiceLoader file names (the file name is the interface's
  FQN, and the class listed inside is found only by its name), class and resource names
  built from strings at run time, PrimeMover bytecode transformation, FXML and
  exec-plugin mainClass values built by tooling. Comment and javadoc mentions count
  (over-reports). Only tracked files of this repository are searched: not untracked
  files (git add them first), not submodules. Other classes with the same simple name
  are counted in each row, so for a duplicated simple name only the symbol-aware step
  decides.

Options
  --header      print the table header, preceded by one line saying what was searched
                (working tree or commit, its short id, clean or dirty) and that the
                symbol-aware search and a green build are still required. Alone: header only.
  --verbose     after the rows, list the excluded own file and own-test paths, the hit
                locations (path:line) and the markdown mentions
  --all         with an ambiguous simple name, print every match and exit 0
  --at REV      search the commit REV (git grep REV, git ls-tree) instead of the
                working tree, for example the commit before a deletion. A subject
                that does not exist at REV exits 2.

Exit status (the highest wins when several apply)
  0  every subject was found and checked
  1  usage error, including an unknown revision and a method or nested-class subject
  2  a subject does not exist in the tree (nothing on stdout for it, message on stderr)
  3  a simple name matched several files and --all was not given
  4  not in a git work tree, a sparse checkout without --at (files outside it are not
     searched), or git printed an error (for example an unreadable file)
EOF
}

die_usage() { echo "refcheck: $*" >&2; echo "refcheck: try --help" >&2; exit 1; }

header=0; verbose=0; all=0; at=""
subjects=()
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --header) header=1 ;;
    -v|--verbose) verbose=1 ;;
    --all) all=1 ;;
    --at) [ $# -ge 2 ] || die_usage "--at needs a revision"; at="$2"; shift; [ -n "$at" ] || die_usage "--at needs a revision" ;;
    --at=*) at="${1#--at=}"; [ -n "$at" ] || die_usage "--at needs a revision" ;;
    --) shift; subjects+=("$@"); break ;;
    -*) die_usage "unknown option: $1" ;;
    *) subjects+=("$1") ;;
  esac
  shift
done

HEADER='| subject | path | main refs | test refs | non-Java refs | FQN refs | doc mentions | verdict |'
SEP='|---|---|---|---|---|---|---|---|'

if [ ${#subjects[@]} -eq 0 ] && [ "$header" = 0 ]; then die_usage "no subject given"; fi
for s in ${subjects[@]+"${subjects[@]}"}; do [ -n "$s" ] || die_usage "empty subject"; done

root="$(git rev-parse --show-toplevel 2>/dev/null)" || { echo "refcheck: not inside a git work tree" >&2; exit 4; }
[ -n "$root" ] || { echo "refcheck: not inside a git work tree" >&2; exit 4; }

rev=""
if [ -n "$at" ]; then
  rev="$(git -C "$root" rev-parse --verify --quiet "${at}^{commit}")" || die_usage "unknown revision: $at"
fi

# A sparse checkout leaves files outside the cone out of the work tree, and git grep does not
# read them: the working-tree counts would be low, and no-text-refs could be printed for a
# referenced class. ls-files -v tags those entries S (s when also assume-unchanged).
# grep -c reads all of git's output: grep -q exits at the first match, git then dies of SIGPIPE
# on a large listing, and under pipefail the pipeline reports failure for a sparse tree.
sparse_entries=0
if [ -z "$rev" ]; then
  sparse_entries="$(git -C "$root" ls-files -v 2>/dev/null | grep -c '^[Ss] ' || true)"
fi
if [ -z "$rev" ] && [ "${sparse_entries:-0}" -gt 0 ]; then
  echo "refcheck: this work tree is a sparse checkout: files outside it are not searched, so the counts" >&2
  echo "refcheck: would be low. Search a commit instead (--at HEAD) or disable the sparse checkout." >&2
  exit 4
fi

ERRF="$(mktemp)" || { echo "refcheck: cannot create a temporary file" >&2; exit 4; }
trap 'rm -f "$ERRF"' EXIT

NL=$'\n'
SEP=$'\001'    # field separator inside hit lines
status=0
tail_out=""          # notes and hit listings, printed after the rows
raise() { [ "$1" -gt "$status" ] && status="$1"; return 0; }

# info_line : what was searched, for the line printed with --header.
info_line() {
  local where head dirty
  if [ -n "$rev" ]; then
    where="commit $(git -C "$root" rev-parse --short "$rev")"
  else
    head="$(git -C "$root" rev-parse --short HEAD 2>/dev/null)"
    where="working tree (HEAD ${head:-none})"
  fi
  if [ -n "$(git -C "$root" status --porcelain --untracked-files=no 2>/dev/null)" ]; then dirty=dirty; else dirty=clean; fi
  echo "Text references only: the symbol-aware search and a green build are still required. Searched: $where; working tree $dirty."
}

if [ "$header" = 1 ]; then
  printf '%s\n\n%s\n%s\n' "$(info_line)" "$HEADER" "$SEP"
  [ ${#subjects[@]} -eq 0 ] && exit 0
fi

# run_grep KIND GIT-GREP-OPTS... : sets HITS, one hit per line as path SOH line SOH text (git grep
# -z, so a colon in a path is not a separator; the pipeline turns the NUL bytes git prints
# into SOH). KIND is "code" (everything but markdown) or "md". Any stderr output or an exit
# status above 1 is fatal (exit 4).
run_grep() {
  local kind="$1" rc why; shift
  local -a spec
  if [ "$kind" = md ]; then spec=('*.md'); else spec=(. ':!*.md'); fi
  if [ -n "$rev" ]; then
    HITS="$(git -C "$root" grep --no-color -z "$@" "$rev" -- "${spec[@]}" 2>"$ERRF" | tr '\0' "$SEP")"; rc=${PIPESTATUS[0]}
  else
    HITS="$(git -C "$root" grep --no-color -z "$@" -- "${spec[@]}" 2>"$ERRF" | tr '\0' "$SEP")"; rc=${PIPESTATUS[0]}
  fi
  if [ -s "$ERRF" ] || [ "$rc" -gt 1 ]; then
    if [ "$rc" -gt 1 ]; then why="exit $rc"; else why="stderr output, exit $rc"; fi
    echo "refcheck: git grep failed ($why): $(head -3 "$ERRF" | tr '\n' ' ')" >&2
    exit 4
  fi
  if [ -n "$HITS" ]; then
    HITS="$(printf '%s\n' "$HITS" | sed -e "s/^Binary file \(.*\) matches\$/\1${SEP}0${SEP}(binary file matches)/")"
    if [ -n "$rev" ]; then HITS="$(printf '%s\n' "$HITS" | sed -e "s/^$rev://")"; fi
  fi
  return 0
}

# filter HITS : drop hit lines from the subject's own file and own test class
# (RC_OWN, RC_OWNTEST, RC_OWNTOP in the environment; hit lines are path:line:text).
filter() {
  printf '%s\n' "$1" | awk -F"$SEP" '
    BEGIN { own = ENVIRON["RC_OWN"]; ot = ENVIRON["RC_OWNTEST"]; ownTop = ENVIRON["RC_OWNTOP"] }
    $0 == "" { next }
    { n = split($1, a, "/"); top = (n > 1) ? a[1] : ""
      if ($1 == own || (ot != "" && a[n] == ot && top == ownTop)) next
      print }'
}

# classify HITS : "main test nonjava"
classify() {
  printf '%s\n' "$1" | awk -F"$SEP" '
    $0 == "" { next }
    $1 ~ /\.java$/ { if ($1 ~ /(^|\/)src\/test\//) t++; else m++; next }
    { n++ }
    END { printf "%d %d %d\n", m, t, n }'
}

# labelled MODE HITS : verbose lines; MODE "split" labels main/test/non-java by path.
labelled() {
  printf '%s\n' "$2" | awk -F"$SEP" -v mode="$1" '
    $0 == "" { next }
    {
      l = mode
      if (mode == "split") {
        if ($1 ~ /\.java$/) l = ($1 ~ /(^|\/)src\/test\//) ? "test" : "main"; else l = "non-java"
      }
      s = $1 ":" $2 ":" substr($0, length($1) + length($2) + 3); if (length(s) > 160) s = substr(s, 1, 157) "..."
      printf "  %-9s %s\n", l, s
    }'
}

count() { if [ -z "$1" ]; then echo 0; else printf '%s\n' "$1" | grep -c ''; fi; }
count_files() { if [ -z "$1" ]; then echo 0; else printf '%s\n' "$1" | awk -F"$SEP" 'NF { print $1 }' | sort -u | grep -c ''; fi; }

# tree_files : every tracked path, at REV or in the working tree.
tree_files() {
  if [ -n "$rev" ]; then git -C "$root" -c core.quotepath=off ls-tree -r --name-only --full-tree "$rev"
  else git -C "$root" -c core.quotepath=off ls-files; fi
}

# resolve SUBJECT : repo-relative paths of the matching tracked files, one per line.
resolve() {
  local arg="$1" rel="" cand prefix
  case "$arg" in
    */*)
      if [ -n "$rev" ]; then
        arg="${arg#./}"; arg="${arg#"$root"/}"
        prefix="$(git rev-parse --show-prefix 2>/dev/null)"
        for cand in "$arg" "$prefix$arg"; do
          if [ "$(git -C "$root" cat-file -t "$rev:$cand" 2>/dev/null)" = blob ]; then rel="$cand"; break; fi
        done
      elif [ -f "$arg" ]; then
        rel="$(git --literal-pathspecs -c core.quotepath=off ls-files --full-name -- "$arg" 2>/dev/null | head -1)"
      elif [ -f "$root/$arg" ]; then
        rel="$(git -C "$root" --literal-pathspecs -c core.quotepath=off ls-files -- "$arg" 2>/dev/null | head -1)"
      fi
      [ -n "$rel" ] && printf '%s\n' "$rel"
      ;;
    *)
      tree_files | RC_NAME="$arg" awk '
        { n = split($0, a, "/"); b = a[n]
          if (b == ENVIRON["RC_NAME"] ".java" || b == ENVIRON["RC_NAME"]) print }'
      ;;
  esac
  return 0
}

# unsupported SUBJECT : succeeds when the subject looks like a method or a nested class.
unsupported() {
  local s="$1" id='[A-Za-z_][A-Za-z0-9_]*'
  case "$s" in */*) return 1 ;; esac
  case "$s" in *'('*|*')'*|*'#'*|*:*) return 0 ;; esac
  if printf '%s\n' "$s" | grep -Eq "^$id$"; then
    case "$s" in [a-z_]*) return 0 ;; esac
    return 1
  fi
  printf '%s\n' "$s" | grep -Eq "^$id(\\.$id)+$" || return 1
  case "${s##*.}" in [A-Z]*) return 0 ;; esac
  return 1
}

# verdict MAIN TEST NONJAVA FQN KIND DOCS : the verdict cell.
verdict() {
  local f="$4" v parts=""
  [ "$f" = "-" ] && f=0
  if [ "$1" -gt 0 ] || [ "$3" -gt 0 ] || { [ "$f" -gt 0 ] && [ "$2" -eq 0 ]; }; then v=text-refs
  elif [ "$2" -gt 0 ]; then v=test-text-refs
  elif [ "$5" = resource ]; then v=not-checked; parts="resource has no literal hit; names built at run time are invisible"
  else v=no-text-refs; fi
  # a resource that no main code names literally may still be loaded by a name built at run time
  if [ "$5" = resource ] && [ "$1" -eq 0 ] && [ "$v" != not-checked ]; then
    parts="no literal hit in main code; names built at run time are invisible"
  fi
  if [ "$6" -gt 0 ]; then
    if [ -n "$parts" ]; then parts="$parts; docs: $6"; else parts="docs: $6"; fi
  fi
  if [ -n "$parts" ]; then echo "$v ($parts)"; else echo "$v"; fi
}

# check_subject REL : print the row, queue notes.
check_subject() {
  local rel="$1" base name ownt="" kind m t n fqn docs pkg v
  base="${rel##*/}"
  case "$base" in
    *.java) kind=class; name="${base%.java}"; ownt="${name}Test.java" ;;
    *)      kind=resource; name="$base" ;;
  esac
  local top=""; case "$rel" in */*) top="${rel%%/*}" ;; esac
  export RC_OWN="$rel" RC_OWNTEST="$ownt" RC_OWNTOP="$top"

  local hits2="" hits3="" hits_doc=""
  if [ "$kind" = class ]; then
    run_grep code -n -w -F -e "$name"
    hits2="$(filter "$HITS")"
    if [ -n "$rev" ]; then pkg="$(git -C "$root" show "$rev:$rel" 2>/dev/null | sed -n 's/^[[:space:]]*package[[:space:]][[:space:]]*\([A-Za-z0-9_.][A-Za-z0-9_.]*\)[[:space:]]*;.*/\1/p' | head -1)"
    else pkg="$(sed -n 's/^[[:space:]]*package[[:space:]][[:space:]]*\([A-Za-z0-9_.][A-Za-z0-9_.]*\)[[:space:]]*;.*/\1/p' "$root/$rel" | head -1)"; fi
    if [ -n "$pkg" ]; then
      run_grep code -n -F -e "$pkg.$name"
      hits3="$(filter "$HITS")"
      fqn="$(count "$hits3")"
    else
      fqn="-"
    fi
    run_grep md -n -w -F -e "$name"
    hits_doc="$(filter "$HITS")"
  else
    local below="" tmp="/$rel"
    below="${tmp##*/resources/}"
    [ "$below" = "$tmp" ] && below="$rel"
    local -a pat=(-e "$name")
    [ "$below" != "$name" ] && pat+=(-e "$below")
    run_grep code -n -F "${pat[@]}"
    hits2="$(filter "$HITS")"
    fqn="-"
    run_grep md -n -F "${pat[@]}"
    hits_doc="$(filter "$HITS")"
    tail_out="${tail_out}directory listing: not checked ($rel)${NL}"
  fi

  read -r m t n <<EOF
$(classify "$hits2")
EOF
  docs="$(count_files "$hits_doc")"
  v="$(verdict "$m" "$t" "$n" "$fqn" "$kind" "$docs")"
  printf '| %s | %s | %s | %s | %s | %s | %s | %s |\n' "$name" "$rel" "$m" "$t" "$n" "$fqn" "$docs" "$v"

  if [ "$verbose" = 1 ]; then
    local blk
    tail_out="${tail_out}hits for $rel:${NL}  own-file  $rel (excluded)${NL}"
    if [ -n "$ownt" ]; then
      blk="$(tree_files | RC_NAME="$ownt" RC_TOP="$top" awk '
        { n = split($0, a, "/"); top = (n > 1) ? a[1] : ""
          if (a[n] == ENVIRON["RC_NAME"] && top == ENVIRON["RC_TOP"]) printf "  own-test  %s (excluded)\n", $0 }')"
      [ -n "$blk" ] && tail_out="${tail_out}${blk}${NL}"
    fi
    blk="$(labelled split "$hits2")"; [ -n "$blk" ] && tail_out="${tail_out}${blk}${NL}"
    if [ -n "$hits3" ]; then blk="$(labelled fqn "$hits3")"; tail_out="${tail_out}${blk}${NL}"; fi
    if [ -n "$hits_doc" ]; then blk="$(labelled doc "$hits_doc")"; tail_out="${tail_out}${blk}${NL}"; fi
    [ -z "$hits2$hits3$hits_doc" ] && tail_out="${tail_out}  (no hits)${NL}"
  fi
}

# Phase 1: resolve every subject, so that a usage error prints no rows at all.
found_list=()
i=0
for subj in "${subjects[@]}"; do
  found="$(resolve "$subj")"
  if [ -z "$found" ]; then
    if unsupported "$subj"; then
      die_usage "$subj: methods and nested classes are not supported subjects; pass the file of the top-level class (Foo or path/Foo.java)"
    fi
    if [ -n "$rev" ]; then echo "refcheck: not found at $at: $subj" >&2; else echo "refcheck: not found in the tree: $subj" >&2; fi
    raise 2
  else
    nfound="$(count "$found")"
    if [ "$nfound" -gt 1 ] && [ "$all" = 0 ]; then
      echo "refcheck: $subj is ambiguous, $nfound files match (rerun with --all or pass a path):" >&2
      printf '%s\n' "$found" | sed 's/^/  /' >&2
      raise 3
    fi
  fi
  found_list[$i]="$found"
  i=$((i + 1))
done

# Phase 2: the rows.
i=0
for subj in "${subjects[@]}"; do
  found="${found_list[$i]}"
  i=$((i + 1))
  [ -z "$found" ] && continue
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
