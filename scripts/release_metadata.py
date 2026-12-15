#!/usr/bin/env python3
"""Validate version inputs and bind release metadata to one verified APK.

Requires Python 3.9+. Text is read and written as UTF-8 with LF newlines on every host locale.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
RELEASE_PACKAGE = "li.songe.gkdx"
MIN_APK_SIZE = 1_000_000
MAX_APK_SIZE = 256 * 1024 * 1024
# Verified from the published v1.5.1 APK (SHA-256 2c23ecd1...328708).
RELEASE_SIGNER_SHA256 = "9361daaec8ad21965fb3b658dcfc57ebaebfc0a06df157df6d60e0438e072ea9"

# Keep the original spelling for GitHub asset URLs. Rank beta.2, beta-2 and beta2 alike.
NUMBER = r"(0|[1-9][0-9]*)"
RELEASE_TAG = re.compile(
    rf"v{NUMBER}\.{NUMBER}\.{NUMBER}(?:-(?i:beta)(?:(?:-?([0-9]+))|\.([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?)?",
    re.ASCII,
)

def load(path):
    return json.loads(path.read_text(encoding="utf-8"))

def write_lf(path, text, encoding="utf-8"):
    # Path.write_text translates "\n" to CRLF on Windows; release files must be byte-identical on every host.
    path.write_bytes(text.encode(encoding))

def save(path, data):
    write_lf(path, json.dumps(data, ensure_ascii=False, indent=2) + "\n")

def sha256_file(path):
    # hashlib.file_digest needs Python 3.11; stream manually to keep the declared minimum.
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()

def identity(root):
    build = (root / "gkd-app/build.gradle.kts").read_text(encoding="utf-8")
    return (int(re.search(r"versionCode\s*=\s*(\d+)", build)[1]),
            re.search(r'versionName\s*=\s*"([^"]+)"', build)[1])

def changelog_section(changelog, tag):
    sections = re.split(r"(?=^## )", changelog, flags=re.M)
    return next((section for section in sections if re.match(r"^## " + re.escape(tag) + r"(?:$|[\r\n （])", section)), None)


def parse_tag(tag):
    match = RELEASE_TAG.fullmatch(tag)
    if not match:
        raise ValueError(f"Unsupported release tag: {tag}")
    major, minor, patch, serial, dotted = match.groups()
    channel = "beta" if "-" in tag else "stable"
    suffix = serial or dotted
    identifiers = tuple(suffix.split(".")) if suffix else ()
    if any(part.isdigit() and part.startswith("0") and len(part) > 1 for part in identifiers):
        raise ValueError(f"Invalid numeric identifier in release tag: {tag}")
    # Numeric identifiers precede alphanumeric ones. Use the exact tag as the final tie breaker.
    order = tuple((0, int(part)) if part.isdigit() else (1, part) for part in identifiers)
    return channel, (int(major), int(minor), int(patch), order, tag)


def release_channel(tag):
    return parse_tag(tag)[0]


def semver_key(tag):
    """Return a SemVer-like key without the spelling-only alias tie breaker."""
    return parse_tag(tag)[1][:-1]


def published_tags(pages, channel):
    """Parse the paginated GitHub API response shared by promotion and PR cleanup."""
    if not isinstance(pages, list) or any(not isinstance(page, list) for page in pages):
        raise ValueError("Invalid published release pages")
    for page in pages:
        for release in page:
            if (not isinstance(release, dict) or release.get("draft") is not False
                    or release.get("prerelease") is not (channel == "beta")):
                continue
            try:
                kind, order = parse_tag(release.get("tag_name"))
            except (TypeError, ValueError):
                continue  # Other projects' tags and unsupported prerelease families are not candidates.
            if kind == channel:
                yield order


def highest_published_tag(pages, channel):
    candidates = list(published_tags(pages, channel))
    if not candidates:
        raise ValueError(f"No published {channel} release found")
    return max(candidates)[-1]


def download_url(tag):
    return f"https://github.com/84593320z/GKD-XA/releases/download/{tag}/GKD-XA-{tag}.apk"


def channel_metadata(root, code, name, tag):
    channel = release_channel(tag)
    data = load(root / f"version/{channel}.json")
    changelog = (root / "CHANGELOG.md").read_text(encoding="utf-8")
    section = changelog_section(changelog, tag)
    first = re.search(r"^## (v[0-9][^\s（]*)", changelog, re.M)
    if not section or not first or first[1] != tag:
        raise ValueError(f"CHANGELOG first release section does not match {tag}")
    section_lines = section.splitlines()
    body = "\n".join(section_lines[1:]).strip()
    version_changelog = tag + ("\n" + body if body else "")
    if (data["versionCode"], data["versionName"]) != (code, name):
        # The live file describes the previous published APK. Never inherit its size or hash.
        logs = [dict(code=code, name=name, desc=body or tag)]
        logs.extend(item for item in data["versionLogs"] if item["code"] < code)
        data = dict(versionCode=code, versionName=name, changelog=version_changelog,
                    downloadUrl=download_url(tag), fileSize=0, versionLogs=logs)
    return data


def validate_channel(data, channel):
    code, name = data["versionCode"], data["versionName"]
    if type(code) is not int or not 0 < code <= 2_147_483_647 or not isinstance(name, str):
        raise ValueError(f"{channel}: invalid identity")
    tag = "v" + name
    # The beta channel may still contain the last stable version before the first beta.
    if release_channel(tag) == "beta" and channel == "stable":
        raise ValueError("stable: beta release in stable metadata")
    if data["downloadUrl"] != download_url(tag):
        raise ValueError(f"{channel}: artifact URL mismatch")
    size, digest = data["fileSize"], data.get("sha256")
    if type(size) is not int or (size != 0 and not MIN_APK_SIZE < size <= MAX_APK_SIZE):
        raise ValueError(f"{channel}: invalid size")
    if digest is not None and (not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest) or size == 0):
        raise ValueError(f"{channel}: invalid digest")
    logs = data["versionLogs"]
    if not isinstance(logs, list) or any(
        not isinstance(item, dict) or type(item.get("code")) is not int or not 0 < item["code"] <= 2_147_483_647
        or not isinstance(item.get("name"), str) or not isinstance(item.get("desc"), str) for item in logs
    ):
        raise ValueError(f"{channel}: invalid version log, expected code, name and desc")
    if not logs or (logs[0]["code"], logs[0]["name"]) != (code, name):
        raise ValueError(f"{channel}: missing current release log")
    codes = [item["code"] for item in logs]
    if codes != sorted(set(codes), reverse=True):
        raise ValueError(f"{channel}: duplicate or unsorted release logs")
    if data["changelog"].splitlines()[:1] != [tag]:
        raise ValueError(f"{channel}: stale changelog")


def validate_cross_channel_version_code(root, channel, code):
    other_channel = "beta" if channel == "stable" else "stable"
    other = load(root / f"version/{other_channel}.json")
    current_code = other.get("versionCode")
    logs = other.get("versionLogs")
    if type(current_code) is not int or current_code <= 0 or not isinstance(logs, list):
        raise ValueError(f"Invalid {other_channel} release version codes")
    codes = [current_code]
    for item in logs:
        if not isinstance(item, dict) or type(item.get("code")) is not int or item["code"] <= 0:
            raise ValueError(f"Invalid {other_channel} release version codes")
        codes.append(item["code"])
    highest_other_code = max(codes)
    if code <= highest_other_code:
        raise ValueError(
            f"{channel} candidate versionCode must exceed the latest {other_channel} release"
        )


def validate_cross_channel_code_binding(root, channel, code, name):
    """Prevent the same installed versionCode from naming different releases."""
    other_channel = "beta" if channel == "stable" else "stable"
    other = load(root / f"version/{other_channel}.json")
    current = {"code": other.get("versionCode"), "name": other.get("versionName")}
    logs = other.get("versionLogs")
    if (type(current["code"]) is not int or not isinstance(current["name"], str)
            or not isinstance(logs, list)):
        raise ValueError(f"Invalid {other_channel} release version codes")
    entries = [current]
    for item in logs:
        if (not isinstance(item, dict) or type(item.get("code")) is not int
                or not isinstance(item.get("name"), str)):
            raise ValueError(f"Invalid {other_channel} release version codes")
        entries.append(item)
    if any(item["code"] == code and item["name"] != name for item in entries):
        raise ValueError(f"Version code {code} is already bound to another {other_channel} release")


def validate_live_channel_semver(tag, live, channel):
    """Require a live candidate to outrank every same-channel metadata version."""
    candidate_key = semver_key(tag)
    names = [live["versionName"], *(item["name"] for item in live["versionLogs"])]
    for name in names:
        live_tag = "v" + name
        if release_channel(live_tag) != channel:
            continue
        if candidate_key <= semver_key(live_tag):
            raise ValueError(f"Candidate {channel} tag is not newer than live release {live_tag}")


def pending_metadata_prs(pages, repository):
    """Find open metadata PRs whose base and head both belong to this repository."""
    matches = []
    repository = repository.casefold()
    if not isinstance(pages, list):
        raise ValueError("Invalid pull request pages")
    for page in pages:
        if not isinstance(page, list):
            raise ValueError("Invalid pull request page")
        for pull in page:
            if not isinstance(pull, dict) or pull.get("state", "open") != "open":
                continue
            base = pull.get("base") or {}
            head = pull.get("head") or {}
            base_repo = (base.get("repo") or {}).get("full_name")
            head_repo = (head.get("repo") or {}).get("full_name")
            if (base.get("ref") == "main" and isinstance(base_repo, str) and base_repo.casefold() == repository
                    and isinstance(head_repo, str) and head_repo.casefold() == repository
                    and isinstance(head.get("ref"), str)
                    and head["ref"].startswith("release-metadata-")):
                matches.append(pull)
    return matches


def legacy_beta_metadata_prs(pages, repository, release_pages):
    """A beta-like suffix may also be a feature branch. Require an exact published tag."""
    branches = {f"release-metadata-{order[-1]}" for order in published_tags(release_pages, "beta")}
    return [pull for pull in pending_metadata_prs(pages, repository) if pull["head"]["ref"] in branches]


def verify_beta_replacement(tag, published, expected, candidate):
    # Backfill may preserve live editorial changes and merge intervening release logs.
    # Compare the whole proposed document, not just the five APK identity fields.
    if release_channel(tag) != "beta" or candidate != expected:
        raise ValueError("Beta replacement differs from the verified backfill")
    validate_channel(candidate, "beta")
    validate_channel(published, "beta")
    fields = ("versionCode", "versionName", "downloadUrl", "fileSize", "sha256")
    if (published["versionName"] != tag[1:] or not published.get("sha256")
            or any(candidate.get(field) != published[field] for field in fields)):
        raise ValueError("Beta replacement does not identify the published APK")


def check_pending_metadata_prs(repository):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("Invalid GitHub repository name")
    output = subprocess.check_output(
        ["gh", "api", "--paginate", "--slurp", f"repos/{repository}/pulls?state=open&per_page=100"],
        text=True, encoding="utf-8",
    )
    print(len(pending_metadata_prs(json.loads(output), repository)))


def _release_asset(release, channel):
    assets = release.get("assets")
    if not isinstance(assets, list):
        raise ValueError(f"Published release {release.get('tag_name')} has no asset inventory")
    for asset_name in ("release-manifest.json", f"{channel}.json"):
        matches = [asset for asset in assets if isinstance(asset, dict) and asset.get("name") == asset_name]
        if len(matches) > 1:
            raise ValueError(f"Published release {release.get('tag_name')} has duplicate {asset_name} assets")
        if matches:
            asset = matches[0]
            if asset.get("state") != "uploaded" or type(asset.get("size")) is not int:
                raise ValueError(f"Published release {release.get('tag_name')} has an invalid {asset_name} asset")
            return asset
    raise ValueError(f"Published release {release.get('tag_name')} has no version metadata asset")


def _named_release_asset(release, name):
    assets = release.get("assets")
    if not isinstance(assets, list):
        raise ValueError(f"Published release {release.get('tag_name')} has no asset inventory")
    matches = [asset for asset in assets if isinstance(asset, dict) and asset.get("name") == name]
    if len(matches) != 1 or matches[0].get("state") != "uploaded" or type(matches[0].get("size")) is not int:
        raise ValueError(f"Published release {release.get('tag_name')} has no unique uploaded {name} asset")
    return matches[0]


def _fetch_release_asset(tag, repository, asset, directory):
    subprocess.run(
        ["gh", "release", "download", tag, "--repo", repository,
         "--pattern", asset["name"], "--dir", str(directory)],
        check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8",
    )
    return directory / asset["name"]


def _download_release_asset(release, repository, asset, directory, *, require_digest=False):
    tag = release["tag_name"]
    path = _fetch_release_asset(tag, repository, asset, directory)
    if not path.is_file() or path.stat().st_size != asset["size"]:
        raise ValueError(f"Downloaded version metadata size differs for {tag}")
    digest = asset.get("digest")
    if require_digest and (not isinstance(digest, str) or not re.fullmatch(r"sha256:[a-f0-9]{64}", digest)):
        raise ValueError(f"Published {asset['name']} asset has no valid SHA-256 digest")
    if digest is not None and digest != f"sha256:{sha256_file(path)}":
        raise ValueError(f"Downloaded version metadata digest differs for {tag}")
    return path


def _released_metadata(release, channel, repository, asset, directory):
    tag = release["tag_name"]
    # Only pre-manifest channel files may predate GitHub's asset digests. In particular,
    # verify the manifest itself before trusting it to declare (or omit) an R8 mapping.
    path = _download_release_asset(
        release, repository, asset, directory, require_digest=asset["name"] == "release-manifest.json")
    metadata = load(path)
    code, name = metadata.get("versionCode"), metadata.get("versionName")
    if type(code) is not int or not 0 < code <= 2_147_483_647 or name != tag[1:]:
        raise ValueError(f"Published version metadata identity differs for {tag}")
    if release_channel("v" + name) != channel:
        raise ValueError(f"Published version metadata channel differs for {tag}")
    if asset["name"] == "release-manifest.json":
        validate_draft_apk_assets(tag, release.get("assets"))
        if (metadata.get("tag") != tag or metadata.get("package") != RELEASE_PACKAGE
                or metadata.get("signerSha256") != RELEASE_SIGNER_SHA256):
            raise ValueError(f"Published release manifest identity differs for {tag}")
        apk_name = f"GKD-XA-{tag}.apk"
        apk_digest = metadata.get("sha256")
        if (metadata.get("asset") != apk_name or not isinstance(apk_digest, str)
                or not re.fullmatch(r"[a-f0-9]{64}", apk_digest)):
            raise ValueError(f"Published release manifest APK identity differs for {tag}")
        apk_assets = [item for item in release.get("assets", [])
                      if isinstance(item, dict) and item.get("name") == apk_name]
        if (len(apk_assets) != 1 or apk_assets[0].get("state") != "uploaded"
                or type(apk_assets[0].get("size")) is not int
                or not MIN_APK_SIZE < apk_assets[0]["size"] <= MAX_APK_SIZE
                or type(metadata.get("fileSize")) is not int
                or metadata["fileSize"] != apk_assets[0]["size"]
                or apk_assets[0].get("digest") != f"sha256:{apk_digest}"):
            raise ValueError(f"Published APK does not match its manifest for {tag}")
        channel_asset = _named_release_asset(release, f"{channel}.json")
        channel_path = _download_release_asset(
            release, repository, channel_asset, directory, require_digest=True)
        channel_data = load(channel_path)
        validate_channel(channel_data, channel)
        if (channel_data.get("versionCode") != code or channel_data.get("versionName") != name
                or name != tag[1:] or channel_data.get("fileSize") != metadata.get("fileSize")
                or channel_data.get("sha256") != apk_digest):
            raise ValueError(f"Published {channel} metadata does not match its release manifest for {tag}")

        if "mapping" in metadata:
            _validate_published_mapping(release, metadata["mapping"], directory, repository=repository)
    else:
        validate_channel(metadata, channel)
    return metadata


def _pre_manifest_code(repository, release):
    """Identify the one published APK missing from both the log and metadata assets."""
    if repository.casefold() != "84593320z/gkd-xa" or release.get("tag_name") != "v1.2.7":
        return None
    # Verified against the official signer, binary manifest and tag 34762d5fec15.
    # Never infer a versionCode from a tag or accept a replacement artifact.
    name = "gkd-x-v1.2.7.apk"
    apk = _named_release_asset(release, name)
    if (release.get("id") != 393614525 or apk.get("id") != 581087304
            or apk["size"] != 3_559_584
            or apk.get("digest") != "sha256:6e97d231d97ffc013979844cf12034510dae6b9cd9bd11c61aa6b69d2aad11fd"
            or any(str(item.get("name", "")).lower().endswith(".apk") and item.get("name") != name
                   for item in release["assets"] if isinstance(item, dict))):
        raise ValueError("Published v1.2.7 APK differs from the verified historical artifact")
    return 101


def audit_published_release_versions(root, tag, live_root, repository):
    """Reject unpublished candidates that regress or reuse an already published code."""
    if not isinstance(repository, str) or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("Invalid GitHub repository name")
    output = subprocess.check_output(
        ["gh", "api", "--paginate", "--slurp", f"repos/{repository}/releases?per_page=100"],
        text=True, encoding="utf-8",
    )
    pages = json.loads(output)
    if not isinstance(pages, list) or any(not isinstance(page, list) for page in pages):
        raise ValueError("Invalid published release pages")
    channel = release_channel(tag)
    candidate_code, _ = identity(root)
    candidate_key = semver_key(tag)
    published_codes = []
    live_names = {}
    live_channels = {}
    for live_channel in ("stable", "beta"):
        metadata = load(live_root / f"version/{live_channel}.json")
        validate_channel(metadata, live_channel)
        live_channels[live_channel] = metadata
        by_name = {}
        for item in metadata["versionLogs"]:
            by_name[item["name"]] = max(item["code"], by_name.get(item["name"], 0))
        live_names[live_channel] = by_name

    for release in (item for page in pages for item in page):
        if not isinstance(release, dict) or release.get("draft") is not False:
            continue
        released_tag = release.get("tag_name")
        try:
            released_channel, _ = parse_tag(released_tag)
        except (TypeError, ValueError):
            continue
        if release.get("prerelease") is not (released_channel == "beta"):
            continue
        if released_tag == tag:
            raise ValueError(f"Candidate tag is already published: {tag}")
        if released_channel == channel and semver_key(released_tag) >= candidate_key:
            raise ValueError(f"Candidate {channel} tag is not newer than published release {released_tag}")

        released_name = released_tag[1:]
        known_code = live_names[released_channel].get(released_name)
        assets = release.get("assets")
        has_metadata = (isinstance(assets, list) and any(
            isinstance(asset, dict) and asset.get("name") in ("release-manifest.json", f"{released_channel}.json")
            for asset in assets
        ))
        if known_code is None and not has_metadata:
            known_code = _pre_manifest_code(repository, release)
        if known_code is None or has_metadata:
            asset = _release_asset(release, released_channel)
            with tempfile.TemporaryDirectory(prefix="gkd-release-audit-") as directory:
                released = _released_metadata(
                    release, released_channel, repository, asset, Path(directory))
            asset_code = released["versionCode"]
            if known_code is not None and asset_code != known_code:
                raise ValueError(
                    f"Published version metadata disagrees with the live {released_channel} log for {released_tag}"
                )
            live = live_channels[released_channel]
            if live["versionName"] == released_name and (
                    (live["fileSize"] and live["fileSize"] != released["fileSize"])
                    or (live.get("sha256") and live["sha256"] != released.get("sha256"))):
                raise ValueError(f"Published APK disagrees with live {released_channel} metadata for {released_tag}")
            known_code = asset_code
        published_codes.append(known_code)

    if published_codes and candidate_code <= max(published_codes):
        raise ValueError("Candidate versionCode must exceed every published stable and beta release")


def validate_draft_apk_assets(tag, assets):
    if not isinstance(assets, list):
        raise ValueError("Invalid draft release asset list")
    expected = f"GKD-XA-{tag}.apk"
    unexpected = [asset.get("name") for asset in assets if isinstance(asset, dict)
                  and isinstance(asset.get("name"), str)
                  and asset["name"].casefold().endswith(".apk") and asset["name"] != expected]
    if unexpected:
        raise ValueError("Draft release contains unexpected APK assets: " + ", ".join(unexpected))


def validate_live_release(root, tag, live_root, check_published=False, repository=None):
    """Recheck a tagged candidate against both channels immediately before publication."""
    channel = release_channel(tag)
    code, name = identity(root)
    if tag != f"v{name}":
        raise ValueError("Release tag does not match tagged source versionName")
    validate_channel(channel_metadata(root, code, name, tag), channel)
    live = load(live_root / f"version/{channel}.json")
    validate_channel(live, channel)
    highest_live_code = max(item["code"] for item in live["versionLogs"])
    if code <= highest_live_code:
        raise ValueError(f"Candidate versionCode must exceed the live {channel} channel")
    validate_live_channel_semver(tag, live, channel)
    validate_cross_channel_version_code(live_root, channel, code)
    if check_published:
        if not repository:
            raise ValueError("GitHub repository is required to audit published releases")
        audit_published_release_versions(root, tag, live_root, repository)
    return code, name


def validate(root, tag=None, require_unpromoted=False):
    code, name = identity(root)
    expected_tag = "v" + name
    if tag is not None and tag != expected_tag:
        raise ValueError(f"Tag {tag} does not match source version {expected_tag}")
    channel = release_channel(expected_tag)
    live = load(root / f"version/{channel}.json")
    validate_channel(live, channel)
    if require_unpromoted and (live["versionCode"] >= code or live["versionName"] == name
                               or any(item["name"] == name for item in live["versionLogs"])):
        raise ValueError(f"{channel} candidate metadata must stay outside version/{channel}.json until publication")
    candidate = channel_metadata(root, code, name, expected_tag)
    validate_channel(candidate, channel)
    if require_unpromoted:
        validate_live_channel_semver(expected_tag, live, channel)
        validate_cross_channel_version_code(root, channel, code)
    return code, name



def sdk_tool(name, explicit=None):
    if explicit:
        return explicit
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        suffix = ".exe" if os.name == "nt" and name == "aapt2" else (".bat" if os.name == "nt" else "")
        paths = list((Path(sdk) / "build-tools").glob(f"*/{name}{suffix}"))
        if paths:
            return str(sorted(paths, key=lambda p: tuple(int(x) for x in re.findall(r"\d+", p.parent.name)))[-1])
    found = shutil.which(name)
    if not found:
        raise ValueError(f"Android SDK tool unavailable: {name}")
    return found

def _mapping_file_metadata(mapping, tag):
    # R8 hashes the exact bytes after the pg_map_hash line, not the header or the APK map ID.
    file_digest, body_digest = hashlib.sha256(), hashlib.sha256()
    map_id = expected_hash = None
    has_body = False
    with mapping.open("rb") as stream:
        for line in stream:
            file_digest.update(line)
            if line.startswith(b"# pg_map_id"):
                match = re.fullmatch(rb"# pg_map_id: ([a-f0-9]{64})\r?\n", line)
                if not match or map_id is not None or expected_hash is not None:
                    raise ValueError("Release mapping must contain one R8 map ID in its header")
                map_id = match[1].decode("ascii")
            elif line.startswith(b"# pg_map_hash"):
                match = re.fullmatch(rb"# pg_map_hash: SHA-256 ([a-f0-9]{64})\r?\n", line)
                if not match or expected_hash is not None:
                    raise ValueError("Release mapping must contain one valid R8 pg_map_hash")
                expected_hash = match[1].decode("ascii")
            elif expected_hash is not None:
                body_digest.update(line)
                has_body = has_body or bool(line.strip())
            elif not line.startswith(b"#"):
                raise ValueError("Release mapping is missing the R8 pg_map_hash header")
        size = stream.tell()
    if map_id is None:
        raise ValueError("Release mapping must contain one R8 map ID")
    if not has_body or body_digest.hexdigest() != expected_hash:
        raise ValueError("Release mapping body is empty or does not match R8 pg_map_hash")
    return {"asset": f"mapping-{tag}.txt", "fileSize": size,
            "sha256": file_digest.hexdigest(), "r8MapId": map_id}


def release_mapping_metadata(apk, mapping, tag):
    metadata = _mapping_file_metadata(mapping, tag)
    apk_ids = set()
    with zipfile.ZipFile(apk) as archive:
        for entry in archive.infolist():
            if re.fullmatch(r"classes[0-9]*\.dex", entry.filename):
                for marker in re.findall(rb"~~R8(\{[^\x00\r\n}]*\})", archive.read(entry)):
                    if marker_id := json.loads(marker).get("pg-map-id"):
                        apk_ids.add(marker_id)
    if apk_ids != {metadata["r8MapId"]}:
        raise ValueError("R8 map ID in the release mapping does not match the APK")
    return metadata


def package(args):
    code, name = validate(ROOT, args.tag, require_unpromoted=True)
    apk = args.apk.resolve()
    badging = subprocess.check_output([sdk_tool("aapt2", args.aapt2), "dump", "badging", str(apk)], text=True, encoding="utf-8", errors="replace")
    match = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging)
    if not match or match.groups() != (RELEASE_PACKAGE, str(code), name):
        raise ValueError("Built APK package/version differs from the tagged release")
    certificates = subprocess.check_output(
        # Certificate DNs use the JVM console charset (GBK on Chinese Windows); only ASCII digests are parsed.
        [sdk_tool("apksigner"), "verify", "--print-certs", str(apk)], text=True, encoding="utf-8", errors="replace")
    signers = set(re.findall(r"certificate SHA-256 digest: ([a-fA-F0-9]{64})", certificates))
    if {signer.lower() for signer in signers} != {RELEASE_SIGNER_SHA256}:
        raise ValueError("APK signing certificate differs from the previous official release")
    digest = sha256_file(apk)
    size = apk.stat().st_size
    if not MIN_APK_SIZE < size <= MAX_APK_SIZE:
        raise ValueError("Unexpected APK size")
    mapping = release_mapping_metadata(apk, args.mapping, args.tag)
    out = args.output_dir.resolve()
    out.mkdir(parents=True, exist_ok=True)
    asset_name = f"GKD-XA-{args.tag}.apk"
    shutil.copyfile(apk, out / asset_name)
    shutil.copyfile(args.mapping, out / mapping["asset"])
    active_channel = release_channel(args.tag)
    for channel in ("stable", "beta"):
        source = ROOT / f"version/{channel}.json"
        destination = out / f"{channel}.json"
        if channel == active_channel:
            data = channel_metadata(ROOT, code, name, args.tag)
            data.update(fileSize=size, sha256=digest)
            save(destination, data)
        else:
            # Preserve formatting and values, normalizing only physical line endings in the asset.
            write_lf(destination, source.read_text(encoding="utf-8"))
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    save(out / "release-manifest.json", {
        "tag": args.tag, "commit": commit, "package": RELEASE_PACKAGE,
        "versionCode": code, "versionName": name, "fileSize": size, "sha256": digest,
        "signerSha256": RELEASE_SIGNER_SHA256, "asset": asset_name, "mapping": mapping,
    })
    sums = f'{digest}  {asset_name}\n{mapping["sha256"]}  {mapping["asset"]}\n'
    write_lf(out / "SHA256SUMS", sums, "ascii")
    text = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
    notes = changelog_section(text, args.tag)
    if not notes:
        raise ValueError(f"CHANGELOG has no release section for {args.tag}")
    write_lf(out / "RELEASE_NOTES.md", notes.strip() + "\n")
    print(f"Verified {asset_name}: versionCode={code}, bytes={size}, sha256={digest}")



def _validate_published_mapping(release, mapping, directory, *, repository=None):
    tag = release["tag_name"]
    name = f"mapping-{tag}.txt"
    if (not isinstance(mapping, dict) or mapping.get("asset") != name
            or type(mapping.get("fileSize")) is not int or mapping["fileSize"] <= 0
            or not all(isinstance(mapping.get(key), str) and re.fullmatch(r"[a-f0-9]{64}", mapping[key])
                       for key in ("sha256", "r8MapId"))):
        raise ValueError(f"Invalid mapping metadata in the release manifest for {tag}")
    asset = _named_release_asset(release, name)
    if asset["size"] != mapping["fileSize"] or asset.get("digest") != f"sha256:{mapping['sha256']}":
        raise ValueError(f"Published mapping does not match its release manifest for {tag}")

    # The tokenless backfill receives the download alongside the manifest. Audit fetches its own copy.
    path = _fetch_release_asset(tag, repository, asset, directory) if repository is not None else directory / name
    if not path.is_file() or path.stat().st_size != mapping["fileSize"]:
        raise ValueError(f"Downloaded mapping is missing or its size differs for {tag}")
    actual = _mapping_file_metadata(path, tag)
    if actual["sha256"] != mapping["sha256"] or actual["fileSize"] != mapping["fileSize"]:
        raise ValueError(f"Downloaded mapping digest or size differs for {tag}")
    if actual["r8MapId"] != mapping["r8MapId"]:
        raise ValueError(f"Published mapping R8 map ID differs from its manifest for {tag}")


def validate_published_manifest(manifest, published_release, tag, commit, source_identity, *, mapping_dir=None):
    code, name = source_identity
    asset_name = f"GKD-XA-{tag}.apk"
    expected = {
        "tag": "v" + name, "commit": commit, "package": RELEASE_PACKAGE,
        "versionCode": code, "versionName": name, "asset": asset_name,
        "signerSha256": RELEASE_SIGNER_SHA256,
    }
    if type(manifest.get("versionCode")) is not int:
        raise ValueError("Invalid versionCode in the published manifest")
    if tag != expected["tag"] or any(manifest.get(key) != value for key, value in expected.items()):
        raise ValueError("Published manifest does not match the tagged source")
    size, digest = manifest.get("fileSize"), manifest.get("sha256")
    if type(size) is not int or not MIN_APK_SIZE < size <= MAX_APK_SIZE:
        raise ValueError("Invalid APK size in the published manifest")
    if not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest):
        raise ValueError("Invalid APK SHA-256 in the published manifest")
    if (published_release.get("draft") is not False or published_release.get("tag_name") != tag or
            published_release.get("prerelease") is not (release_channel(tag) == "beta")):
        raise ValueError("Release is not published for the requested tag")
    validate_draft_apk_assets(tag, published_release["assets"])
    apk_assets = [asset for asset in published_release["assets"] if asset["name"] == asset_name]
    if (len(apk_assets) != 1 or apk_assets[0].get("state") != "uploaded" or
            (apk_assets[0]["size"], apk_assets[0].get("digest")) != (size, f"sha256:{digest}")):
        raise ValueError("Published APK does not match the release manifest")
    if "mapping" not in manifest:
        print("Legacy release manifest without mapping metadata; verified APK only")
        return
    if mapping_dir is None:
        raise ValueError("Downloaded mapping is required for a release manifest with mapping metadata")
    _validate_published_mapping(published_release, manifest["mapping"], mapping_dir)


def verify_metadata_asset(published_release, filename, path):
    assets = [asset for asset in published_release["assets"] if asset["name"] == filename]
    if (len(assets) != 1 or assets[0].get("state") != "uploaded" or
            assets[0].get("size") != path.stat().st_size or
            assets[0].get("digest") != f"sha256:{sha256_file(path)}"):
        raise ValueError(f"Published {filename} metadata asset does not match its digest")


def backfill(args):
    manifest = load(args.manifest)
    published_release = load(args.published_release)
    channel = release_channel(args.tag)
    source_identity = validate(ROOT, args.tag)
    validate_published_manifest(manifest, published_release, args.tag, args.commit, source_identity,
                                mapping_dir=args.manifest.parent)
    verify_metadata_asset(published_release, "release-manifest.json", args.manifest)
    candidate_path = args.channel_metadata
    verify_metadata_asset(published_release, f"{channel}.json", candidate_path)
    code, name = source_identity
    source = load(candidate_path)
    validate_channel(source, channel)
    expected = channel_metadata(ROOT, code, name, args.tag)
    expected.update(fileSize=manifest["fileSize"], sha256=manifest["sha256"])
    if source != expected:
        raise ValueError(f"Published {channel} metadata does not match the tagged candidate")
    path = args.root / f"version/{channel}.json"
    data = load(path)
    # A delayed job cannot downgrade main or rebind the same versionCode to another release.
    main_code = data["versionCode"]
    if type(main_code) is not int:
        raise ValueError(f"Invalid {channel} versionCode in main metadata")
    validate_cross_channel_code_binding(args.root, channel, code, name)
    if main_code > code or (main_code == code and (data["versionName"], data["downloadUrl"]) !=
                            (name, download_url(args.tag))):
        print(f"Skip {channel}: main metadata is newer or belongs to a different release")
        return
    if main_code == code:
        # Preserve main's editorial changes when only repairing the same artifact.
        source = dict(data, fileSize=manifest["fileSize"], sha256=manifest["sha256"])
        validate_channel(source, channel)
    else:
        validate_channel(data, channel)
        validate_live_channel_semver(args.tag, data, channel)
        # A published release may be backfilled after the other channel has advanced.
        # New publication is gated against both channels; an already-published historical
        # release only needs to avoid binding its code to a different cross-channel release.
        # The tag was built from an older metadata snapshot. Preserve releases merged to
        # main after the tag was created instead of silently dropping intermediate logs.
        logs_by_code = {item["code"]: item for item in source["versionLogs"]}
        for item in data["versionLogs"]:
            if item["code"] >= code:
                continue
            existing = logs_by_code.get(item["code"])
            if existing is not None and existing["name"] != item["name"]:
                raise ValueError(f"Conflicting release log for versionCode {item['code']}")
            # Main's current editorial text wins for an already-published version.
            logs_by_code[item["code"]] = item
        source = dict(source, versionLogs=sorted(logs_by_code.values(), key=lambda item: item["code"], reverse=True))
        validate_channel(source, channel)
    if data == source:
        print(f"Skip {channel}: already backfilled")
        return
    save(path, source)
    print(f"Backfilled {channel}")



def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    check = commands.add_parser("validate")
    check.add_argument("--tag")
    check.add_argument("--require-unpromoted", "--require-unpromoted-beta", action="store_true")
    live_check = commands.add_parser("validate-live")
    live_check.add_argument("--tag", required=True)
    live_check.add_argument("--live-root", type=Path, required=True)
    live_check.add_argument("--check-published", action="store_true")
    live_check.add_argument("--repo", default=os.environ.get("GH_REPO"))
    pending = commands.add_parser("pending-metadata-prs")
    pending.add_argument("--repo", default=os.environ.get("GH_REPO"), required=False)
    legacy_beta = commands.add_parser("legacy-beta-metadata-prs")
    legacy_beta.add_argument("--repo", default=os.environ.get("GH_REPO"), required=False)
    legacy_beta.add_argument("--releases", type=Path, required=True)
    replacement = commands.add_parser("verify-beta-replacement")
    replacement.add_argument("--tag", required=True)
    replacement.add_argument("--published", type=Path, required=True)
    replacement.add_argument("--expected", type=Path, required=True)
    replacement.add_argument("--candidate", type=Path, required=True)
    draft_assets = commands.add_parser("validate-draft-apks")
    draft_assets.add_argument("--tag", required=True)
    channel = commands.add_parser("channel")
    channel.add_argument("--tag", required=True)
    highest = commands.add_parser("highest")
    highest.add_argument("--channel", choices=("stable", "beta"), required=True)
    highest.add_argument("--releases", type=Path, required=True)
    pack = commands.add_parser("package")
    pack.add_argument("--tag", required=True)
    pack.add_argument("--apk", type=Path, required=True)
    pack.add_argument("--mapping", type=Path, required=True)
    pack.add_argument("--output-dir", type=Path, default=ROOT / "release")
    pack.add_argument("--aapt2")
    fill = commands.add_parser("backfill")
    fill.add_argument("--root", type=Path, required=True)
    fill.add_argument("--manifest", type=Path, required=True)
    fill.add_argument("--published-release", type=Path, required=True)
    fill.add_argument("--channel-metadata", "--beta-metadata", type=Path, required=True)
    fill.add_argument("--tag", required=True)
    fill.add_argument("--commit", required=True)
    args = parser.parse_args()
    if args.command == "validate":
        print("Release metadata valid:", validate(ROOT, args.tag, args.require_unpromoted))
    elif args.command == "validate-live":
        print("Live release metadata valid:", validate_live_release(
            ROOT, args.tag, args.live_root, args.check_published, args.repo))
    elif args.command == "pending-metadata-prs":
        if not args.repo:
            raise ValueError("GitHub repository is required to inspect pending metadata PRs")
        check_pending_metadata_prs(args.repo)
    elif args.command == "legacy-beta-metadata-prs":
        if not args.repo:
            raise ValueError("GitHub repository is required to inspect legacy beta metadata PRs")
        pages = json.load(sys.stdin)
        for pull in legacy_beta_metadata_prs(pages, args.repo, load(args.releases)):
            print(pull["number"])
    elif args.command == "verify-beta-replacement":
        verify_beta_replacement(args.tag, load(args.published), load(args.expected), load(args.candidate))
    elif args.command == "validate-draft-apks":
        validate_draft_apk_assets(args.tag, json.load(sys.stdin))
        print("Draft APK asset set valid")
    elif args.command == "channel":
        print(release_channel(args.tag))
    elif args.command == "highest":
        print(highest_published_tag(load(args.releases), args.channel))
    elif args.command == "package":
        package(args)
    else:
        backfill(args)



if __name__ == "__main__":
    main()
