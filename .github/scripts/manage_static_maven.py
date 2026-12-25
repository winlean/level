#!/usr/bin/env python3
"""Helper for maintaining a static Maven repository directory (cleanup, delete, index)."""

from __future__ import annotations

import argparse
import hashlib
import html
import shutil
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

CHECKSUM_ALGOS = ("md5", "sha1", "sha256", "sha512")

DEFAULT_COORDINATES = [
    ("com.zxhhyj", "level-api"),
    ("com.zxhhyj", "level-core"),
    ("com.zxhhyj", "level-gradle-plugin"),
    ("com.zxhhyj.level", "com.zxhhyj.level.gradle.plugin"),
]


def artifact_dir(repo_dir: Path, group_id: str, artifact_id: str) -> Path:
    return repo_dir.joinpath(*group_id.split("."), artifact_id)


def write_checksums(file_path: Path) -> None:
    data = file_path.read_bytes()
    for algo in CHECKSUM_ALGOS:
        digest = getattr(hashlib, algo)(data).hexdigest()
        file_path.with_name(f"{file_path.name}.{algo}").write_text(digest, encoding="utf-8")


def remove_with_checksums(file_path: Path) -> None:
    if file_path.exists():
        file_path.unlink()
    for algo in CHECKSUM_ALGOS:
        cs = file_path.with_name(f"{file_path.name}.{algo}")
        if cs.exists():
            cs.unlink()


def prune_empty_parents(path: Path, stop_at: Path) -> None:
    current = path
    while current != stop_at and current.exists():
        if any(current.iterdir()):
            break
        current.rmdir()
        current = current.parent


def update_artifact_metadata(art_dir: Path, group_id: str, artifact_id: str, removed_version: str) -> None:
    metadata_path = art_dir / "maven-metadata.xml"
    remaining_versions = sorted(
        p.name for p in art_dir.iterdir() if p.is_dir() and not p.name.startswith(".")
    )

    if not remaining_versions:
        remove_with_checksums(metadata_path)
        return

    if metadata_path.exists():
        tree = ET.parse(metadata_path)
        root = tree.getroot()
        versioning = root.find("versioning")
        if versioning is not None:
            versions_el = versioning.find("versions")
            if versions_el is not None:
                for v_el in list(versions_el.findall("version")):
                    if v_el.text == removed_version or v_el.text not in remaining_versions:
                        versions_el.remove(v_el)
                existing = [v.text for v in versions_el.findall("version") if v.text]
            else:
                existing = remaining_versions

            if not existing:
                remove_with_checksums(metadata_path)
                return

            latest_el = versioning.find("latest")
            if latest_el is not None:
                latest_el.text = existing[-1]

            release_el = versioning.find("release")
            non_snapshots = [v for v in existing if not v.endswith("-SNAPSHOT")]
            if release_el is not None:
                if non_snapshots:
                    release_el.text = non_snapshots[-1]
                else:
                    versioning.remove(release_el)

            last_updated = versioning.find("lastUpdated")
            if last_updated is not None:
                last_updated.text = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")

            ET.indent(tree, space="  ")
            metadata_path.write_text(
                '<?xml version="1.0" encoding="UTF-8"?>\n' + ET.tostring(root, encoding="unicode") + "\n",
                encoding="utf-8",
            )
            write_checksums(metadata_path)
            return

    # Fallback: rebuild minimal metadata from remaining directories
    root = ET.Element("metadata")
    ET.SubElement(root, "groupId").text = group_id
    ET.SubElement(root, "artifactId").text = artifact_id
    versioning = ET.SubElement(root, "versioning")
    ET.SubElement(versioning, "latest").text = remaining_versions[-1]
    non_snapshots = [v for v in remaining_versions if not v.endswith("-SNAPSHOT")]
    if non_snapshots:
        ET.SubElement(versioning, "release").text = non_snapshots[-1]
    versions_el = ET.SubElement(versioning, "versions")
    for ver in remaining_versions:
        ET.SubElement(versions_el, "version").text = ver
    ET.SubElement(versioning, "lastUpdated").text = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    ET.indent(root, space="  ")
    metadata_path.write_text(
        '<?xml version="1.0" encoding="UTF-8"?>\n' + ET.tostring(root, encoding="unicode") + "\n",
        encoding="utf-8",
    )
    write_checksums(metadata_path)


def discover_coordinates(repo_dir: Path) -> list[tuple[str, str]]:
    if not repo_dir.exists():
        return list(DEFAULT_COORDINATES)
    found: set[tuple[str, str]] = set()
    for meta in repo_dir.rglob("maven-metadata.xml"):
        parent = meta.parent
        # Skip version-level SNAPSHOT metadata; artifact root has at least two segments under repo_dir
        rel = parent.relative_to(repo_dir)
        parts = rel.parts
        if len(parts) < 2 or parts[-1].endswith("-SNAPSHOT"):
            continue
        group_id = ".".join(parts[:-1])
        artifact_id = parts[-1]
        found.add((group_id, artifact_id))
    return sorted(found) if found else list(DEFAULT_COORDINATES)


def resolve_targets(repo_dir: Path, artifact_arg: str) -> list[tuple[str, str]]:
    if artifact_arg == "all":
        return discover_coordinates(repo_dir)
    if ":" not in artifact_arg:
        raise ValueError(f"Expected 'all' or 'groupId:artifactId', got: {artifact_arg}")
    group_id, artifact_id = artifact_arg.split(":", 1)
    return [(group_id.strip(), artifact_id.strip())]


def cmd_clean_snapshots(repo_dir: Path, version: str) -> None:
    if not version.endswith("-SNAPSHOT"):
        return
    for group_id, artifact_id in discover_coordinates(repo_dir):
        art_dir = artifact_dir(repo_dir, group_id, artifact_id)
        ver_dir = art_dir / version
        if ver_dir.exists():
            shutil.rmtree(ver_dir)
            print(f"Cleaned old snapshot directory: {ver_dir}")


def cmd_delete_version(repo_dir: Path, version: str, artifact_arg: str) -> None:
    deleted_any = False
    for group_id, artifact_id in resolve_targets(repo_dir, artifact_arg):
        art_dir = artifact_dir(repo_dir, group_id, artifact_id)
        ver_dir = art_dir / version
        if ver_dir.exists():
            shutil.rmtree(ver_dir)
            print(f"Deleted {group_id}:{artifact_id}:{version}")
            deleted_any = True
            update_artifact_metadata(art_dir, group_id, artifact_id, version)
            prune_empty_parents(art_dir, repo_dir)
    if not deleted_any:
        print(f"No matching version directory found for '{version}' ({artifact_arg}).")


def cmd_generate_index(repo_dir: Path) -> None:
    repo_dir.mkdir(parents=True, exist_ok=True)
    # Prevent GitHub Pages Jekyll from ignoring directories/files
    (repo_dir / ".nojekyll").write_text("", encoding="utf-8")

    rows: list[str] = []
    for group_id, artifact_id in discover_coordinates(repo_dir):
        art_dir = artifact_dir(repo_dir, group_id, artifact_id)
        if not art_dir.exists():
            continue
        versions = sorted(p.name for p in art_dir.iterdir() if p.is_dir() and not p.name.startswith("."))
        if not versions:
            continue
        ver_links = ", ".join(
            f'<a href="{html.escape(group_id.replace(".", "/"))}/{html.escape(artifact_id)}/{html.escape(v)}/">{html.escape(v)}</a>'
            for v in versions
        )
        rows.append(f"<li><code>{html.escape(group_id)}:{html.escape(artifact_id)}</code>: {ver_links}</li>")

    body = "\n      ".join(rows) if rows else "<li>No artifacts published yet.</li>"
    index_html = f"""<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <title>Level Static Maven Repository</title>
  <style>
    body {{ font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; max-width: 860px; margin: 40px auto; padding: 0 16px; line-height: 1.6; }}
    code {{ background: #f4f4f5; padding: 2px 6px; border-radius: 4px; }}
  </style>
</head>
<body>
  <h1>Level Static Maven Repository</h1>
  <p>Published artifacts:</p>
  <ul>
      {body}
  </ul>
</body>
</html>
"""
    (repo_dir / "index.html").write_text(index_html, encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Manage static Maven repository")
    sub = parser.add_subparsers(dest="command", required=True)

    p_clean = sub.add_parser("clean-snapshot", help="Remove existing SNAPSHOT dir before republishing")
    p_clean.add_argument("--repo-dir", type=Path, required=True)
    p_clean.add_argument("--version", required=True)

    p_del = sub.add_parser("delete", help="Delete a specific version and update maven-metadata.xml")
    p_del.add_argument("--repo-dir", type=Path, required=True)
    p_del.add_argument("--version", required=True)
    p_del.add_argument("--artifact", default="all", help="'all' or 'groupId:artifactId'")

    p_idx = sub.add_parser("index", help="Generate .nojekyll and index.html")
    p_idx.add_argument("--repo-dir", type=Path, required=True)

    args = parser.parse_args()
    if args.command == "clean-snapshot":
        cmd_clean_snapshots(args.repo_dir, args.version)
    elif args.command == "delete":
        cmd_delete_version(args.repo_dir, args.version, args.artifact)
    elif args.command == "index":
        cmd_generate_index(args.repo_dir)


if __name__ == "__main__":
    main()
