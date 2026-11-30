#!/usr/bin/env python3
"""Fast checks on the tracked files, before Gradle runs.

    python3 scripts/ci/repo_hygiene.py

Looks for merge-conflict markers, CRLF in scripts, byte order marks, large or
secret-looking files, broken JSON/manifests and Gradle modules that are listed
but missing. Standard library and git only.
"""
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TEXT = (".java", ".kts", ".gradle", ".properties", ".yml", ".yaml", ".json", ".toml", ".md", ".sh", ".py", ".txt")
MAX_BYTES = 1024 * 1024
ALLOWED_LARGE = {"gradle/wrapper/gradle-wrapper.jar"}
SECRET_NAMES = re.compile(r"(^|/)(\.env(\..*)?|.*\.(pem|key|p12|jks|keystore)|id_(rsa|ed25519)|wichtig)$", re.I)
SECRET_VALUES = [
    (re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"), "private key"),
    (re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b"), "GitHub token"),
    (re.compile(r"\bmrp_[A-Za-z0-9]{30,}\b"), "Modrinth token"),
    (re.compile(r"\bAKIA[0-9A-Z]{16}\b"), "AWS access key"),
    (re.compile(r"(?im)^\s*(reposilite_password|[a-z_]*secret[a-z_]*)\s*=\s*\S+"), "password in a properties file"),
]

problems = []


def fail(path, msg, line=None):
    problems.append(f"{path}: {msg}")
    where = f"file={path}" + (f",line={line}" if line else "")
    print(f"::error {where}::{msg}")


def tracked():
    out = subprocess.run(["git", "ls-files", "-z", "--eol"], cwd=ROOT, check=True, capture_output=True).stdout
    for entry in out.decode("utf-8").split("\0"):
        if not entry:
            continue
        info, path = entry.split("\t", 1)
        yield path, info.split()[0]  # i/lf, i/crlf, i/mixed, i/-text


def main():
    files = list(tracked())
    for path, eol in files:
        p = ROOT / path
        if not p.is_file():
            continue
        if SECRET_NAMES.search(path):
            fail(path, "secret-looking file is tracked")
        size = p.stat().st_size
        if size > MAX_BYTES and path not in ALLOWED_LARGE:
            fail(path, f"{size // 1024} KiB is larger than {MAX_BYTES // 1024} KiB; build output or a binary?")
        if path.endswith(("gradlew", ".sh", ".py", ".kts", ".java", ".yml")) and eol in ("i/crlf", "i/mixed"):
            fail(path, f"has CRLF line endings in git ({eol}); Linux runners need LF")
        if not path.endswith(TEXT) and path != "gradlew":
            continue
        raw = p.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(path, "starts with a UTF-8 byte order mark")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as e:
            fail(path, f"is not valid UTF-8 ({e})")
            continue
        for no, line in enumerate(text.splitlines(), 1):
            if re.match(r"^(<{7}|>{7})( |$)", line) or line == "=======":
                fail(path, "merge-conflict marker", no)
        for pattern, what in SECRET_VALUES:
            m = pattern.search(text)
            if what == "password in a properties file" and not path.endswith(".properties"):
                continue
            if m and not path.endswith(".md"):
                fail(path, f"looks like a {what}", text.count("\n", 0, m.start()) + 1)
        if path.endswith(".json"):
            try:
                json.loads(text)
            except ValueError as e:
                fail(path, f"invalid JSON: {e}")

    modes = subprocess.run(["git", "ls-files", "-s", "gradlew"], cwd=ROOT, capture_output=True, text=True).stdout
    if modes and not modes.startswith("100755"):
        fail("gradlew", "is not executable in git (git update-index --chmod=+x gradlew)")

    # Every module settings.gradle.kts includes must exist with a build script.
    settings = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
    modules = set(re.findall(r'include\("([^"$]+)"\)', settings))
    lists = re.search(r"val versionModules = listOf\(([^)]*)\)", settings, re.S)
    for v in re.findall(r'"([^"]+)"', lists.group(1)) if lists else []:
        modules |= {f"versions:{v}", f"fabric-versions:{v}"}
    for m in sorted(modules):
        d = ROOT / m.replace(":", "/")
        if not (d / "build.gradle.kts").is_file():
            fail("settings.gradle.kts", f"includes {m}, but {d.relative_to(ROOT)}/build.gradle.kts does not exist")

    print(f"checked {len(files)} tracked files, {len(modules)} modules")
    if problems:
        print(f"{len(problems)} problem(s)")
        sys.exit(1)
    print("repository hygiene ok")


if __name__ == "__main__":
    main()
