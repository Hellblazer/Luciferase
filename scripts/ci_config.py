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


def selection_regex(pattern):
    """surefire's reading of ONE include or exclude pattern, as a regex over a class's path without
    its extension, or None for a form these guards do not model (%regex[], %ant[], a #method filter,
    a !negation, a package written with dots, a leading or trailing slash). As surefire does
    (TestListResolver, 3.7.0): `.java`, `.class` or no extension mean the same, and every pattern
    matches in any directory, so it is read as if it began with `**/`."""
    p = re.sub(r"\.(?:java|class)$", "", pattern.strip())
    if not p or any(c in p for c in "%#![\\.,{}") or p.startswith("/") or p.endswith("/"):
        return None
    return glob_to_regex(p if p.startswith("**/") else "**/" + p)


def matches(regexes, rel):
    """Does any selection_regex match the source file at `rel`?"""
    stem = re.sub(r"\.java$", "", rel)
    return any(r.match(stem) for r in regexes if r is not None)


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
    # --define x and --define=x are -Dx
    raw = re.sub(r"(?<![\w-])--define(?:\s*=\s*|\s+)([\"']?)", r"\1-D", raw)
    props = {}
    for m in re.finditer(r'"-D([\w.]+)=([^"]*)"|(?<![\w"])-D([\w.]+)=([^\s"]*)', raw):
        props[m.group(1) or m.group(3)] = m.group(2) if m.group(1) else m.group(4)
    return props


def profile_id(profile):
    return next((text(i) for i in children(profile, "id")), "")


def active_in_ci(profile):
    """Is the profile activated by the CI variable every CI job has? (`env.CI`, any value or "true";
    `!env.CI` is the opposite.)"""
    for prop in descend(profile, "activation", "property"):
        name = next((text(n) for n in children(prop, "name")), "")
        value = next((text(v) for v in children(prop, "value")), None)
        if name == "env.CI" and value in (None, "true"):
            return True
    return False


def profiles_of(pom_root):
    return descend(pom_root, "profiles", "profile") if pom_root is not None else []


def effective_surefire(src_root, mod, workflow_props=None, profile=None):
    """-> {"excludes": [patterns], "includes": [patterns], "groups": {tags}, "only_groups": {tags},
    "property_excludes": {patterns}, "excludes_source": "module"|"root",
    "excludes_configured": bool} for the test run of module `mod` in CI: with no -P, or, when
    `profile` names one or a set of them, with those profiles of the root and module poms. A profile the CI variable
    activates applies its properties. ${property} values come from the workflow's -D arguments, then
    active profiles, then the module's properties, then the root's. property_excludes are the
    excludes that came from a ${property}. A comma-separated pattern is split."""
    workflow_props = workflow_props or {}
    root_path = Path(src_root) / "pom.xml"
    root_el = parse_xml(root_path) if root_path.is_file() else None
    mod_path = Path(src_root) / mod / "pom.xml"
    mod_el = parse_xml(mod_path) if mod != "." and mod_path.is_file() else None

    wanted = {profile} if isinstance(profile, str) else set(profile or ())

    def chosen(pom_root):
        return [pr for pr in profiles_of(pom_root) if profile_id(pr) in wanted]

    def properties(pom_root):
        props = pom_properties(pom_root) if pom_root is not None else {}
        for pr in profiles_of(pom_root):
            if active_in_ci(pr) or pr in chosen(pom_root):
                props.update(pom_properties(pr))
        return props

    root_props, mod_props = properties(root_el), properties(mod_el)

    def resolve(value):
        return _resolve(value, workflow_props, mod_props, root_props)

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
    base += [c for pr in chosen(root_el) for c in surefire_config(pr)]
    own = surefire_config(mod_el) if mod_el is not None else []
    own_profile = [c for pr in chosen(mod_el) for c in surefire_config(pr)]
    layers = managed + base + own + own_profile  # later layers win, element by element

    def patterns(name, item):
        element = pick(layers, name)
        if element is None:
            return None, []
        raw = [text(e) for e in children(element, item)]
        return element, [(part.strip(), "${" in value) for value in raw
                         for part in resolve(value).split(",") if part.strip()]

    exc, excluded = patterns("excludes", "exclude")
    if exc is None:
        excluded = [(e, False) for e in ROOT_DEFAULT_EXCLUDES] if root_el is None else []
        source = "root"
    else:
        source = "module" if pick(own + own_profile, "excludes") is not None else "root"
    _, included = patterns("includes", "include")

    def tags(name, default):
        element = pick(layers, name)
        return set(default) if element is None else group_tags(resolve(text(element)))

    return {"excludes": [e for e, _ in excluded],
            "includes": [i for i, _ in included] or list(DEFAULT_INCLUDES),
            "property_excludes": {e for e, from_property in excluded if from_property},
            "groups": tags("excludedGroups", ROOT_DEFAULT_GROUPS if root_el is None else set()),
            "only_groups": tags("groups", set()),
            "groups_expression": "" if pick(layers, "excludedGroups") is None
            else resolve(text(pick(layers, "excludedGroups"))),
            "excludes_source": source, "excludes_configured": exc is not None}
