#!/usr/bin/env python3
"""Read-only source/resource audit; does not invoke Gradle, Android, or authorization."""
import argparse
import collections
import hashlib
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
# Pin the complete v0.20.0 manifest, including files with reviewed local changes.
UPSTREAM_MANIFEST_SHA256 = "c84804594e28038b943e3d873ba8d6565cca2f25341b905238e143813df12652"
ANDROID = "src/androidMain/kotlin/priv/kit/ui"
PAIRING = f"{ANDROID}/adb/pairing"
COMMON = "src/commonMain/kotlin/priv/kit/ui"
COMPONENT = f"{COMMON}/component"

# Each pairing patch has two LF SHA-256 values (upstream, reviewed local).
PAIRING_PATCHES = {
    f"{ANDROID}/PrivilegeAdbPairingService.kt": (
        "66780d6df3ca157b0f018cb5277afdd9d2832e733001b1cc4d6b3eb5f50a2815",
        "e96459819a8808add8e4682eaa2c8496549ca7adbc918270dcbafad5d826d107",
    ),
    f"{PAIRING}/PrivilegeAdbPairingNotificationEvent.kt": (
        "bb6dadd2a7bd7fad64888fbb5074820202e074d82a433ffdd8f05d0f1a94c819",
        "0d637c0f1dc386bd660c54038feca49d5c67a8c07c601c24e5bb5e4b5f0f3239",
    ),
    f"{PAIRING}/PrivilegeAdbPairingNotificationFactory.kt": (
        "96f54b72c97b74434ed05005eb7de5fedb5fdeb62c686f95b35cac9430d19433",
        "334b90810b166871273f90a1e3140f77180c4069bd4a427276ff7e8d827ef9ea",
    ),
    f"{PAIRING}/PrivilegeUiAdbPairingActions.kt": (
        "7939ffd73b40d00197280b9844f88c4e449fa371dfb4ffe16ac2ec072cfe569e",
        "7f6180e17703a237f580d8c1c61bbe0fd9924e3ed0133cf4fd44d14ec5271083",
    ),
    f"{PAIRING}/PrivilegeUiPairingSession.kt": (
        "be7953559df7f67d30fa6ba8a017f84f348a8b20f4b8d913139368fc2dfedcb1",
        "cb1592cca32dacce6e211d4fdaeff3a4513f56d0ef2006212db180faf7403a3d",
    ),
}

# Neither of these files has an upstream counterpart.
PAIRING_ADDITIONS = {
    f"{ANDROID}/PrivilegePairingDeadline.kt": "092d4d75bd8f1c8d455304135551535668e379b14d3ee0778d3b867be4750ea6",
    "src/test/kotlin/priv/kit/ui/PrivilegePairingDeadlineTest.kt": "18452db6174d6155a437e0a6128b6a56a0f3e5afdcf48522698cb1b3c6944a57",
}

# Upstream paths, reviewed LF SHA-256 values after the Android presentation port.
PRESENTATION = {
    f"{ANDROID}/PrivilegeScaffold.kt": "ade095657d8e0fe81165a5b13178167ac6272d63ba9aeb8bff5feaaa39e95c4d",
    f"{COMMON}/PrivilegePreviewScaffold.kt": "5d57930fe953e4c584564187d0af0585dd52c89f48bb74aa89c148dd83aadbd3",
    f"{COMMON}/PrivilegeScaffoldContent.kt": "9bb9b2861d0be07271a84b7d2a7d21fc4a86f7545db83f532642acb34a936544",
    f"{COMMON}/PrivilegeScreen.kt": "d80349988a98de0ac630cdcd8d51fb86c8ef5fa57912393603041d47efbf73f9",
    f"{COMMON}/adb/PrivilegeUiAdbPanelState.kt": "84f0866de529ad3bfa075cc0d04d601602a11a4a338ad7add62e4c270eb55122",
    f"{COMPONENT}/PrivilegeAdbComponents.kt": "4139fee4b4b09904a997ca618dcbecc3aa58e248ee42b1ac82f6881d4f11f0d9",
    f"{COMPONENT}/PrivilegeAdbPairingDialogs.kt": "92f4bb7d480b5f10993496928c4dc588ea46b63e2d359360a2239fd4dd4874bf",
    f"{COMPONENT}/PrivilegeAdbPermissionPanels.kt": "fac67591dae94a3ea426a982ac23a994331efffc5d13f5804d83375037fb1086",
    f"{COMPONENT}/PrivilegeIconTooltip.kt": "25581379eb26888471cdccb3c57bb09a89feff316c7e4ad5855ef42ff4bc56fc",
    f"{COMPONENT}/PrivilegeScaffoldAdbPanel.kt": "a332c575405b4137487b89d1be674083eab4ff3483c6a46c78239fde80aa3846",
    f"{COMPONENT}/PrivilegeScaffoldComponents.kt": "19e7ff1fe62e142be47700958c14897d259b2b8235bade80aeba5134a4a9d0c2",
    f"{COMPONENT}/PrivilegeScaffoldExternalStartPanel.kt": "5a3e6324409eff5369ef368d10701795719509a744ecd2d3c8b4beea23a2da19",
    f"{COMPONENT}/PrivilegeScaffoldHeader.kt": "a5620ed323b95227fd6d55fd560d5707f4ec7124697dd1d3c71160f1678d5835",
    f"{COMPONENT}/PrivilegeScaffoldRuntimePanels.kt": "8cff65c40c1397b2e57b9b0c22ee38b2dc2c4f0fa4912614f6000d9563582aef",
    f"{COMPONENT}/PrivilegeStaticTcpPanel.kt": "2bad7658e613d0857faa5253ebad0604f1c2de12f03460fa5f6c20ccbe368176",
    f"{COMPONENT}/PrivilegeSystemPromptOverlay.kt": "b811edc6577bbb059acdba504e6eb15221f536651c59aaa494d330b2b8fc8a96",
    f"{COMPONENT}/PrivilegeTutorialButton.kt": "4c18cfdfb6faea29c2a24ab8eeae0c1adf3babaabde8f0a83a1448f1e46d680b",
    f"{COMPONENT}/PrivilegeUiIcons.kt": "66b89a0e7db94179b41e586086f2e596a80d406c558b4f9c942861c45fc94feb",
    f"{COMPONENT}/PrivilegeUiStartAction.kt": "374a44cc1b5df9ea1d55b861dafbb99cffb950fccd68adf5a2f964f09e88ba6a",
    f"{COMPONENT}/PrivilegeWirelessAdbPanel.kt": "64ce7e52ac6f5222e957eb027cf63ffb56ea52d446e8d96c370643d6c61ce403",
    "src/commonTest/kotlin/priv/kit/ui/PrivilegeUiAdbPanelStateTest.kt": "f38f4a86689b2600c60ab0b7c9a7e40f26b19dbcdd9e338a6b8b9ed2f625f986",
    "src/commonTest/kotlin/priv/kit/ui/PrivilegeUiStartActionTest.kt": "f7fe8e292d5f24c811af7ded47a5d7c2aceabd22fe6df341dee51e90dc0043fb",
}


def local_path(relative):
    # The host app uses Chinese as its default. The upstream English remains intact in values-en.
    if relative == "src/commonMain/composeResources/values/strings.xml":
        return ROOT / "src/commonMain/composeResources/values-en/strings.xml"
    return ROOT / relative.replace("src/androidHostTest/", "src/test/").replace("src/commonTest/", "src/test/")


def digest(data):
    return hashlib.sha256(data.replace(bytes((13, 10)), bytes((10,)))).hexdigest()


def restore_host_presentation(source):
    source = source.removeprefix("// GKD-XA modification: native Miuix presentation / Android R resources; see gkd-priv-ui/README.md.\n")
    source = source.replace("import priv.kit.ui.miuix.SnackbarHost\n", "import top.yukonga.miuix.kmp.basic.SnackbarHost\n")
    native = ("FabPosition", "SnackbarHost", "SnackbarHostState")
    for name in native:
        source = source.replace(f"import top.yukonga.miuix.kmp.basic.{name}\n", f"import androidx.compose.material3.{name}\n")
    for local, original in (
        ("PrivilegeMiuixTheme", "MaterialTheme"),
        ("PrivilegeScaffoldDefaults", "ScaffoldDefaults"),
        ("privilegeContentColorFor", "contentColorFor"),
    ):
        source = source.replace(f"import priv.kit.ui.miuix.{local}\n", f"import androidx.compose.material3.{original}\n")
        source = re.sub(r"\b" + local + r"\b", original, source)
    return source.replace("newestSnackbarData()", "currentSnackbarData")


def actions_under(path):
    return collections.Counter(
        name for file in path.rglob("*.kt")
        for name in re.findall(r"\bactions\.(\w+)", file.read_text(encoding="utf-8"))
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", type=Path, help="Optional official v0.20.0 repo or its priv-ui directory")
    args = parser.parse_args()
    manifest = (ROOT / "UPSTREAM.sha256").read_bytes()
    if digest(manifest) != UPSTREAM_MANIFEST_SHA256:
        raise SystemExit("UPSTREAM.sha256 differs from the pinned v0.20.0 baseline")
    original = {}
    for line in manifest.decode("utf-8").splitlines():
        sha, relative = line.split("  ", 1)
        original[relative] = sha
    failures = []
    for relative, (baseline, _) in PAIRING_PATCHES.items():
        if original.get(relative) != baseline:
            failures.append(f"pairing baseline changed or missing: {relative}")
    patches = {**PRESENTATION, **{path: local for path, (_, local) in PAIRING_PATCHES.items()}}
    expected_changes = {local_path(path).relative_to(ROOT).as_posix() for path in patches}
    expected_changes.update(PAIRING_ADDITIONS)
    upstream_local_sources = {
        local_path(path).relative_to(ROOT).as_posix()
        for path in original if path.endswith(".kt")
    }
    pairing_sources = {
        file.relative_to(ROOT).as_posix()
        for file in (ROOT / "src").rglob("*.kt")
        if "pairing" in file.relative_to(ROOT).as_posix().lower()
    }
    unlisted_pairing_sources = pairing_sources - upstream_local_sources - set(PAIRING_ADDITIONS)
    if unlisted_pairing_sources:
        failures.append(f"unlisted pairing source files: {sorted(unlisted_pairing_sources)}")
    recorded_changes = (ROOT / "MODIFIED_FILES.txt").read_text(encoding="utf-8").splitlines()
    if sorted(recorded_changes) != sorted(expected_changes):
        failures.append("modified-file inventory differs from the reviewed list")
    unchanged = 0
    for relative, sha in original.items():
        local = local_path(relative)
        if not local.is_file():
            failures.append(f"missing upstream file: {relative}")
        elif relative in patches:
            if digest(local.read_bytes()) != patches[relative]:
                failures.append(f"file differs from reviewed local patch: {relative}")
        elif digest(local.read_bytes()) != sha:
            failures.append(f"frozen backend/model/resource/test changed: {relative}")
        else:
            unchanged += 1
    for relative, sha in PAIRING_ADDITIONS.items():
        local = ROOT / relative
        if not local.is_file() or digest(local.read_bytes()) != sha:
            failures.append(f"local pairing file changed or missing: {relative}")
    fallback = ROOT / "src/commonMain/composeResources/values/strings.xml"
    if not fallback.is_file() or digest(fallback.read_bytes()) != original["src/commonMain/composeResources/values-zh/strings.xml"]:
        failures.append("default strings differ from the upstream Chinese catalog")
    host = f"{ANDROID}/PrivilegeScaffold.kt"
    if local_path(host).is_file():
        restored = restore_host_presentation(local_path(host).read_text(encoding="utf-8"))
        if digest(restored.encode()) != original[host]:
            failures.append("permission/lifecycle host differs beyond native imports, render tokens and snackbar access")
    print(f"Frozen upstream files: {unchanged}/{len(original) - len(patches)} byte-identical after LF normalization")
    if not failures:
        print(f"Pinned upstream manifest: {len(original)} files, including {len(PRESENTATION)} presentation patches")
        print(f"Pairing: {len(PAIRING_PATCHES)} baseline/local hash pairs and {len(PAIRING_ADDITIONS)} local additions verified")
        print("Permission/lifecycle host: compared after reversing presentation-only substitutions")

    sources = list((ROOT / "src").rglob("*.kt"))
    for file in sources:
        if re.search(r"^import androidx\.compose\.material(?:3)?\.", file.read_text(encoding="utf-8"), re.M):
            failures.append(f"legacy rendered component import: {file.relative_to(ROOT)}")
    strings = set()
    for file in (ROOT / "src").rglob("*.xml"):
        tree = ET.parse(file)
        if file.parent.name == "values" and file.name == "strings.xml":
            strings.update(node.attrib["name"] for node in tree.getroot())
    references = {
        name for file in sources
        for name in re.findall(r"\bR\.string\.(\w+)", file.read_text(encoding="utf-8"))
    }
    if references - strings:
        failures.append(f"unresolved Android string IDs: {sorted(references - strings)}")
    print(f"Android text resources: {len(references)} referenced IDs / {len(strings)} default strings; XML parsed")
    print("Material component imports: absent" if not any("legacy rendered" in f for f in failures) else "Material import audit FAILED")

    if args.upstream:
        upstream = args.upstream
        if (upstream / "priv-ui").is_dir():
            upstream /= "priv-ui"
        for source_set in ("androidMain", "commonMain"):
            before = actions_under(upstream / "src" / source_set)
            after = actions_under(ROOT / "src" / source_set)
            expected_extra = collections.Counter({"canInteract": 1}) if source_set == "commonMain" else collections.Counter()
            if before - after or after - before != expected_extra:
                failures.append(f"unexpected action wiring changes in {source_set}: missing={before-after}, extra={after-before}")
        print("Action dispatch references: compared with upstream (one added defensive tab interaction guard allowed)")
    print("Kotlin/Gradle compilation, unit tests and rendered/device behavior: NOT checked by this audit")
    if failures:
        raise SystemExit("\n".join(failures))
    print("PASS: bounded static fork audit")


if __name__ == "__main__":
    main()
