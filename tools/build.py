# SPDX-License-Identifier: GPL-3.0-only
"""Build a standalone B42 mod from verified dependencies and a local game."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build"
VERSION = "0.23.11"
NAME = "PZVulkanFramework"
GAME_HASH = "88987df1947615122ef2e565f16ea61ad8c090e32107efed7511416ca45e436f"
BUDDY_HASH = "eb79b9876332010733a8e0d7ce4fe0377846059a9e28859029e2a0fb449f6cf2"
MAVEN = "https://repo.maven.apache.org/maven2/org/lwjgl"
FSR = ("https://raw.githubusercontent.com/GPUOpen-Effects/FidelityFX-FSR/"
       "a21ffb8f6c13233ba336352bdff293894c706575/ffx-fsr/")
DEPS = {
    f"{MAVEN}/lwjgl-vulkan/3.4.1/lwjgl-vulkan-3.4.1.jar":
        "7f39be7c1e7b14b47d18ec5e23dd25240d2e41c090393524615d760203bf14a6",
    f"{MAVEN}/lwjgl-shaderc/3.4.1/lwjgl-shaderc-3.4.1.jar":
        "72293c0d58aa07205f67233efed3769111e8312c73bd8e1f4c13a44ab255f27f",
    f"{MAVEN}/lwjgl-shaderc/3.4.1/lwjgl-shaderc-3.4.1-natives-windows.jar":
        "d1449f6e4969797230545ec77c2f7478862379e586b35530c3d3651c926cc9ca",
    FSR + "ffx_a.h": "f60e2722fcd13989523b9164d776ab382b3692791767f3bf8bb19967f763f3fb",
    FSR + "ffx_fsr1.h": "93c3922362ea7fc99cbcc698ca30c98de4f8c246d1fbb0b09e015ddef38ce3a5",
}


def find_game():
    if os.name == "nt":
        import winreg
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Valve\Steam") as key:
                steam = Path(winreg.QueryValueEx(key, "SteamPath")[0])
            locations = steam / "steamapps/libraryfolders.vdf"
            roots = [steam]
            if locations.exists():
                paths = re.findall(r'"path"\s+"([^"]+)"', locations.read_text("utf-8"))
                roots.extend(Path(p.replace("\\\\", "\\")) for p in paths)
            for root in roots:
                game = root / "steamapps/common/ProjectZomboid"
                if (game / "projectzomboid.jar").is_file():
                    return game
        except OSError:
            pass
    raise SystemExit("Game not found. Set PZ_GAME_ROOT or use --game DIRECTORY.")


def verify(path, expected):
    if not path.is_file():
        raise SystemExit(f"Missing dependency {path.name}")
    with path.open("rb") as file:
        actual = hashlib.file_digest(file, "sha256").hexdigest()
    if actual != expected:
        raise SystemExit(f"Unsupported or damaged {path.name}. SHA-256 {actual}")


def dependency(url, expected):
    path = OUT / "deps" / url.rsplit("/", 1)[1]
    if not path.exists():
        print(f"Fetching {path.name}", flush=True)
        with urllib.request.urlopen(url, timeout=25) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != expected:
            raise SystemExit(f"Unexpected digest for {path.name}")
        path.write_bytes(data)
    verify(path, expected)
    return path


def archive(path, entries):
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as out:
        for name, data in sorted(entries.items()):
            info = zipfile.ZipInfo(name)
            info.create_system = 0
            info.external_attr = 0x20
            out.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)


def files(base):
    return {f.relative_to(base).as_posix(): f.read_bytes()
            for f in base.rglob("*") if f.is_file()}


def source_archive():
    names = [".gitignore", ".gitattributes", "LICENSE", "mod.info", "README.md",
             "README_RU.md", "CHANGELOG.md", "THIRD_PARTY_NOTICES.md"]
    sources = {name: (ROOT / name).read_bytes() for name in names}
    patterns = ("src/**/*.java", "shaders/*.vert", "shaders/*.frag", "lua/*.lua",
                "tools/build.py", "tools/Compile.java", "tests/*.java", "licenses/*.txt")
    for pattern in patterns:
        for path in ROOT.glob(pattern):
            if path.resolve() != path or not path.is_file():
                raise SystemExit("Unexpected source path")
            sources[path.relative_to(ROOT).as_posix()] = path.read_bytes()
    target = OUT / f"{NAME}-{VERSION}-source.zip"
    archive(target, {f"{NAME}-{VERSION}/{k}": v for k, v in sources.items()})
    print(f"Built {target}")


def package(deps):
    entries = files(OUT / "classes")
    if any(not k.startswith("pzvk/vulkan/") or not k.endswith(".class") for k in entries):
        raise SystemExit("Unexpected compiler output")
    entries["META-INF/MANIFEST.MF"] = (
        f"Manifest-Version: 1.0\r\nImplementation-Title: {NAME}\r\n"
        f"Implementation-Version: {VERSION}\r\n\r\n").encode()
    dll = "windows/x64/org/lwjgl/shaderc/shaderc.dll"
    for dep in deps:
        if dep.suffix == ".h":
            entries["pzvk/vulkan/fsr1/" + dep.name] = dep.read_bytes()
            continue
        with zipfile.ZipFile(dep) as jar:
            for name in jar.namelist():
                binding = name.startswith(("org/lwjgl/vulkan/", "org/lwjgl/util/shaderc/"))
                if (binding and name.endswith(".class")) or name in (
                        dll, "META-INF/" + dll + ".sha1", "META-INF/" + dll + ".git"):
                    entries[name] = jar.read(name)
    for path in (OUT / "spv").glob("*.spv"):
        entries["pzvk/vulkan/shaders/" + path.name] = path.read_bytes()
    if dll not in entries:
        raise SystemExit("Missing shader compiler native library")
    mod = OUT / NAME
    for path in [ROOT / "LICENSE", ROOT / "THIRD_PARTY_NOTICES.md",
                 *sorted((ROOT / "licenses").glob("*.txt"))]:
        entries["META-INF/licenses/" + path.name] = path.read_bytes()
        dest = mod / "common" / path.relative_to(ROOT)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, dest)
    archive(mod / "42/media/java" / (NAME + ".jar"), entries)
    shutil.copyfile(ROOT / "mod.info", mod / "42/mod.info")
    lua = mod / "common/media/lua/client/PZVK"
    lua.mkdir(parents=True)
    for path in (ROOT / "lua").glob("*.lua"):
        shutil.copyfile(path, lua / path.name)
    source_archive()
    target = OUT / f"{NAME}-{VERSION}.zip"
    archive(target, {NAME + "/" + key: value for key, value in files(mod).items()})
    print(f"Built {target}")


def jdk(tool):
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / (tool + ".exe")) if home else tool


def compile_java(group, output, cp):
    args = OUT / (output + ".args")
    args.write_text("".join(f'"{p.relative_to(ROOT).as_posix()}"\n'
                            for p in sorted((ROOT / group).rglob("*.java"))), "utf-8")
    subprocess.run([jdk("javac"), "--release", "17", "-proc:none", "-encoding", "UTF-8",
                    "-d", OUT / output, "-cp", cp, "@" + str(args)], cwd=ROOT, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--game", type=Path, default=os.environ.get("PZ_GAME_ROOT"))
    parser.add_argument("--test", action="store_true", help="Run CPU checks without starting PZ")
    parser.add_argument("--gpu-test", action="store_true", help="Run offscreen Vulkan checks with validation")
    parser.add_argument("--clean", action="store_true", help="Remove local build output and exit")
    args = parser.parse_args()
    if OUT.is_symlink() or OUT.resolve() != ROOT / "build" or OUT.is_junction():
        raise SystemExit("Refusing redirected build directory")
    if args.clean:
        if OUT.is_dir():
            shutil.rmtree(OUT)
        return
    game = (args.game or find_game()).resolve()
    pz, zb = game / "projectzomboid.jar", game / "ZombieBuddy.jar"
    verify(pz, GAME_HASH)
    verify(zb, BUDDY_HASH)
    (OUT / "deps").mkdir(parents=True, exist_ok=True)
    if (OUT / "deps").is_junction() or (OUT / "deps").is_symlink():
        raise SystemExit("Refusing redirected dependency directory")
    for folder in ("classes", "compiler", "checks", "spv", NAME):
        target = OUT / folder
        if target.is_junction() or target.is_symlink():
            raise SystemExit(f"Refusing redirected output {folder}")
        if target.exists():
            shutil.rmtree(target)
    deps = [dependency(url, digest) for url, digest in DEPS.items()]
    cp = os.pathsep.join(str(p) for p in [pz, zb, *deps] if p.suffix == ".jar")
    compile_java("src", "classes", cp)
    compile_java("tools", "compiler", cp)
    shaders = sorted(p for p in (ROOT / "shaders").iterdir() if p.suffix in (".vert", ".frag"))
    java = [jdk("java"), "--enable-native-access=ALL-UNNAMED", "-cp"]
    subprocess.run([*java, str(OUT / "compiler") + os.pathsep + cp,
                    "Compile", OUT / "spv", *shaders], check=True, cwd=ROOT)
    package(deps)
    mod_jar = OUT / NAME / "42/media/java" / (NAME + ".jar")
    runtime = os.pathsep.join(map(str, (OUT / "checks", mod_jar, pz, zb)))
    if args.test or args.gpu_test:
        cp = str(mod_jar) + os.pathsep + cp
        compile_java("tests", "checks", cp)
        for test in (["Hooks"], ["pzvk.vulkan.WorldReadyPolicyTest"],
                     ["pzvk.vulkan.FoundationCpuTest"], ["pzvk.vulkan.NonpackedGrayPngTest"]):
            subprocess.run([*java, runtime, *test], check=True, cwd=OUT)
    if args.gpu_test:
        env = dict(os.environ, VK_INSTANCE_LAYERS="VK_LAYER_KHRONOS_validation")
        subprocess.run([jdk("java"), "--enable-native-access=ALL-UNNAMED",
                        "-Dpz.vulkan.stage3Validation=true", "-Dpz.vulkan.foundationValidation=true",
                        "-cp", runtime, "pzvk.vulkan.FoundationGpuTest"],
                       env=env, cwd=OUT, check=True, timeout=60)


if __name__ == "__main__":
    main()
