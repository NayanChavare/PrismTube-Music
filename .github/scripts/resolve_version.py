#!/usr/bin/env python3
"""Resolves monotonic Android versionCode, versionName, betaSuffix, and tag for PrismTube Music.

Supports:
  - Standard releases: v3.5.2
  - Prereleases: v3.5.2-alpha1, v3.5.2-beta1, v3.5.2-rc1
  - Hotfix releases (4-part or suffixed): v3.5.2.1, v3.5.2-hotfix1, v3.5.2-hf1, v3.5.2-patch1
  - Auto-incrementing 4-part hotfixes from build.gradle.kts when release_type == "hotfix" and version is empty.
"""

import argparse
import os
import re
import sys

HOTFIX_RE = re.compile(r"^(?:hotfix|hf|patch)(\d*)$", re.IGNORECASE)
PRERELEASE_RE = re.compile(r"^[A-Za-z0-9._-]+$")
BASE_VER_RE = re.compile(r"^\d+(?:\.\d+){1,3}$")


def prerelease_offset(token: str) -> int:
    m = re.search(r"(\d+)$", token)
    num = int(m.group(1)) if m else 1
    low = token.lower()
    if low.startswith("rc"):
        return 80 + min(num, 18)
    if low.startswith("beta"):
        return 20 + min(num, 59)
    if low.startswith("alpha"):
        return min(num, 19)
    return 10 + min(num, 69)


def derive_auto_hotfix(current_name: str) -> str:
    base = current_name.strip().lstrip("vV").split("-", 1)[0]
    parts = [p for p in base.split(".") if p]
    if len(parts) == 3 and all(p.isdigit() for p in parts):
        return f"{parts[0]}.{parts[1]}.{parts[2]}.1"
    if len(parts) >= 4 and all(p.isdigit() for p in parts[:4]):
        return f"{parts[0]}.{parts[1]}.{parts[2]}.{int(parts[3]) + 1}"
    raise ValueError(f"Cannot derive hotfix version from '{current_name}'; specify version explicitly.")


def resolve_release(
    raw_version: str,
    release_type: str = "standard",
    current_name: str = "",
    current_code: int = 0,
    is_prerelease: bool = False,
) -> dict[str, str | int | bool]:
    ver = raw_version.strip().lstrip("vV")
    if not ver:
        if release_type != "hotfix":
            raise ValueError("Version input is required for standard releases.")
        ver = derive_auto_hotfix(current_name)

    if "-" in ver:
        base_str, rest = ver.split("-", 1)
    else:
        base_str, rest = ver, ""

    if not BASE_VER_RE.match(base_str):
        raise ValueError(f"Invalid version '{ver}'. Expected e.g. '3.5.2', '3.5.2.1', or '3.5.2-hotfix1'.")

    parts = [int(p) for p in base_str.split(".")]
    while len(parts) < 3:
        parts.append(0)
    major, minor, patch = parts[0], parts[1], parts[2]
    if not (0 <= minor <= 99 and 0 <= patch <= 99):
        raise ValueError(f"Minor ({minor}) and patch ({patch}) must each be within 0..99.")

    tokens = [t for t in rest.split("-") if t] if rest else []
    hotfix_num = 0
    hotfix_label = ""
    pre_tokens: list[str] = []

    if len(parts) >= 4:
        hotfix_num = parts[3]
        if not (1 <= hotfix_num <= 9):
            raise ValueError(f"4th version segment '{hotfix_num}' must be between 1 and 9.")
        version_name = ".".join(str(p) for p in parts[:4])
        pre_tokens = tokens
    else:
        version_name = ".".join(str(p) for p in parts[:3]) if len(base_str.split(".")) >= 3 else base_str
        for tok in tokens:
            m = HOTFIX_RE.match(tok)
            if m and not hotfix_label:
                hotfix_num = int(m.group(1)) if m.group(1) else 1
                if not (1 <= hotfix_num <= 9):
                    raise ValueError(f"Hotfix number in '{tok}' must be between 1 and 9.")
                hotfix_label = tok.lower()
            else:
                pre_tokens.append(tok)

    if pre_tokens and not is_prerelease:
        is_prerelease = any(
            not HOTFIX_RE.match(t) and PRERELEASE_RE.match(t) for t in pre_tokens
        )

    suffix_tokens = ([hotfix_label] if hotfix_label else []) + pre_tokens
    beta_suffix = "-".join(suffix_tokens)
    offset = prerelease_offset(pre_tokens[-1]) if pre_tokens else 99

    formula_code = major * 10_000_000 + minor * 100_000 + patch * 1_000 + hotfix_num * 100 + offset
    version_code = max(10, current_code + 1, formula_code)
    tag = f"v{version_name}-{beta_suffix}" if beta_suffix else f"v{version_name}"
    is_hotfix = release_type == "hotfix" or hotfix_num > 0

    return {
        "version": f"{version_name}-{beta_suffix}" if beta_suffix else version_name,
        "version_name": version_name,
        "version_code": version_code,
        "beta_suffix": beta_suffix,
        "tag": tag,
        "is_hotfix": is_hotfix,
        "is_prerelease": is_prerelease,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--current-version", default="")
    parser.add_argument("--current-code", type=int, default=0)
    args = parser.parse_args()

    try:
        meta = resolve_release(
            raw_version=os.environ.get("INPUT_VERSION", ""),
            release_type=os.environ.get("INPUT_RELEASE_TYPE", "standard").strip().lower() or "standard",
            current_name=args.current_version or os.environ.get("CURRENT_NAME", ""),
            current_code=args.current_code or int(os.environ.get("CURRENT_CODE", "0") or 0),
            is_prerelease=os.environ.get("INPUT_PRERELEASE", "").strip().lower() == "true",
        )
    except ValueError as err:
        print(f"ERROR: {err}", file=sys.stderr)
        return 1

    gh_out = os.environ.get("GITHUB_OUTPUT")
    lines = [
        f"version={meta['version']}",
        f"version_name={meta['version_name']}",
        f"version_code={meta['version_code']}",
        f"beta_suffix={meta['beta_suffix']}",
        f"tag={meta['tag']}",
        f"is_hotfix={'true' if meta['is_hotfix'] else 'false'}",
        f"is_prerelease={'true' if meta['is_prerelease'] else 'false'}",
    ]
    if gh_out:
        with open(gh_out, "a", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
    print(" ".join(lines))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
