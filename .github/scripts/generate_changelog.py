#!/usr/bin/env python3
"""Generate a clean Markdown changelog for a PT Music GitHub release.

Uses the official GitHub Copilot CLI (`@github/copilot -p ... -s`) when
`COPILOT_GITHUB_TOKEN` is set. Exits non-zero on any failure, timeout, missing
token, or quota/credit error so the caller falls back cleanly to GitHub's
native `--generate-notes`.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys

MAX_COMMIT_CHARS = 12_000
MAX_COMMITS = 120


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


def collect_commits(prev_tag: str) -> str:
    rev_range = f"{prev_tag}..HEAD" if prev_tag else "HEAD"
    raw = git_output(
        "log",
        rev_range,
        "--no-merges",
        f"--max-count={MAX_COMMITS}",
        "--pretty=format:- %s (%h)",
    )
    if not raw:
        return ""
    if len(raw) > MAX_COMMIT_CHARS:
        raw = raw[:MAX_COMMIT_CHARS].rsplit("\n", 1)[0] + "\n- …(additional commits omitted)"
    return raw


def build_prompt(tag: str, prev_tag: str, commits: str, is_hotfix: bool) -> str:
    kind = "hotfix release" if is_hotfix else "release"
    span = f"since {prev_tag}" if prev_tag else "in this release"
    return (
        f"Write concise, user-facing Markdown release notes for PT Music {kind} {tag} "
        f"based strictly on the git commits {span}.\n"
        "Rules:\n"
        "- Group changes under short Markdown headings (e.g. `### Features`, "
        "`### Improvements`, `### Fixes`). Omit empty sections.\n"
        "- Rewrite commit subjects into clear, friendly bullet points for users.\n"
        "- Do NOT invent features or claims that are not in the commit list.\n"
        "- Ignore pure version-bump, formatting, or CI-only commits unless nothing else exists.\n"
        "- Do NOT wrap the whole response in a code fence or add conversational preamble.\n\n"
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
        print("No commits found for changelog generation; falling back.", file=sys.stderr)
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
