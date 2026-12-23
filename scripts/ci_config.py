"""Shared readers for the CI guard scripts (check_ci_coverage.py, check_test_floors.py):
Maven poms, Ant globs, Java comment stripping and each module's effective surefire
configuration. Imported, never run.

The effective configuration is what Maven computes for the default test run of a module
(no profile): a child module's <configuration> is merged element by element into the
root's pluginManagement entry, so a module that declares its own <excludes> or
<excludedGroups> replaces the root's list of that name and inherits every other element.
That replacement is how nested-class and filename excludes were lost in common and
simulation (Luciferase-8znoq.70).
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# The root pom's surefire <excludes> and ${test.excluded.groups}, used only when the root
# pom is absent (the fixtures of the guard scripts run without one).
ROOT_DEFAULT_EXCLUDES = ["**/*Benchmark*.java", "**/*PerformanceTest.java",
                         "**/*PerformanceProfilerTest.java", "**/*$*"]
ROOT_DEFAULT_GROUPS = {"performance"}
# surefire's default exclusion of nested and inner class files; a configured <excludes>
# replaces it, so every effective list must restate it.
NESTED_EXCLUDE = "**/*$*"
# surefire's default <includes>, used when no configuration states its own.
DEFAULT_INCLUDES = ["**/Test*.java", "**/*Test.java", "**/*Tests.java", "**/*TestCase.java"]


def local(tag):
    return tag.rsplit("}", 1)[-1]


def children(el, name):
    return [c for c in el if local(c.tag) == name]


def descend(el, *path):
    cur = [el]
    for name in path:
        cur = [c for e in cur for c in children(e, name)]
    return cur


def text(el):
    return (el.text or "").strip()


def glob_to_regex(glob):
    """Ant pattern as surefire reads it: "**/" matches zero or more directories, "*" matches
    within one path segment, "?" one character."""
    out, i = [], 0
    while i < len(glob):
        if glob.startswith("**/", i):
            out.append("(?:.*/)?"); i += 3
        elif glob.startswith("**", i):
            out.append(".*"); i += 2
        elif glob[i] == "*":
            out.append("[^/]*"); i += 1
        elif glob[i] == "?":
            out.append("[^/]"); i += 1
        else:
            out.append(re.escape(glob[i])); i += 1
    return re.compile("^" + "".join(out) + "$")


def parse_xml(path):
    try:
        return ET.parse(path).getroot()
    except (ET.ParseError, OSError) as e:
        print(f"ERROR: cannot parse {path}: {e}", file=sys.stderr)
        raise SystemExit(2) from None


def surefire_config(plugins_parent):
    """<configuration> elements of maven-surefire-plugin under a <build><plugins>."""
    cfgs = []
    for plugin in descend(plugins_parent, "build", "plugins", "plugin"):
        if any(text(a) == "maven-surefire-plugin" for a in children(plugin, "artifactId")):
            cfgs.extend(children(plugin, "configuration"))
    return cfgs


def managed_surefire_config(root):
    """<configuration> elements of maven-surefire-plugin under <build><pluginManagement>."""
    cfgs = []
    for plugin in descend(root, "build", "pluginManagement", "plugins", "plugin"):
        if any(text(a) == "maven-surefire-plugin" for a in children(plugin, "artifactId")):
            cfgs.extend(children(plugin, "configuration"))
    return cfgs


def pom_properties(root):
    props = {}
    for p in descend(root, "properties"):
        for c in p:
            props[local(c.tag)] = text(c)
    return props


def strip_java_comments(src):
    """Java source with every comment replaced by a space (newlines kept), string, text-block
    and char literals left as written. A `//` inside a string is not a comment."""
    out, i, n = [], 0, len(src)
    while i < n:
        c = src[i]
        two = src[i:i + 2]
        if two == "//":
            j = src.find("\n", i)
            i = n if j < 0 else j
            out.append(" ")
        elif two == "/*":
            j = src.find("*/", i + 2)
            j = n if j < 0 else j + 2
            out.append(" " + "\n" * src.count("\n", i, j))
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            while j > 0 and src[j - 1] == "\\":
                j = src.find('"""', j + 1)
            j = n if j < 0 else j + 3
            out.append(src[i:j]); i = j
        elif c in "\"'":
            j = i + 1
            while j < n and src[j] != c and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            j = min(j + 1, n)
            out.append(src[i:j]); i = j
        else:
            out.append(c); i += 1
    return "".join(out)


def blank_string_literals(src):
    """Source (already stripped of comments) with the content of every string, text-block and
    char literal replaced by spaces, newlines kept, so that braces and keywords inside a literal
    do not count."""
    out, i, n = [], 0, len(src)
    while i < n:
        c = src[i]
        if src.startswith('"""', i):
            j = src.find('"""', i + 3)
            while j > 0 and src[j - 1] == "\\":
                j = src.find('"""', j + 1)
            j = n if j < 0 else j + 3
            out.append('"""' + re.sub(r"[^\n]", " ", src[i + 3:j - 3]) + '"""'); i = j
        elif c in "\"'":
            j = i + 1
            while j < n and src[j] != c and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            j = min(j + 1, n)
            out.append(c + " " * max(j - i - 2, 0) + c); i = j
        else:
            out.append(c); i += 1
    return "".join(out)


def top_level_types(src):
    """Names of the top-level classes, interfaces, enums and records a Java source declares."""
    code = blank_string_literals(strip_java_comments(src))
    depth, at = 0, []
    for ch in code:
        at.append(depth)
        depth += (ch == "{") - (ch == "}")
    return [m.group(1) for m in re.finditer(r"(?<![\w.@])(?:class|interface|enum|record)\s+([A-Za-z_]\w*)", code)
            if at[m.start()] == 0]


def _resolve(value, *prop_maps):
    """Replace ${name} by the first map that defines it; an undefined name becomes ''."""
    for _ in range(5):
        new = re.sub(r"\$\{([^}]+)\}",
                     lambda m: next((p[m.group(1)] for p in prop_maps if m.group(1) in p), ""), value)
        if new == value:
            break
        value = new
    return value


def group_tags(expr):
    """Tag names in a JUnit tag expression such as 'performance | memory-intensive'."""
    return {t for t in re.split(r"[\s|,&()!]+", expr or "") if t}


RUN_KEY = re.compile(r"^(\s*)(-\s+)?run:[ \t]*(.*)$")
BLOCK_HEADER = re.compile(r"^[|>][+-]?[0-9]?[ \t]*(#.*)?$")
MAVEN_ARGS_USE = re.compile(r"\bMAVEN_ARGS\b|-D[\w.]*excludedGroups\b")


def run_values(raw):
    """-> [(first line index, last line index + 1, text lines)] for every `run:` value of a
    workflow: the inline value plus any more-indented continuation lines, or a | / > block."""
    lines, out, i = raw.splitlines(), [], 0
    while i < len(lines):
        m = RUN_KEY.match(lines[i])
        if not m:
            i += 1
            continue
        first = i
        key_col = len(m.group(1)) + len(m.group(2) or "")
        rest = m.group(3)
        i += 1
        cont = []
        while i < len(lines) and (not lines[i].strip() or len(lines[i]) - len(lines[i].lstrip()) > key_col):
            cont.append(lines[i]); i += 1
        out.append((first, i, cont if BLOCK_HEADER.match(rest) else [rest] + cont))
    return out


def run_scripts(raw):
    """The text of every `run:` value of a workflow, one list of lines per value. Nothing else
    is returned, so a step's `name:` or `env:` text that mentions mvnw is not a command."""
    return [body for _, _, body in run_values(raw)]


def maven_args_outside_run(raw):
    """-> [(line number, line)] of the workflow lines that name MAVEN_ARGS or a
    -D...excludedGroups argument outside a `run:` value (an `env:` entry, a `with:` input).
    workflow_properties() and the scripts' command parsing read only command lines, so a
    surefire setting passed that way would change what CI runs without the guards seeing it."""
    inside = set()
    for first, last, _ in run_values(raw):
        inside.update(range(first, last))
    return [(n + 1, l.strip()) for n, l in enumerate(raw.splitlines())
            if n not in inside and not l.lstrip().startswith("#") and MAVEN_ARGS_USE.search(l)]


def workflow_properties(workflow_path):
    """-Dname=value pairs given on any command line of the workflow (quoted or not)."""
    try:
        raw = Path(workflow_path).read_text()
    except OSError:
        return {}
    props = {}
    for m in re.finditer(r'"-D([\w.]+)=([^"]*)"|(?<![\w"])-D([\w.]+)=([^\s"]*)', raw):
        props[m.group(1) or m.group(3)] = m.group(2) if m.group(1) else m.group(4)
    return props


def effective_surefire(src_root, mod, workflow_props=None):
    """-> {"excludes": [globs], "includes": [globs], "groups": {tags},
    "excludes_source": "module"|"root", "excludes_configured": bool} for the
    default test run of module `mod` (no profile). ${property} values come from the
    workflow's -D arguments, then the module's properties, then the root's."""
    workflow_props = workflow_props or {}
    root_path = Path(src_root) / "pom.xml"
    root_el = parse_xml(root_path) if root_path.is_file() else None
    mod_path = Path(src_root) / mod / "pom.xml"
    mod_el = parse_xml(mod_path) if mod != "." and mod_path.is_file() else None
    root_props = pom_properties(root_el) if root_el is not None else {}
    mod_props = pom_properties(mod_el) if mod_el is not None else {}

    def pick(el_list, name):
        """The last <name> child among the configurations, or None."""
        found = None
        for cfg in el_list:
            hit = children(cfg, name)
            if hit:
                found = hit[-1]
        return found

    managed = managed_surefire_config(root_el) if root_el is not None else []
    base = surefire_config(root_el) if root_el is not None else []
    own = surefire_config(mod_el) if mod_el is not None else []
    layers = managed + base + own            # later layers win, element by element

    exc = pick(layers, "excludes")
    if exc is None:
        excludes = list(ROOT_DEFAULT_EXCLUDES) if root_el is None else []
        source = "root"
    else:
        excludes = [text(e) for e in children(exc, "exclude")]
        source = "module" if pick(own, "excludes") is not None else "root"
    excludes = [e for e in (_resolve(x, workflow_props, mod_props, root_props).strip() for x in excludes) if e]

    inc = pick(layers, "includes")
    includes = [] if inc is None else [text(i) for i in children(inc, "include")]
    includes = [i for i in (_resolve(x, workflow_props, mod_props, root_props).strip() for x in includes) if i]

    grp = pick(layers, "excludedGroups")
    if grp is None:
        groups = set(ROOT_DEFAULT_GROUPS) if root_el is None else set()
    else:
        groups = group_tags(_resolve(text(grp), workflow_props, mod_props, root_props))
    return {"excludes": excludes, "includes": includes or list(DEFAULT_INCLUDES), "groups": groups,
            "excludes_source": source, "excludes_configured": exc is not None}
