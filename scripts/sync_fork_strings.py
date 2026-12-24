#!/usr/bin/env python3
"""Restore base string resources dropped during upstream -X ours merges."""
import argparse
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree


DEFAULT_UPSTREAM_REF = "upstream/main"
DEFAULT_STRINGS_PATH = "shared/src/commonMain/composeResources/values/strings.xml"


def parse_entries(xml_text: str) -> dict[tuple[str, str], ElementTree.Element]:
    root = ElementTree.fromstring(xml_text)
    entries: dict[tuple[str, str], ElementTree.Element] = {}
    for child in root:
        name = child.attrib.get("name")
        if name:
            entries[(child.tag, name)] = child
    return entries


def extract_raw_blocks(upstream_text: str) -> dict[tuple[str, str], str]:
    pattern = re.compile(
        r"^[ \t]*<(string|plurals|string-array)\b[^>]*\bname=\"([^\"]+)\"[^>]*?(?:/>|>.*?</\1>)[ \t]*$",
        re.MULTILINE | re.DOTALL,
    )
    blocks: dict[tuple[str, str], str] = {}
    for match in pattern.finditer(upstream_text):
        key = (match.group(1), match.group(2))
        if key not in blocks:
            blocks[key] = match.group(0)
    return blocks


def format_fallback(element: ElementTree.Element) -> str:
    raw = ElementTree.tostring(element, encoding="unicode").strip()
    lines = [f"    {line}" for line in raw.splitlines()]
    return "\n".join(lines)


def sync_strings(upstream_ref: str, strings_path: str) -> int:
    repo_root = Path(__file__).resolve().parents[1]
    local_file = repo_root / strings_path
    git_path = Path(strings_path).as_posix()

    upstream_bytes = subprocess.check_output(
        ["git", "show", f"{upstream_ref}:{git_path}"],
        cwd=repo_root,
    )
    upstream_text = upstream_bytes.decode("utf-8").replace("\r\n", "\n")
    local_bytes = local_file.read_bytes()
    eol = "\r\n" if b"\r\n" in local_bytes else "\n"
    local_text = local_bytes.decode("utf-8").replace("\r\n", "\n")

    upstream_entries = parse_entries(upstream_text)
    local_entries = parse_entries(local_text)

    missing_keys = [key for key in upstream_entries if key not in local_entries]
    if not missing_keys:
        print(f"No missing keys in {git_path} compared to {upstream_ref}.")
        return 0

    raw_blocks = extract_raw_blocks(upstream_text)
    restored_blocks = [
        raw_blocks[key] if key in raw_blocks else format_fallback(upstream_entries[key])
        for key in missing_keys
    ]

    closing_tag = "</resources>"
    idx = local_text.rfind(closing_tag)
    if idx == -1:
        raise ValueError(f"Missing {closing_tag} in {local_file}")

    insertion = "\n".join(restored_blocks) + "\n"
    updated_text = local_text[:idx] + insertion + local_text[idx:]
    # Validate XML before writing.
    ElementTree.fromstring(updated_text)
    local_file.write_bytes(updated_text.replace("\n", eol).encode("utf-8"))

    names = ", ".join(name for _, name in missing_keys)
    print(f"Restored {len(missing_keys)} missing key(s) in {git_path}: {names}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--upstream-ref",
        default=DEFAULT_UPSTREAM_REF,
        help=f"Git ref to compare against (default: {DEFAULT_UPSTREAM_REF})",
    )
    parser.add_argument(
        "--strings-path",
        default=DEFAULT_STRINGS_PATH,
        help=f"Path to base strings.xml (default: {DEFAULT_STRINGS_PATH})",
    )
    args = parser.parse_args()
    try:
        return sync_strings(args.upstream_ref, args.strings_path)
    except (OSError, subprocess.CalledProcessError, ElementTree.ParseError, ValueError) as error:
        print(f"Failed to sync strings: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
