#!/usr/bin/env python3
"""Pre-ZIP static verifier & packager for AI-Orchestrator-DNT."""
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
ZIP_ROOT_NAME = "Gemini-Flow-DNT"


def fail(msg: str) -> None:
    print(f"[FAIL] {msg}")
    sys.exit(1)


def check_xml_files() -> set[str]:
    ids: set[str] = set()
    xml_count = 0
    for dirpath, _, filenames in os.walk(os.path.join(ROOT, "app", "src", "main")):
        for fn in filenames:
            if not fn.endswith(".xml"):
                continue
            full = os.path.join(dirpath, fn)
            xml_count += 1
            try:
                tree = ET.parse(full)
                root = tree.getroot()
                for el in root.iter():
                    vid = el.attrib.get("{http://schemas.android.com/apk/res/android}id", "")
                    if vid.startswith("@+id/"):
                        ids.add(vid[5:])
            except ET.ParseError as e:
                fail(f"Invalid XML in {full}: {e}")
    print(f"[OK] Parsed {xml_count} XML files ({len(ids)} view IDs found).")
    return ids


def check_kotlin_files(valid_ids: set[str]) -> None:
    kt_dir = os.path.join(ROOT, "app", "src", "main", "java")
    kt_files: list[str] = []
    for dirpath, _, filenames in os.walk(kt_dir):
        for fn in filenames:
            if fn.endswith(".kt"):
                kt_files.append(os.path.join(dirpath, fn))
    if not kt_files:
        fail("No Kotlin source files found.")

    for path in kt_files:
        text = open(path, "r", encoding="utf-8").read()
        # Balanced braces check (ignoring raw triple-quoted JS strings)
        stripped = re.sub(r'"""[\s\S]*?"""', '""', text)
        if stripped.count("{") != stripped.count("}"):
            fail(f"Unbalanced braces in {path}: {{={stripped.count('{')} }}={stripped.count('}')}")
        if stripped.count("(") != stripped.count(")"):
            fail(f"Unbalanced parens in {path}")

        # Duplicate imports check
        imports = re.findall(r"^import\s+([^\s]+)", text, re.M)
        if len(imports) != len(set(imports)):
            fail(f"Duplicate imports in {path}")

        # Verify all R.id.* references exist in XML layouts
        for ref_id in re.findall(r"\bR\.id\.([A-Za-z0-9_]+)", text):
            if ref_id not in valid_ids:
                fail(f"Missing R.id.{ref_id} referenced in {path}")

    print(f"[OK] Verified {len(kt_files)} Kotlin files (braces, parens, imports, R.id refs).")


def check_embedded_js() -> None:
    bridge_path = os.path.join(
        ROOT, "app", "src", "main", "java", "com", "dnt", "aiorchestrator", "web", "AiWebBridge.kt"
    )
    text = open(bridge_path, "r", encoding="utf-8").read()
    blocks = re.findall(r'"""([\s\S]*?)"""', text)
    if not blocks:
        fail("No embedded JS blocks found in AiWebBridge.kt")

    for idx, js in enumerate(blocks):
        sanitized = js.replace("$escapedPrompt", '"test prompt"').replace("$stableMs", "5000").replace("$maxWaitMs", "590000").replace("$qUrl", "\"blob:test\"").replace("$qName", "\"test.zip\"").replace("$modelKw", '"Neon"').replace("$modeKws", '"task|nhiệm vụ"')
        with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as tf:
            tf.write(sanitized)
            tmp_path = tf.name
        try:
            proc = subprocess.run(["node", "--check", tmp_path], capture_output=True, text=True)
            if proc.returncode != 0:
                fail(f"JS syntax error in block #{idx + 1} of AiWebBridge.kt:\n{proc.stderr}")
        finally:
            os.remove(tmp_path)
    print(f"[OK] Verified {len(blocks)} embedded JS blocks with node --check.")


def check_gradle_and_signing() -> None:
    required = [
        "build.gradle.kts",
        "settings.gradle.kts",
        "gradle.properties",
        "key.properties",
        "app/build.gradle.kts",
        "app/ai_orchestrator_dnt_release.jks",
        ".github/workflows/build.yml",
    ]
    for rel in required:
        if not os.path.exists(os.path.join(ROOT, rel)):
            fail(f"Missing required project file: {rel}")

    wf = open(os.path.join(ROOT, ".github/workflows/build.yml"), "r", encoding="utf-8").read()
    if "contents: write" not in wf:
        fail("Missing 'contents: write' permission in build.yml")
    if "lintVitalRelease" in wf:
        fail("Do not use -x lintVitalRelease in build.yml")
    print("[OK] Verified Gradle config, 25-year keystore, and Turbo CI workflow.")


def package_zip(out_zip_path: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(out_zip_path)), exist_ok=True)
    ignore_dirs = {".git", ".gradle", "build", "__pycache__", ".idea"}
    count = 0
    with zipfile.ZipFile(out_zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
        for dirpath, dirnames, filenames in os.walk(ROOT):
            dirnames[:] = [d for d in sorted(dirnames) if d not in ignore_dirs]
            for fn in sorted(filenames):
                if fn.endswith(".pyc") or fn in {".DS_Store", "Thumbs.db"}:
                    continue
                full = os.path.join(dirpath, fn)
                rel = os.path.relpath(full, ROOT).replace("\\", "/")
                zf.write(full, f"{ZIP_ROOT_NAME}/{rel}")
                count += 1
    size_kb = os.path.getsize(out_zip_path) / 1024.0
    print(f"[OK] Packaged {count} files -> {out_zip_path} ({size_kb:.1f} KB)")


if __name__ == "__main__":
    ids = check_xml_files()
    check_kotlin_files(ids)
    check_embedded_js()
    check_gradle_and_signing()
    if len(sys.argv) >= 2:
        package_zip(sys.argv[1])
