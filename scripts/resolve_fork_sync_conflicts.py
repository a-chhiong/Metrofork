#!/usr/bin/env python3
"""Resolve safe upstream sync conflicts without dropping either side."""
from difflib import SequenceMatcher
import fnmatch
from pathlib import Path
import re
import subprocess
import sys

FORK_OWNED_PATTERNS = (
    "README.md",
    "docs/install/android.md",
    ".github/ISSUE_TEMPLATE/*.yml",
    ".github/workflows/fork-*.yml",
    "fastlane/metadata/android/*/*.txt",
    "shared/src/commonMain/composeResources/values/strings.xml",
    "scripts/sync_fork_strings.py",
    "scripts/resolve_fork_sync_conflicts.py",
)

BRAND_REPLACEMENTS = (
    ("MetrolistGroup/Metrolist", "a-chhiong/Metrofork"),
    ("github-releases-metrolist-v1", "github-releases-a-chhiong-metrofork-v1"),
    ("metrolist-backup", "metrofork-backup"),
    ("Metrolist-Desktop/${", "Metrofork-Desktop/${"),
)
BRAND_WORD = re.compile(r"(?<![A-Za-z0-9_\\/])Metrolist\b(?!(?:\.(?:exe|apk|bin)|-[A-Za-z]+-|[\\/]))")
COMMENT_PREFIXES = ("//", "/*", "*", "<!--", "#")


def git(*args: str) -> subprocess.CompletedProcess[bytes]:
    return subprocess.run(
        ["git", *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def is_fork_owned(path: str) -> bool:
    return any(fnmatch.fnmatch(path, pattern) for pattern in FORK_OWNED_PATTERNS)


def apply_brand_line(line: str) -> str:
    if line.lstrip().startswith(COMMENT_PREFIXES):
        return line
    for old, new in BRAND_REPLACEMENTS:
        line = line.replace(old, new)
    return BRAND_WORD.sub("Metrofork", line)


def apply_brand_text(text: str) -> str:
    merged = []
    for line in text.splitlines(keepends=True):
        body = line.rstrip("\r\n")
        merged.append(apply_brand_line(body) + line[len(body) :])
    return "".join(merged)


def is_branding_only(base_text: str, ours_text: str) -> bool:
    base_lines = base_text.splitlines()
    ours_lines = ours_text.splitlines()
    matcher = SequenceMatcher(None, base_lines, ours_lines, autojunk=False)
    changed = False
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == "equal":
            continue
        if tag != "replace" or i2 - i1 != j2 - j1:
            return False
        for old, new in zip(base_lines[i1:i2], ours_lines[j1:j2]):
            if old == new:
                continue
            if apply_brand_line(old) != new:
                return False
            changed = True
    return changed


def resolve_branding(path: str) -> bool:
    base = git("show", f":1:{path}").stdout.decode("utf-8")
    ours = git("show", f":2:{path}").stdout.decode("utf-8")
    theirs = git("show", f":3:{path}").stdout.decode("utf-8")
    if not is_branding_only(base, ours):
        return False
    resolved = apply_brand_text(theirs)
    if "<<<<<<< " in resolved or ">>>>>>> " in resolved:
        return False
    Path(path).write_bytes(resolved.encode("utf-8"))
    return True


def resolve_additive(path: str) -> tuple[bool, str]:
    git("checkout", "--conflict=diff3", "--", path)
    raw = Path(path).read_bytes()
    text = raw.decode("utf-8")
    eol = "\r\n" if "\r\n" in text else "\n"
    lines = text.splitlines(keepends=True)
    out: list[str] = []
    index = 0
    resolved_any = False

    while index < len(lines):
        line = lines[index]
        if not line.startswith("<<<<<<< "):
            out.append(line)
            index += 1
            continue

        start = index
        index += 1
        ours_lines: list[str] = []
        while index < len(lines) and not lines[index].startswith(("||||||| ", "=======")):
            ours_lines.append(lines[index])
            index += 1

        base_lines: list[str] = []
        if index < len(lines) and lines[index].startswith("||||||| "):
            index += 1
            while index < len(lines) and not lines[index].startswith("======="):
                base_lines.append(lines[index])
                index += 1

        if index >= len(lines) or not lines[index].startswith("======="):
            return False, f"malformed conflict block at line {start + 1}"
        index += 1

        theirs_lines: list[str] = []
        while index < len(lines) and not lines[index].startswith(">>>>>>> "):
            theirs_lines.append(lines[index])
            index += 1
        if index >= len(lines):
            return False, f"unterminated conflict block at line {start + 1}"
        index += 1

        if any(line.strip() for line in base_lines):
            return False, f"conflicting edits at line {start + 1}"

        combined = ours_lines + theirs_lines
        deduped: list[str] = []
        seen: set[str] = set()
        for conflict_line in combined:
            if conflict_line not in seen:
                seen.add(conflict_line)
                deduped.append(conflict_line)

        nonblank = [conflict_line for conflict_line in deduped if conflict_line.strip()]
        if nonblank and all(conflict_line.strip().startswith("import ") for conflict_line in nonblank):
            imports = sorted({conflict_line.strip() for conflict_line in nonblank})
            out.extend(import_line + eol for import_line in imports)
        else:
            out.extend(deduped)
        resolved_any = True

    if not resolved_any:
        return False, "no conflict blocks found"
    Path(path).write_bytes("".join(out).encode("utf-8"))
    return True, ""


def resolve_file(path: str) -> tuple[bool, str]:
    try:
        git("cat-file", "-e", f"HEAD:{path}")
    except subprocess.CalledProcessError:
        git("rm", "-q", "--", path)
        print(f"Kept {path} removed on the fork.")
        return True, ""

    if is_fork_owned(path):
        git("checkout", "--ours", "--", path)
        git("add", "--", path)
        print(f"Kept fork version of {path}.")
        return True, ""

    if resolve_branding(path):
        git("add", "--", path)
        print(f"Rebranded upstream version of {path}.")
        return True, ""

    if Path(path).is_file():
        resolved, reason = resolve_additive(path)
        if resolved:
            git("add", "--", path)
            print(f"Merged additive changes in {path}.")
            return True, ""
        if reason:
            git("checkout", "--conflict=merge", "--", path)
            return False, reason

    return False, "conflict needs manual resolution"


def main() -> int:
    conflicts = git("diff", "--name-only", "--diff-filter=U").stdout.decode("utf-8").splitlines()
    unresolved: list[str] = []
    for path in conflicts:
        try:
            resolved, reason = resolve_file(path)
        except (OSError, UnicodeDecodeError, subprocess.CalledProcessError) as error:
            resolved, reason = False, str(error)
        if not resolved:
            unresolved.append(f"{path}: {reason}" if reason else path)
            print(f"Could not resolve {path}: {reason}", file=sys.stderr)

    if unresolved:
        print("Unresolved merge conflicts:", file=sys.stderr)
        for entry in unresolved:
            print(f"  {entry}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
