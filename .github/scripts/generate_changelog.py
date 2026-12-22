#!/usr/bin/env python3
"""Generate a clean, user-facing Markdown changelog for a PT Music GitHub release.

Filters out CI/workflow, build, docs, version-bump, and meta commits (like
changelog-generator updates) before invoking the official GitHub Copilot CLI
(`@github/copilot -p ... -s`). Exits non-zero on any failure, timeout, missing
token, or quota/credit error so the caller falls back cleanly to GitHub's
native `--generate-notes`.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys

MAX_COMMIT_CHARS = 24_000
MAX_COMMITS = 120

META_PATH_PATTERNS = (
    re.compile(r"^\.github/"),
    re.compile(r"^docs/"),
    re.compile(r"^fastlane/"),
    re.compile(r"^gradle/wrapper/"),
    re.compile(r"\.md$", re.IGNORECASE),
    re.compile(r"^(LICENSE|NOTICE|\.gitignore|\.gitattributes|gradlew|gradlew\.bat)$", re.IGNORECASE),
)

META_SUBJECT_PATTERNS = (
    re.compile(r"^(ci|chore|build|docs|style|test|release)(\([^)]*\))?!?:", re.IGNORECASE),
    re.compile(r"\b(bump version|release hotfix|prepare release|version bump)\b", re.IGNORECASE),
    re.compile(r"\b(copilot|changelog generator|generate_changelog|github actions?|release workflow)\b", re.IGNORECASE),
    re.compile(r"\b(merge branch|merge pull request|dependabot|crowdin|update translations from crowdin)\b", re.IGNORECASE),
    re.compile(r"\bremove unused\b.*\.(jpg|png|md|txt)$", re.IGNORECASE),
)


def git_output(*args: str) -> str:
    res = subprocess.run(
        ["git", *args],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return res.stdout.strip() if res.returncode == 0 else ""


def find_previous_tag(current_tag: str) -> str:
    tags_raw = git_output("tag", "--sort=-creatordate", "--merged", "HEAD")
    for tag in tags_raw.splitlines():
        tag = tag.strip()
        if tag and tag != current_tag:
            return tag
    return ""


def is_meta_only_path(path: str) -> bool:
    return any(pattern.search(path) for pattern in META_PATH_PATTERNS)


def is_user_facing_commit(subject: str, files: list[str]) -> bool:
    cleaned = subject.strip()
    if not cleaned:
        return False
    if any(pattern.search(cleaned) for pattern in META_SUBJECT_PATTERNS):
        return False
    if files and all(is_meta_only_path(path) for path in files):
        return False
    return True


def collect_commits(prev_tag: str) -> str:
    rev_range = f"{prev_tag}..HEAD" if prev_tag else "HEAD"
    sep = "\x1e"
    field_sep = "\x1f"
    raw = git_output(
        "log",
        rev_range,
        "--no-merges",
        f"--max-count={MAX_COMMITS}",
        f"--pretty=format:{sep}%h{field_sep}%s{field_sep}%B{field_sep}",
        "--name-only",
    )
    if not raw:
        return ""

    kept: list[str] = []
    for block in raw.split(sep):
        block = block.strip()
        if not block:
            continue
        parts = block.split(field_sep, 3)
        if len(parts) < 3:
            continue
        sha = parts[0].strip()
        subject = parts[1].strip()
        body = parts[2].strip()
        files = [line.strip() for line in (parts[3] if len(parts) > 3 else "").splitlines() if line.strip()]
        if is_user_facing_commit(subject, files):
            # Strip git trailer lines (e.g. Co-authored-by / Signed-off-by) so Copilot focuses on user-facing details.
            body_lines = [
                line for line in body.splitlines()
                if not re.match(r"^(Co-authored-by|Signed-off-by|Reviewed-by|Acked-by|Change-Id):", line.strip(), re.IGNORECASE)
            ]
            cleaned_body = "\n".join(body_lines).strip()
            kept.append(f"### {sha}\n{cleaned_body or subject}")

    if not kept:
        return ""
    joined = "\n\n".join(kept)
    if len(joined) > MAX_COMMIT_CHARS:
        joined = joined[:MAX_COMMIT_CHARS].rsplit("\n\n", 1)[0] + "\n\n…(additional commits omitted)"
    return joined


def build_prompt(tag: str, prev_tag: str, commits: str, is_hotfix: bool) -> str:
    kind = "hotfix release" if is_hotfix else "release"
    span = f"since {prev_tag}" if prev_tag else "in this release"
    return (
        f"Write concise, listener-facing Markdown release notes for the PT Music Android app "
        f"{kind} {tag}, strictly from the filtered user-facing commits {span}.\n"
        "Strict rules:\n"
        "- Group changes under short Markdown headings: `### New`, `### Improvements`, `### Fixes`. Omit empty sections.\n"
        "- Write from a user's perspective in plain, everyday English (1 short line per bullet).\n"
        "- Merge related commits into a single clear bullet instead of repeating similar items.\n"
        "- Do NOT mention CI/CD, GitHub Actions, Copilot, changelog generation, release workflows, "
        "version bumps, tests, build scripts, dead-code cleanup, internal refactors, or commit hashes.\n"
        "- Do NOT mention internal file, class, or function names (e.g., MainViewModel, LibraryCache, OkHttp).\n"
        "- Do NOT invent features or claims that are not backed by the commit list.\n"
        "- Do NOT wrap the response in a code fence or include any intro/outro text.\n\n"
        f"Commits:\n{commits}\n"
    )


def looks_valid(text: str) -> bool:
    cleaned = text.strip()
    if len(cleaned) < 20:
        return False
    first_line = cleaned.splitlines()[0].strip().lower()
    error_prefixes = ("error:", "failed", "unauthorized", "rate limit", "quota", "insufficient")
    if any(first_line.startswith(prefix) for prefix in error_prefixes):
        return False
    return True


def strip_outer_fence(text: str) -> str:
    cleaned = text.strip()
    if cleaned.startswith("```") and cleaned.endswith("```"):
        lines = cleaned.splitlines()
        if len(lines) >= 3:
            cleaned = "\n".join(lines[1:-1]).strip()
    return cleaned


def run_copilot_cli(prompt: str, token: str) -> str | None:
    if not token:
        print("COPILOT_GITHUB_TOKEN not set; falling back.", file=sys.stderr)
        return None
    copilot = shutil.which("copilot")
    if not copilot:
        print("Copilot CLI not installed; falling back.", file=sys.stderr)
        return None
    env = os.environ.copy()
    env["COPILOT_GITHUB_TOKEN"] = token
    try:
        res = subprocess.run(
            [copilot, "-p", prompt, "-s"],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=120,
            check=False,
        )
    except (subprocess.TimeoutExpired, OSError) as exc:
        print(f"Copilot CLI failed ({exc}); falling back.", file=sys.stderr)
        return None
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip().splitlines()
        summary = detail[0] if detail else f"exit code {res.returncode}"
        print(f"Copilot CLI returned error ({summary}); falling back.", file=sys.stderr)
        return None
    text = strip_outer_fence(res.stdout)
    if not looks_valid(text):
        print("Copilot CLI returned empty or invalid notes; falling back.", file=sys.stderr)
        return None
    return text


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate release changelog via GitHub Copilot CLI.")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--is-hotfix", default="false")
    args = parser.parse_args()

    prev_tag = find_previous_tag(args.tag)
    commits = collect_commits(prev_tag)
    if not commits:
        print("No user-facing commits found for changelog generation; falling back.", file=sys.stderr)
        return 1

    is_hotfix = args.is_hotfix.lower() == "true"
    prompt = build_prompt(args.tag, prev_tag, commits, is_hotfix)
    copilot_token = os.environ.get("COPILOT_GITHUB_TOKEN", "").strip()

    notes = run_copilot_cli(prompt, copilot_token)
    if notes is None:
        print("Falling back to GitHub generated notes.", file=sys.stderr)
        return 1

    footer = ""
    repo = os.environ.get("GITHUB_REPOSITORY", "").strip()
    if repo and prev_tag:
        footer = f"\n\n**Full Changelog**: https://github.com/{repo}/compare/{prev_tag}...{args.tag}"

    with open(args.output, "w", encoding="utf-8") as fh:
        fh.write(notes.strip() + footer + "\n")

    print(f"Generated changelog via copilot-cli ({prev_tag or 'initial'}..{args.tag}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
