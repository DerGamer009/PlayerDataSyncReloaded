#!/usr/bin/env python3
"""Checks the built jars and the release metadata before anything is published.

    python3 scripts/ci/verify_release.py [libs-dir]

libs-dir defaults to build/libs. Every problem is printed; the exit code is 1 if
there was at least one. Standard library only, so it runs on any runner.
"""
import json
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LIBS = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "build" / "libs"
BASE = "de/craftingstudiopro/playerDataSyncReloaded"

problems = []


def fail(msg):
    problems.append(msg)
    print(f"::error::{msg}")


def ok(msg):
    print(f"ok  {msg}")


def read(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


def version():
    m = re.search(r"^version=(.+)$", read("gradle.properties"), re.M)
    if not m:
        raise SystemExit("gradle.properties has no version=")
    return m.group(1).strip()


def class_exists(names, fqcn):
    return fqcn.replace(".", "/") + ".class" in names


def open_jar(name, min_kib):
    path = LIBS / name
    if not path.is_file():
        fail(f"{name} is missing in {LIBS}")
        return None, set()
    z = zipfile.ZipFile(path)
    bad = z.testzip()
    if bad:
        fail(f"{name}: corrupt entry {bad}")
    names = set(z.namelist())
    size = path.stat().st_size
    ok(f"{name} ({size // 1024} KiB, {len(names)} entries)")
    if size < min_kib * 1024:
        fail(f"{name} is only {size} bytes (expected at least {min_kib} KiB); the build probably left something out")
    return z, names


def no_stray_files(jar, names):
    # Leftovers that should never ship: source files, IDE files, secrets.
    for n in names:
        low = n.lower()
        if low.endswith((".java", ".kt", ".iml")) or low.startswith((".idea/", ".gradle/")):
            fail(f"{jar}: unexpected file {n}")
        if re.search(r"(^|/)(\.env|.*\.pem|.*\.key|id_rsa|id_ed25519)$", low):
            fail(f"{jar}: looks like a secret: {n}")


def check_changelog(v):
    text = read("CHANGELOG.md")
    if not re.search(rf"^## \[{re.escape(v)}\] - \d{{4}}-\d{{2}}-\d{{2}}$", text, re.M):
        fail(f"CHANGELOG.md has no '## [{v}] - YYYY-MM-DD' heading")
    else:
        ok(f"CHANGELOG.md has an entry for {v}")
    first = re.search(r"^## \[([^\]]+)\]", text, re.M)
    if first and first.group(1) not in (v, "Unreleased"):
        fail(f"the newest CHANGELOG.md entry is {first.group(1)}, not {v}")


def check_paper(v):
    jar = f"PlayerDataSyncReloaded-{v}.jar"
    z, names = open_jar(jar, 1024)
    if not z:
        return
    no_stray_files(jar, names)
    if "plugin.yml" not in names:
        fail(f"{jar}: no plugin.yml")
        return
    yml = z.read("plugin.yml").decode("utf-8")
    got = re.search(r"^version:\s*'?([^'\n]+)'?", yml, re.M)
    if not got or got.group(1) != v:
        fail(f"{jar}: plugin.yml version is {got.group(1) if got else 'missing'}, expected {v}")
    main = re.search(r"^main:\s*(\S+)", yml, re.M)
    if not main or not class_exists(names, main.group(1)):
        fail(f"{jar}: main class {main.group(1) if main else '?'} is not in the jar")
    if "${" in yml:
        fail(f"{jar}: plugin.yml still has an unexpanded placeholder")

    # Every handler the plugin can pick must be in the jar.
    source = read(f"plugin/src/main/java/{BASE}/PlayerDataSyncReloaded.java")
    handlers = sorted(set(re.findall(r"playerDataSyncReloaded\.(v\d+_\d+(?:_R\d+)?)\.VersionHandlerImpl", source)))
    for h in handlers:
        if not class_exists(names, f"{BASE}/{h}/VersionHandlerImpl".replace("/", ".")):
            fail(f"{jar}: handler {h} is referenced but not bundled")
    ok(f"{jar}: plugin.yml {v}, handlers {', '.join(handlers)}")


def check_velocity(v):
    jar = f"PlayerDataSyncReloaded-Velocity-{v}.jar"
    z, names = open_jar(jar, 4)
    if not z:
        return
    no_stray_files(jar, names)
    try:
        meta = json.loads(z.read("velocity-plugin.json"))
    except (KeyError, ValueError) as e:
        fail(f"{jar}: velocity-plugin.json missing or invalid ({e})")
        return
    if meta.get("version") != v:
        fail(f"{jar}: velocity-plugin.json version is {meta.get('version')}, expected {v}")
    if not class_exists(names, meta.get("main", "")):
        fail(f"{jar}: main class {meta.get('main')} is not in the jar")
    ok(f"{jar}: velocity-plugin.json {v}")


def check_fabric(v):
    jar = f"PlayerDataSyncReloaded-Fabric-{v}.jar"
    z, names = open_jar(jar, 1024)
    if not z:
        return
    no_stray_files(jar, names)
    try:
        meta = json.loads(z.read("fabric.mod.json"))
    except (KeyError, ValueError) as e:
        fail(f"{jar}: fabric.mod.json missing or invalid ({e})")
        return
    if meta.get("version") != v:
        fail(f"{jar}: fabric.mod.json version is {meta.get('version')}, expected {v}")
    for kind, entries in meta.get("entrypoints", {}).items():
        for e in entries:
            target = e if isinstance(e, str) else e.get("value", "")
            if not class_exists(names, target.split("::")[0]):
                fail(f"{jar}: {kind} entrypoint {target} is not in the jar")
    for lib in ("com/google/gson/", "org/slf4j/"):
        if any(n.startswith(lib) for n in names):
            fail(f"{jar}: bundles {lib} although Minecraft ships it")

    bundled = {n.split("/")[4] for n in names
               if n.startswith(f"{BASE}/fabric/") and n.count("/") > 4 and n.endswith(".class")}
    gradle = read("fabric/build.gradle.kts")
    listed = set(re.findall(r'"(v\d+_\d+_R\d+)"', re.search(r"val adapters = listOf\(([^)]*)\)", gradle).group(1)))
    settings = read("settings.gradle.kts")
    included = set(re.findall(r'"(v\d+_\d+_R\d+)"', re.search(r"val versionModules = listOf\(([^)]*)\)", settings, re.S).group(1)))
    included |= set(re.findall(r'include\("fabric-versions:(v\d+_\d+_R\d+)"\)', settings))
    versions = read(f"common/src/main/java/{BASE}/common/util/Versions.java")
    body = versions[versions.index("fabricAdapterFor"):]
    chosen = set(re.findall(r'return "(v\d+_\d+_R\d+)"', body))

    for a in sorted(listed - included):
        fail(f"fabric/build.gradle.kts bundles {a}, but settings.gradle.kts does not include fabric-versions:{a}")
    for a in sorted(chosen - bundled):
        fail(f"Versions.fabricAdapterFor can pick {a}, but {jar} does not contain it")
    for a in sorted(listed - bundled):
        fail(f"{jar}: adapter {a} is listed in fabric/build.gradle.kts but has no classes in the jar")
    for a in sorted(bundled):
        if not class_exists(names, f"{BASE}/fabric/{a}/PlayerDataSyncFabric".replace("/", ".")):
            fail(f"{jar}: adapter {a} has no PlayerDataSyncFabric class (the bootstrap loads that name)")
        mod = ROOT / f"fabric-versions/{a}/src/main/resources/fabric.mod.json"
        if mod.is_file():
            mc = json.loads(mod.read_text(encoding="utf-8")).get("depends", {}).get("minecraft")
            ranges = meta.get("depends", {}).get("minecraft", [])
            ranges = ranges if isinstance(ranges, list) else [ranges]
            if isinstance(mc, str) and re.fullmatch(r"[\d.]+", mc) and mc not in ranges and not mc.startswith("26."):
                fail(f"{jar}: adapter {a} targets Minecraft {mc}, which the bundle's depends.minecraft does not allow")
    ok(f"{jar}: adapters {', '.join(sorted(bundled))}")


def main():
    v = version()
    print(f"version {v}, jars in {LIBS}")
    if not re.fullmatch(r"\d{2}\.\d{1,2}-(Alpha|Beta|RC)\.\d+|\d{2}\.\d{1,2}-(Stable|Release)", v):
        fail(f"version {v} does not follow YY.M-Channel(.N), e.g. 26.12-Alpha.4 or 26.11-Stable")
    check_changelog(v)
    check_paper(v)
    check_velocity(v)
    check_fabric(v)
    if problems:
        print(f"\n{len(problems)} problem(s)")
        sys.exit(1)
    print("\nall release checks passed")


if __name__ == "__main__":
    main()
