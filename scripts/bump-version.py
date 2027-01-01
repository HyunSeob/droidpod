#!/usr/bin/env python3
"""Check or bump DroidPod's version across Android, tsfunnel, contract, SKILL.md, and MCP Registry."""

import argparse
import json
import pathlib
import re
import sys

SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")


def parse_skill_version(skill_text: str) -> tuple[str, int, str, str]:
    """Return (version, fm_line_index, prefix, suffix) for direct metadata.version in SKILL.md frontmatter."""
    m_fm = re.match(r"^---\n(.*?)\n---\n", skill_text, flags=re.DOTALL)
    if not m_fm:
        raise SystemExit("Could not find YAML frontmatter in SKILL.md")
    lines = m_fm.group(1).split("\n")

    metadata_blocks: list[int] = []
    for i, line in enumerate(lines):
        if not line or line[0] in (" ", "\t") or line.startswith("#"):
            continue
        if re.match(r"""^(?:"metadata"|'metadata'|metadata)\s*:\s*(?:#.*)?$""", line):
            metadata_blocks.append(i)
        elif re.match(r"""^(?:"metadata"|'metadata'|metadata)\s*:""", line):
            raise SystemExit("metadata in SKILL.md frontmatter must be a mapping block")
    if len(metadata_blocks) != 1:
        raise SystemExit(f"Expected 1 top-level metadata block in SKILL.md frontmatter, got {len(metadata_blocks)}")

    start = metadata_blocks[0] + 1
    child_indent: int | None = None
    matches: list[tuple[str, int, str, str]] = []
    for i in range(start, len(lines)):
        line = lines[i]
        stripped = line.lstrip(" \t")
        if not stripped or stripped.startswith("#"):
            continue
        ws = line[: len(line) - len(stripped)]
        if not ws:
            break
        if "\t" in ws:
            raise SystemExit("Tabs are not allowed in SKILL.md frontmatter indentation")
        indent = len(ws)
        if child_indent is None:
            child_indent = indent
        elif indent < child_indent:
            raise SystemExit("Inconsistent indentation in SKILL.md metadata block")
        elif indent > child_indent:
            continue

        m_key = re.match(r"""^([ ]+(?:"version"|'version'|version)\s*:\s*)(.*)$""", line)
        if not m_key:
            continue
        prefix, raw = m_key.group(1), m_key.group(2).rstrip()
        if raw.startswith('"'):
            m_val = re.match(r'^"([^"\\]*)"(\s*(?:#.*)?)$', raw)
            if not m_val:
                raise SystemExit(f"Malformed quoted metadata.version in SKILL.md: {raw!r}")
            matches.append((m_val.group(1), i, prefix + '"', '"' + m_val.group(2)))
        elif raw.startswith("'"):
            m_val = re.match(r"^'([^']*)'(\s*(?:#.*)?)$", raw)
            if not m_val:
                raise SystemExit(f"Malformed quoted metadata.version in SKILL.md: {raw!r}")
            matches.append((m_val.group(1), i, prefix + "'", "'" + m_val.group(2)))
        else:
            m_val = re.match(r"^([^\s#\"']+)(\s*(?:#.*)?)$", raw)
            if not m_val:
                raise SystemExit(f"Malformed metadata.version in SKILL.md: {raw!r}")
            matches.append((m_val.group(1), i, prefix, m_val.group(2)))

    if len(matches) != 1:
        raise SystemExit(f"Expected 1 direct metadata.version in SKILL.md frontmatter, got {len(matches)}")
    return matches[0]


def read_versions(root: pathlib.Path) -> tuple[str, int]:
    manifest_text = (root / "android-app/AndroidManifest.xml").read_text(encoding="utf-8")
    m_code = re.search(r'android:versionCode="(\d+)"', manifest_text)
    m_name = re.search(r'android:versionName="([^"]+)"', manifest_text)
    if not m_code or not m_name:
        raise SystemExit("Could not find android:versionCode / android:versionName in android-app/AndroidManifest.xml")
    version_code = int(m_code.group(1))
    manifest_ver = m_name.group(1)

    mcp_go_text = (root / "tsfunnel/mcp.go").read_text(encoding="utf-8")
    m_server = re.search(r'^const serverVersion = "([^"]+)"', mcp_go_text, flags=re.MULTILINE)
    if not m_server:
        raise SystemExit("Could not find const serverVersion in tsfunnel/mcp.go")
    server_ver = m_server.group(1)

    server_json = json.loads((root / "server.json").read_text(encoding="utf-8"))
    registry_ver = server_json.get("version", "")

    contract_json = json.loads((root / "contract/mcp-initialize.json").read_text(encoding="utf-8"))
    contract_ver = contract_json.get("result", {}).get("serverInfo", {}).get("version", "")

    skill_text = (root / "SKILL.md").read_text(encoding="utf-8")
    skill_ver, _, _, _ = parse_skill_version(skill_text)

    versions = {
        "android-app/AndroidManifest.xml": manifest_ver,
        "tsfunnel/mcp.go": server_ver,
        "server.json": registry_ver,
        "contract/mcp-initialize.json": contract_ver,
        "SKILL.md": skill_ver,
    }
    if len(set(versions.values())) != 1:
        details = ", ".join(f"{k}={v}" for k, v in versions.items())
        raise SystemExit(f"Version mismatch across files: {details}")

    if not SEMVER_RE.match(manifest_ver):
        raise SystemExit(f"Current version is not X.Y.Z semver: {manifest_ver!r}")
    if version_code < 1:
        raise SystemExit(f"Invalid android:versionCode: {version_code}")

    return manifest_ver, version_code


def compute_next_version(old_ver: str, spec: str) -> str:
    major, minor, patch = map(int, old_ver.split("."))
    if spec == "major":
        return f"{major + 1}.0.0"
    if spec == "minor":
        return f"{major}.{minor + 1}.0"
    if spec == "patch":
        return f"{major}.{minor}.{patch + 1}"
    if SEMVER_RE.match(spec):
        return spec
    raise SystemExit(f"Unknown bump spec {spec!r}; expected patch, minor, major, or X.Y.Z")


def replace_once(text: str, pattern: str, replacement: str, label: str, flags: int = 0) -> str:
    updated, count = re.subn(pattern, replacement, text, count=2, flags=flags)
    if count != 1:
        raise SystemExit(f"Expected 1 match for {label}, got {count}")
    return updated


def bump_files(root: pathlib.Path, old_ver: str, new_ver: str, old_code: int, new_code: int) -> list[str]:
    changed: list[str] = []

    manifest_path = root / "android-app/AndroidManifest.xml"
    manifest_text = manifest_path.read_text(encoding="utf-8")
    manifest_text = replace_once(
        manifest_text,
        r'(android:versionCode=")' + re.escape(str(old_code)) + r'(")',
        rf"\g<1>{new_code}\2",
        "android:versionCode in AndroidManifest.xml",
    )
    manifest_text = replace_once(
        manifest_text,
        r'(android:versionName=")' + re.escape(old_ver) + r'(")',
        rf"\g<1>{new_ver}\2",
        "android:versionName in AndroidManifest.xml",
    )
    manifest_path.write_text(manifest_text, encoding="utf-8")
    changed.append("android-app/AndroidManifest.xml")

    mcp_go_path = root / "tsfunnel/mcp.go"
    mcp_go_text = mcp_go_path.read_text(encoding="utf-8")
    mcp_go_text = replace_once(
        mcp_go_text,
        r'(^const serverVersion = ")' + re.escape(old_ver) + r'(")',
        rf"\g<1>{new_ver}\2",
        "serverVersion in tsfunnel/mcp.go",
        flags=re.MULTILINE,
    )
    mcp_go_path.write_text(mcp_go_text, encoding="utf-8")
    changed.append("tsfunnel/mcp.go")

    server_json_path = root / "server.json"
    server_json_text = server_json_path.read_text(encoding="utf-8")
    server_json_text = replace_once(
        server_json_text,
        r'(^\s*"version"\s*:\s*")' + re.escape(old_ver) + r'(")',
        rf"\g<1>{new_ver}\2",
        "version in server.json",
        flags=re.MULTILINE,
    )
    if json.loads(server_json_text).get("version") != new_ver:
        raise SystemExit("server.json JSON validation failed after update")
    server_json_path.write_text(server_json_text, encoding="utf-8")
    changed.append("server.json")

    contract_path = root / "contract/mcp-initialize.json"
    contract_text = contract_path.read_text(encoding="utf-8")
    contract_text = replace_once(
        contract_text,
        r'(^\s*"version"\s*:\s*")' + re.escape(old_ver) + r'(")',
        rf"\g<1>{new_ver}\2",
        "serverInfo.version in contract/mcp-initialize.json",
        flags=re.MULTILINE,
    )
    if json.loads(contract_text).get("result", {}).get("serverInfo", {}).get("version") != new_ver:
        raise SystemExit("contract/mcp-initialize.json JSON validation failed after update")
    contract_path.write_text(contract_text, encoding="utf-8")
    changed.append("contract/mcp-initialize.json")

    skill_path = root / "SKILL.md"
    skill_text = skill_path.read_text(encoding="utf-8")
    m_fm = re.match(r"^(---\n)(.*?)(\n---\n)", skill_text, flags=re.DOTALL)
    if not m_fm:
        raise SystemExit("Could not find YAML frontmatter in SKILL.md")
    found_ver, line_idx, prefix, suffix = parse_skill_version(skill_text)
    if found_ver != old_ver:
        raise SystemExit(f"Expected metadata.version {old_ver!r} in SKILL.md, got {found_ver!r}")
    fm_lines = m_fm.group(2).split("\n")
    fm_lines[line_idx] = f"{prefix}{new_ver}{suffix}"
    skill_text = m_fm.group(1) + "\n".join(fm_lines) + m_fm.group(3) + skill_text[m_fm.end() :]
    skill_path.write_text(skill_text, encoding="utf-8")
    changed.append("SKILL.md")

    main_activity_path = root / "android-app/src/me/hyunseob/droidpod/MainActivity.java"
    if main_activity_path.exists():
        java_text = main_activity_path.read_text(encoding="utf-8")
        method_re = re.compile(r"(private String appVersionName\(\)\s*\{.*?\n    \})", flags=re.DOTALL)
        m = method_re.search(java_text)
        if m and f'"{old_ver}"' in m.group(1):
            updated_method = m.group(1).replace(f'"{old_ver}"', f'"{new_ver}"')
            java_text = java_text[: m.start(1)] + updated_method + java_text[m.end(1) :]
            main_activity_path.write_text(java_text, encoding="utf-8")
            changed.append("android-app/src/me/hyunseob/droidpod/MainActivity.java")

    return changed


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "bump",
        nargs="?",
        help="Bump kind (patch, minor, major) or explicit X.Y.Z version",
    )
    parser.add_argument("--check", action="store_true", help="Only verify version consistency")
    parser.add_argument("--dry-run", action="store_true", help="Compute next version without writing files")
    parser.add_argument("--version-code", type=int, help="Override next Android versionCode")
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    args = parser.parse_args()

    root = pathlib.Path(__file__).resolve().parent.parent
    old_ver, old_code = read_versions(root)

    if args.check:
        if args.json:
            print(json.dumps({"version": old_ver, "version_code": old_code, "tag": f"v{old_ver}"}))
        else:
            print(f"{old_ver} (versionCode {old_code})")
        return

    if not args.bump:
        parser.error("bump argument is required unless --check is set")

    new_ver = compute_next_version(old_ver, args.bump)
    new_code = args.version_code if args.version_code is not None else old_code + 1
    if new_code <= old_code:
        raise SystemExit(f"Next android:versionCode ({new_code}) must be greater than current ({old_code})")

    changed: list[str] = []
    if not args.dry_run:
        changed = bump_files(root, old_ver, new_ver, old_code, new_code)
        verify_ver, verify_code = read_versions(root)
        assert verify_ver == new_ver and verify_code == new_code

    if args.json:
        print(
            json.dumps(
                {
                    "version": new_ver,
                    "version_code": new_code,
                    "tag": f"v{new_ver}",
                    "changed": changed,
                }
            )
        )
    else:
        print(new_ver)


if __name__ == "__main__":
    main()
