#!/usr/bin/env python3
"""Check gradle/libs.versions.toml against latest Google Maven & Maven Central releases."""

from __future__ import annotations

import pathlib
import re
import sys
import tomllib
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2"
MAVEN_CENTRAL = "https://repo1.maven.org/maven2"

PLUGIN_COORDS: dict[str, tuple[str, str]] = {
    "com.android.application": ("com.android.tools.build", "gradle"),
    "org.jetbrains.kotlin.plugin.compose": ("org.jetbrains.kotlin", "kotlin-gradle-plugin"),
    "org.jetbrains.kotlin.plugin.serialization": ("org.jetbrains.kotlin", "kotlin-gradle-plugin"),
}

GOOGLE_PREFIXES = ("androidx.", "com.android.", "com.google.")
PRERELEASE_RE = re.compile(r"(alpha|beta|rc|dev|snapshot|m\d)", re.IGNORECASE)


def fetch_versions(group: str, artifact: str) -> list[str]:
    repos = (GOOGLE_MAVEN, MAVEN_CENTRAL) if group.startswith(GOOGLE_PREFIXES) else (MAVEN_CENTRAL, GOOGLE_MAVEN)
    path = f"{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    last_err: Exception | None = None
    for base in repos:
        try:
            with urllib.request.urlopen(f"{base}/{path}", timeout=10) as resp:
                root = ET.fromstring(resp.read())
            versions = [v.text for v in root.findall(".//version") if v.text]
            if versions:
                return versions
        except (urllib.error.URLError, ET.ParseError) as err:
            last_err = err
    raise RuntimeError(f"Could not fetch metadata for {group}:{artifact} ({last_err})")


def main() -> int:
    toml_path = pathlib.Path(__file__).resolve().parent.parent / "gradle" / "libs.versions.toml"
    catalog = tomllib.loads(toml_path.read_text(encoding="utf-8"))
    versions: dict[str, str] = catalog.get("versions", {})

    # Map each version.ref key to one representative (group, artifact) coordinate.
    targets: dict[str, tuple[str, str]] = {}
    for entry in catalog.get("plugins", {}).values():
        ref = entry.get("version", {}).get("ref") if isinstance(entry, dict) else None
        plugin_id = entry.get("id") if isinstance(entry, dict) else None
        if ref and ref not in targets and plugin_id in PLUGIN_COORDS:
            targets[ref] = PLUGIN_COORDS[plugin_id]

    for entry in catalog.get("libraries", {}).values():
        if not isinstance(entry, dict):
            continue
        ver = entry.get("version")
        ref = ver.get("ref") if isinstance(ver, dict) else None
        group, name = entry.get("group"), entry.get("name")
        if ref and ref not in targets and group and name:
            targets[ref] = (group, name)

    outdated = 0
    print(f"{'KEY':18} {'CURRENT':12} {'LATEST STABLE':14} {'LATEST PRE-RELEASE':20} STATUS")
    print("-" * 82)
    for key, current in versions.items():
        coord = targets.get(key)
        if not coord:
            print(f"{key:18} {current:12} {'-':14} {'-':20} SKIPPED (no artifact)")
            continue
        group, artifact = coord
        try:
            all_versions = fetch_versions(group, artifact)
            stable = [v for v in all_versions if not PRERELEASE_RE.search(v)]
            latest_stable = stable[-1] if stable else all_versions[-1]
            latest_any = all_versions[-1]
            pre = latest_any if latest_any != latest_stable else "-"
            if current == latest_stable:
                status = "OK"
            else:
                status = f"UPDATE -> {latest_stable}"
                outdated += 1
            print(f"{key:18} {current:12} {latest_stable:14} {pre:20} {status}")
        except Exception as err:
            print(f"{key:18} {current:12} {'ERROR':14} {'-':20} {err}")

    return 1 if ("--strict" in sys.argv and outdated > 0) else 0


if __name__ == "__main__":
    raise SystemExit(main())
