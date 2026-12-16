#!/usr/bin/env python3
"""Rewrite the notes of a published GitHub release so integrators can read them quickly.

The script gathers facts from git and GitHub, asks a model for structured JSON that follows
.github/release-notes/STYLE.md, validates that JSON, and renders the Markdown itself. The model
never writes Markdown, so the release banner, PR links and the changelog link cannot be altered
and every pull request in the release is accounted for.

Usage:
    cleanup.py TAG --out notes.md [--original original.md] [--skip-if-cleaned]

Environment:
    GH_TOKEN             Token for the gh CLI (read access to the repository).
    GITHUB_REPOSITORY    owner/name, unless --repo is given.
    OPENAI_API_KEY       API key, unless --llm-response is given.
    OPENAI_MODEL         Model name, unless --llm-response is given.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

MARKER = "<!-- release-notes-cleanup:v1 -->"
GENERATED_MARKER = "<!-- Release notes generated"
TAG_RE = re.compile(r"^v\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?$")
STYLE_PATH = os.path.join(os.path.dirname(__file__), "..", "..", ".github", "release-notes", "STYLE.md")
OPENAI_URL = "https://api.openai.com/v1/chat/completions"

# Mirrors the exclusions in .github/release.yaml.
EXCLUDED_AUTHORS = {"github-actions", "stream-public-bot", "stream-android-release-bot"}
EXCLUDED_LABELS = {"pr:ignore-for-release"}
BREAKING_LABEL = "pr:breaking-change"

# Each entry stays short so a big release stays readable, and the whole page stays under about three
# minutes. The upgrade table must always be complete and internal entries are collapsed, so neither
# counts toward the ceiling.
ENTRY_WORD_CAP = 35
UPGRADE_NOTE_WORD_CAP = 45
WORD_CEILING = 600

# Paths that never reach integrators.
NON_SDK_ROOTS = ("demo-app", "tutorials", "benchmark", "metrics")

SECTIONS = [
    ("new", "New"),
    ("bug_fixes", "Bug fixes & improvements"),
    ("dependencies", "Dependencies"),
    ("documentation", "Documentation"),
    ("demo_app", "Demo app"),
    ("internal", "Internal (CI, tests, tooling)"),
]
SECTION_KEYS = [key for key, _ in SECTIONS]

# Upgrade-note types, riskiest first. The table is rendered in this order.
UPGRADE_TYPES = [
    ("binary_change", "Binary change"),
    ("behavior_change", "Behavior change"),
    ("new_default", "New default"),
    ("corrected", "Corrected"),
]
UPGRADE_TYPE_KEYS = [key for key, _ in UPGRADE_TYPES]
NO_ACTION = re.compile(r"^\s*(none|n/a|no action( needed| required)?|nothing)\.?\s*$", re.I)

BANNED_PATTERNS = [
    (re.compile(r"[\u26a0\u2757\u274c\U0001f6a8]"), "warning icon"),
    (re.compile(r"re-?test|re-?check|double-?check|make sure|test (it )?on your|verify on your|please test", re.I),
     "wording that implies the release was not tested"),
    (re.compile(r"linear\.app|\b(AND|VID|IOS|RN)-\d+\b", re.I), "ticket reference"),
    (re.compile(r"customer", re.I), "customer reference"),
    (re.compile(r"\b(iOS|swift|flutter|react native|stream-video-js|stream-video-swift)\b", re.I),
     "other platform reference"),
]

NOTES_SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["highlights", "upgrade_notes", "items"],
    "properties": {
        "highlights": {"type": "array", "items": {"type": "string"}},
        "upgrade_notes": {
            "type": "array",
            "items": {
                "type": "object",
                "additionalProperties": False,
                "required": ["type", "change", "what_to_do", "prs"],
                "properties": {
                    "type": {"type": "string", "enum": UPGRADE_TYPE_KEYS},
                    "change": {"type": "string"},
                    "what_to_do": {"type": "string"},
                    "prs": {"type": "array", "items": {"type": "integer"}},
                },
            },
        },
        "items": {
            "type": "array",
            "items": {
                "type": "object",
                "additionalProperties": False,
                "required": ["section", "group", "text", "prs"],
                "properties": {
                    "section": {"type": "string", "enum": SECTION_KEYS},
                    "group": {"type": ["string", "null"]},
                    "text": {"type": "string"},
                    "prs": {"type": "array", "items": {"type": "integer"}},
                },
            },
        },
    },
}


# region git and GitHub facts


def run(cmd, check=True):
    result = subprocess.run(cmd, capture_output=True, text=True)
    if check and result.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd[:3])} failed: {result.stderr.strip()}")
    return result.stdout


def list_tags():
    out = run(["git", "-c", "versionsort.suffix=-", "tag", "--list", "v[0-9]*", "--sort=-v:refname"])
    return [t for t in out.split() if TAG_RE.match(t)]


def previous_tag(tag, tags):
    """The release before `tag`. A stable tag skips pre-releases, like GitHub does."""
    if tag not in tags:
        raise ValueError(f"tag {tag} not found")
    stable = "-" not in tag
    for candidate in tags[tags.index(tag) + 1:]:
        if stable and "-" in candidate:
            continue
        return candidate
    return None


def pr_numbers_from_log(subjects):
    """Pull request numbers from squash-merge subjects such as 'Fix a thing (#1234)'."""
    seen = []
    for line in subjects.splitlines():
        match = re.search(r"\(#(\d+)\)\s*$", line)
        if match and int(match.group(1)) not in seen:
            seen.append(int(match.group(1)))
    return seen


def normalize_login(login):
    login = login or ""
    return re.sub(r"\[bot\]$", "", login.removeprefix("app/"))


def is_bot(author):
    login = (author or {}).get("login", "")
    return bool((author or {}).get("is_bot")) or login.startswith("app/") or login.endswith("[bot]")


def fetch_pr(repo, number):
    out = run(["gh", "pr", "view", str(number), "--repo", repo, "--json", "number,title,body,labels,author"])
    pr = json.loads(out)
    pr["labels"] = [label["name"] for label in pr.get("labels", [])]
    return pr


def is_excluded(pr):
    if EXCLUDED_LABELS & set(pr["labels"]):
        return True
    return normalize_login((pr.get("author") or {}).get("login")) in EXCLUDED_AUTHORS


def sanitize(text):
    """Drop what must not reach the model: tickets, escalation notes and HTML comments."""
    text = re.sub(r"<!--.*?-->", "", text or "", flags=re.S)
    text = re.sub(r"\s*\(?customer-escalated\)?", "", text, flags=re.I)
    lines = [
        line for line in text.splitlines()
        if not re.search(r"linear\.app|\b(AND|VID|IOS|RN)-\d+\b", line, re.I)
    ]
    return "\n".join(lines).strip()


def pr_sections(body, names=("Goal", "Implementation"), limit=1500):
    """The named `### Heading` sections of a PR body, trimmed."""
    sections, current = {}, None
    for line in (body or "").splitlines():
        heading = re.match(r"^#{2,4}\s+(.*?)\s*$", line)
        if heading:
            current = heading.group(1) if heading.group(1) in names else None
            if current:
                sections.setdefault(current, [])
            continue
        if current:
            sections[current].append(line)
    return {name: sanitize("\n".join(lines))[:limit] for name, lines in sections.items()}


def pr_facts(pr, limit):
    sections = pr_sections(pr.get("body"), limit=limit)
    return {
        "number": pr["number"],
        "title": sanitize(pr["title"]),
        "labels": pr["labels"],
        "goal": sections.get("Goal", ""),
        "implementation": sections.get("Implementation", ""),
    }


def git_diff_lines(previous, tag, pathspecs, cap):
    out = run(["git", "diff", "--unified=0", previous, tag, "--", *pathspecs], check=False)
    lines, path = [], None
    for line in out.splitlines():
        if line.startswith("+++ b/"):
            path = line[6:]
        elif line.startswith(("+", "-")) and not line.startswith(("+++", "---")) and line[1:].strip():
            lines.append(f"{path}: {line[:200]}")
    return lines[:cap]


def exclude_specs():
    return [f":(exclude){root}" for root in NON_SDK_ROOTS]


def summarize_api_diff(diff, cap=80):
    """Added public API lines. Generated JSON adapters are only counted. Removals come from api_removals."""
    added, adapters = [], 0
    for line in diff.splitlines():
        if not line.startswith(("+", "-")) or line.startswith(("+++", "---")):
            continue
        content = line[1:].strip()
        if not content or content == "}":
            continue
        if "JsonAdapter" in content:
            adapters += 1
        elif line.startswith("+"):
            added.append(content[:200])
    return {
        "added_count": len(added),
        "generated_json_adapter_lines": adapters,
        "added_sample": added[:cap],
    }


def parse_api_dump(text):
    """{class: set of member lines} from one binary-compatibility-validator .api dump."""
    classes, current = {}, None
    for line in text.splitlines():
        header = re.match(r"^public .*?(?:class|interface) ([\w/$]+)", line)
        if header:
            current = header.group(1)
            classes.setdefault(current, set())
        elif current and line.startswith("\t"):
            # Opening a final member up is compatible, so compare signatures without `final`.
            classes[current].add(re.sub(r"\bfinal ", "", line.strip()))
    return classes


def member_name(line):
    match = re.search(r"\b(?:fun|field) (?:synthetic )?([\w<>$-]+)", line)
    name = match.group(1) if match else line
    if name == "<init>" or re.fullmatch(r"component\d+", name) or name.startswith("copy"):
        return "constructor"
    return name.removesuffix("$default")


def api_dumps(ref):
    paths = [
        path for path in run(["git", "ls-tree", "-r", "--name-only", ref]).splitlines()
        if path.endswith(".api") and not path.startswith(NON_SDK_ROOTS)
    ]
    merged = {}
    for path in paths:
        merged.update(parse_api_dump(run(["git", "show", f"{ref}:{path}"])))
    return merged


def api_removals(before, after):
    """Public classes and members present in `before` and gone from `after`, grouped by class.

    Compares whole dumps, so lines that only moved within a file are not reported. A member whose
    name still exists in `after` had its signature changed rather than being removed.
    """
    removals = []
    for cls, members in sorted(before.items()):
        if "JsonAdapter" in cls or "ComposableSingletons" in cls:
            continue  # generated by Moshi and the Compose compiler
        name = cls.replace("/", ".")
        if cls not in after:
            removals.append({"class": name, "removed_class": True, "removed": [], "signature_changed": []})
            continue
        gone = members - after[cls]
        if not gone:
            continue
        remaining = {member_name(line) for line in after[cls]}
        names = sorted({member_name(line) for line in gone})
        removals.append({
            "class": name,
            "removed_class": False,
            "removed": [n for n in names if n not in remaining],
            "signature_changed": [n for n in names if n in remaining],
        })
    return removals


LITERAL = r'-?\d[\d_]*(?:\.\d+)?[LlFf]?|true|false|null|"[^"$]*"|[A-Z]\w*\.[A-Z][A-Z0-9_]*|[A-Z][A-Z0-9_]+'
# A property (`val`/`var`) or a typed parameter. Bare assignments are statements, not defaults.
DEFAULT_RE = re.compile(
    r"^\s*(?:(?:private|internal|public|protected|override|const)\s+)*"
    rf"(?:(?:val|var)\s+(\w+)\s*(?::\s*[^=]+?)?|(\w+)\s*:\s*[^=]+?)\s*=\s*({LITERAL})\s*,?\s*$"
)


def default_changes(previous, tag, cap=40):
    """Properties, parameters and constants in SDK sources whose literal value changed.

    Kotlin default values are not part of the .api dumps, so a changed default such as a
    timeout only shows up in the source diff.
    """
    out = run(["git", "diff", "--unified=0", previous, tag, "--",
               ":(glob)**/src/main/**/*.kt", *exclude_specs()], check=False)
    changes, path, before, constants = [], None, {}, {}
    for line in out.splitlines():
        if line.startswith("+++ b/"):
            path, before = line[6:], {}
            continue
        if line.startswith(("+++", "---")) or not line.startswith(("+", "-")):
            continue
        match = DEFAULT_RE.match(line[1:])
        if not match:
            continue
        name, value = match.group(1) or match.group(2), match.group(3)
        if line.startswith("+") and re.fullmatch(r"[A-Z][A-Z0-9_]+", name):
            constants[name] = value
        if line.startswith("-"):
            before[name] = value
        elif name in before and before[name] != value:
            changes.append({"file": path, "name": name, "before": before.pop(name), "after": value})
    # A default that moved into a new constant: report the constant's value.
    for change in changes:
        change["after"] = constants.get(change["after"], change["after"])
    return [c for c in changes if c["before"] != c["after"]][:cap]


def simple_name(class_name):
    """`a.b.LivestreamPlayerKt` -> `LivestreamPlayer`: file facades are named after their functions."""
    return re.sub(r"Kt$", "", class_name.rsplit(".", 1)[-1].split("$")[0])


def collect_facts(repo, tag, previous):
    subjects = run(["git", "log", "--format=%s", f"{previous}..{tag}"])
    numbers = pr_numbers_from_log(subjects)
    with ThreadPoolExecutor(max_workers=8) as pool:
        prs = list(pool.map(lambda n: fetch_pr(repo, n), numbers))
    prs = [pr for pr in prs if not is_excluded(pr)]
    limit = max(300, min(1500, 60000 // max(len(prs), 1)))
    api_diff = run(["git", "diff", "--unified=0", previous, tag, "--", ":(glob)**/*.api", *exclude_specs()], check=False)
    facts = {
        "release": tag,
        "previous_release": previous,
        "pull_requests": [pr_facts(pr, limit) for pr in prs],
        "public_api_changes": summarize_api_diff(api_diff),
        "public_api_removals": api_removals(api_dumps(previous), api_dumps(tag)),
        "default_value_changes": default_changes(previous, tag),
        "manifest_changes": git_diff_lines(previous, tag, [":(glob)**/src/main/AndroidManifest.xml", *exclude_specs()], 60),
        "proguard_changes": git_diff_lines(previous, tag, [":(glob)**/*.pro", *exclude_specs()], 60),
        "dependency_changes": git_diff_lines(previous, tag, ["gradle/libs.versions.toml"], 60),
    }
    contributors = sorted({
        (pr.get("author") or {}).get("login") for pr in prs
        if pr.get("author") and not is_bot(pr["author"])
    })
    return facts, prs, contributors


# endregion
# region model


def call_openai(system, messages, model, api_key, timeout=240):
    payload = {
        "model": model,
        "messages": [{"role": "system", "content": system}, *messages],
        "response_format": {
            "type": "json_schema",
            "json_schema": {"name": "release_notes", "strict": True, "schema": NOTES_SCHEMA},
        },
    }
    request = urllib.request.Request(
        OPENAI_URL,
        data=json.dumps(payload).encode(),
        headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
    )
    last_error = None
    for attempt in range(2):
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                data = json.load(response)
            message = data["choices"][0]["message"]
            if message.get("refusal"):
                raise RuntimeError("the model refused the request")
            return json.loads(message["content"])
        except urllib.error.HTTPError as error:
            last_error = f"HTTP {error.code}"
            if error.code not in (429, 500, 502, 503, 504):
                break
        except (urllib.error.URLError, TimeoutError) as error:
            last_error = type(error).__name__
        time.sleep(5)
    raise RuntimeError(f"OpenAI request failed ({last_error})")


# endregion
# region validation and rendering


def validate(notes, expected_prs, allow_breaking, api_removals=(), word_count=None):
    """Return the problems with `notes`. An empty list means they can be published."""
    problems = []
    if not isinstance(notes, dict) or not {"highlights", "upgrade_notes", "items"} <= set(notes):
        return ["the response does not follow the schema"]

    cited, texts = set(), []
    for note in notes["upgrade_notes"]:
        if not note["prs"]:
            problems.append(f"upgrade note without a pull request: {note['change'][:60]!r}")
        if note["type"] not in UPGRADE_TYPE_KEYS:
            problems.append(f"unknown upgrade note type {note['type']!r}")
        if NO_ACTION.match(note["what_to_do"]):
            problems.append(f"upgrade note without an action, move it to the entries: {note['change'][:60]!r}")
        cited.update(note["prs"])
        texts += [note["change"], note["what_to_do"]]
    for item in notes["items"]:
        if item["section"] not in SECTION_KEYS:
            problems.append(f"unknown section {item['section']!r}")
        if not item["prs"]:
            problems.append(f"entry without a pull request: {item['text'][:60]!r}")
        cited.update(item["prs"])
        texts += [item["text"], item["group"] or ""]
    texts += notes["highlights"]

    entry_prs = [n for item in notes["items"] if item["section"] != "internal" for n in item["prs"]]
    repeated = sorted({n for n in entry_prs if entry_prs.count(n) > 1})
    if repeated:
        problems.append("pull requests cited by more than one entry, merge those entries: "
                        + ", ".join(f"#{n}" for n in repeated))
    binary_text = " ".join(n["change"] for n in notes["upgrade_notes"] if n["type"] == "binary_change")
    undisclosed = sorted({
        simple_name(r["class"]) for r in api_removals
        if not re.search(rf"\b{re.escape(simple_name(r['class']))}\b", binary_text)
    })
    if undisclosed:
        problems.append("public API removed or changed without a binary_change upgrade note naming it: "
                        + ", ".join(undisclosed))
    for item in notes["items"]:
        if item["section"] != "internal" and len(item["text"].split()) > ENTRY_WORD_CAP:
            problems.append(f"entry over {ENTRY_WORD_CAP} words, shorten it: {item['text'][:60]!r}")
    for note in notes["upgrade_notes"]:
        if len(f"{note['change']} {note['what_to_do']}".split()) > UPGRADE_NOTE_WORD_CAP:
            problems.append(f"upgrade note over {UPGRADE_NOTE_WORD_CAP} words, shorten it: {note['change'][:60]!r}")
    words = (word_count or public_words)(notes)
    if words > WORD_CEILING:
        problems.append(f"the notes are {words} words outside the upgrade table and internal section; keep "
                        f"them under {WORD_CEILING} by merging related entries; keep every upgrade note")

    missing = sorted(set(expected_prs) - cited)
    unknown = sorted(cited - set(expected_prs))
    if missing:
        problems.append("pull requests missing from the notes: " + ", ".join(f"#{n}" for n in missing))
    if unknown:
        problems.append("pull requests that are not part of this release: " + ", ".join(f"#{n}" for n in unknown))

    for text in texts:
        for pattern, reason in BANNED_PATTERNS:
            match = pattern.search(text)
            if match:
                problems.append(f"{reason}: {text[:80]!r}")
        if not allow_breaking and re.search(r"\bbreaking\b", text, re.I):
            problems.append(f"'breaking' without a {BREAKING_LABEL} label: {text[:80]!r}")
    if not notes["highlights"]:
        problems.append("no highlights")
    return problems


def public_words(notes):
    """Words a reader sees outside the upgrade table and the internal section, counting each PR link as one."""
    texts = list(notes["highlights"])
    for item in notes["items"]:
        if item["section"] != "internal":
            texts += [item["text"], item["group"] or "", " ".join("#" for _ in item["prs"])]
    return sum(len(text.split()) for text in texts)


def readable_words(markdown):
    """Words a reader sees in rendered notes: no collapsed internal section, links read as their text."""
    text = re.sub(r"<details>.*?</details>|<!--.*?-->|^\*\*Full Changelog\*\*.*$", "", markdown, flags=re.S | re.M)
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"https?://\S+", "", text)
    text = re.sub(r"[|#*`>-]+", " ", text)
    return len(text.split())


def pr_links(repo, numbers):
    return ", ".join(f"[#{n}](https://github.com/{repo}/pull/{n})" for n in numbers)


def table_cell(text):
    return text.replace("|", "\\|").replace("\n", " ").strip()


def release_prefix(body):
    """The banner the release workflow puts above the notes, kept verbatim."""
    indexes = [body.find(MARKER), body.find(GENERATED_MARKER)]
    heading = re.search(r"^## ", body, re.M)
    if heading:
        indexes.append(heading.start())
    indexes = [i for i in indexes if i >= 0]
    return body[: min(indexes)].rstrip() + "\n\n" if indexes else ""


def render(notes, repo, tag, previous, prefix, contributors):
    out = [prefix + MARKER, "", "## Highlights", ""]
    out += [f"- {line}" for line in notes["highlights"]] if len(notes["highlights"]) > 1 else notes["highlights"]
    out.append("")

    if notes["upgrade_notes"]:
        out += ["## Upgrade notes", "", "| Type | Change | What to do |", "|---|---|---|"]
        titles = dict(UPGRADE_TYPES)
        ordered = sorted(notes["upgrade_notes"], key=lambda note: UPGRADE_TYPE_KEYS.index(note["type"]))
        for note in ordered:
            change = f"{table_cell(note['change'])} ({pr_links(repo, note['prs'])})"
            out.append(f"| {titles[note['type']]} | {change} | {table_cell(note['what_to_do'])} |")
        out.append("")

    for key, title in SECTIONS:
        items = [item for item in notes["items"] if item["section"] == key]
        if not items:
            continue
        internal = key == "internal"
        out += ["<details>", f"<summary>{title}</summary>", ""] if internal else [f"## {title}", ""]
        groups = list(dict.fromkeys(item["group"] for item in items))
        for group in groups:
            if group:
                out += [f"### {group}", ""]
            for item in [i for i in items if i["group"] == group]:
                out.append(f"- {item['text']} ({pr_links(repo, item['prs'])})")
            out.append("")
        if internal:
            out += ["</details>", ""]

    if contributors:
        out += ["Thanks to " + ", ".join(f"@{login}" for login in contributors) + ".", ""]
    out.append(f"**Full Changelog**: https://github.com/{repo}/compare/{previous}...{tag}")
    return "\n".join(out) + "\n"


# endregion
# region orchestration


def set_output(key, value):
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with open(path, "a") as handle:
            handle.write(f"{key}={value}\n")


def write_summary(markdown):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a") as handle:
            handle.write("## Proposed release notes\n\n" + markdown + "\n")


def generate(facts, expected_prs, allow_breaking, ask, word_count=None):
    """Ask for notes, and once more with the problems listed if validation fails."""
    messages = [{"role": "user", "content": json.dumps(facts)}]
    problems = []
    for attempt in range(2):
        notes = ask(messages)
        problems = validate(notes, expected_prs, allow_breaking, facts.get("public_api_removals", ()), word_count)
        if not problems:
            return notes
        print(f"Attempt {attempt + 1} failed validation: {problems}", file=sys.stderr)
        messages += [
            {"role": "assistant", "content": json.dumps(notes)},
            {"role": "user", "content": "Fix these problems and answer again:\n- " + "\n- ".join(problems)},
        ]
    raise ValueError("the notes did not pass validation: " + "; ".join(problems))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("tag")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY"))
    parser.add_argument("--previous", help="previous release tag; defaults to the one before TAG")
    parser.add_argument("--out", required=True, help="where to write the new notes")
    parser.add_argument("--original", help="where to save the current notes")
    parser.add_argument("--skip-if-cleaned", action="store_true", help="do nothing if the notes were already rewritten")
    parser.add_argument("--dump-facts", help="write the facts sent to the model and stop")
    parser.add_argument("--llm-response", help="use this JSON file instead of calling the model")
    args = parser.parse_args(argv)

    if not TAG_RE.match(args.tag):
        sys.exit(f"Unexpected tag {args.tag!r}")
    if not args.repo:
        sys.exit("Set --repo or GITHUB_REPOSITORY")

    release = json.loads(run(["gh", "release", "view", args.tag, "--repo", args.repo, "--json", "body,isDraft"]))
    if release["isDraft"]:
        print("Draft release, nothing to do.")
        set_output("generated", "false")
        return 0
    body = release["body"] or ""
    if args.original:
        with open(args.original, "w") as handle:
            handle.write(body)
    if args.skip_if_cleaned and MARKER in body:
        print("The notes were already rewritten.")
        set_output("generated", "false")
        return 0

    previous = args.previous or previous_tag(args.tag, list_tags())
    if not previous:
        sys.exit(f"No release before {args.tag}")
    facts, prs, contributors = collect_facts(args.repo, args.tag, previous)
    expected = [pr["number"] for pr in prs]
    if not expected:
        print("No pull requests in this release, nothing to do.")
        set_output("generated", "false")
        return 0
    print(f"{args.tag}: {len(expected)} pull requests since {previous}")
    if args.dump_facts:
        with open(args.dump_facts, "w") as handle:
            json.dump(facts, handle, indent=2)
        return 0

    allow_breaking = any(BREAKING_LABEL in pr["labels"] for pr in prs)
    if args.llm_response:
        with open(args.llm_response) as handle:
            canned = json.load(handle)
        ask = lambda messages: canned
    else:
        api_key, model = os.environ.get("OPENAI_API_KEY"), os.environ.get("OPENAI_MODEL")
        if not api_key or not model:
            sys.exit("Set OPENAI_API_KEY and OPENAI_MODEL")
        with open(STYLE_PATH) as handle:
            system = handle.read()
        ask = lambda messages: call_openai(system, messages, model, api_key)

    # The budget applies to what readers see outside the upgrade table: headings and contributors
    # included, banner excluded.
    word_count = lambda notes: readable_words(
        render({**notes, "upgrade_notes": []}, args.repo, args.tag, previous, "", contributors))
    notes = generate(facts, expected, allow_breaking, ask, word_count)
    rendered = render(notes, args.repo, args.tag, previous, release_prefix(body), contributors)
    with open(args.out, "w") as handle:
        handle.write(rendered)
    write_summary(rendered)
    set_output("generated", "true")
    return 0


# endregion

if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RuntimeError, ValueError) as error:
        sys.exit(f"error: {error}")
