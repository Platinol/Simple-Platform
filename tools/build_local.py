"""Offline Java 8 build using an existing ForgeGradle 3 cache and game libraries."""
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build" / "local"
JDK = Path(os.environ["JAVA_HOME"]) / "bin"
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/forge_gradle"
LIB = Path(os.environ.get("MC_LIBRARIES", Path(os.environ.get("APPDATA", ".")) / ".minecraft/libraries"))
VERSION = "1.12.2-14.23.5.2860"
MAPPING = "snapshot_20171003-1.12"
REPO = CACHE / "minecraft_user_repo"
FORGE = REPO / "net/minecraftforge/forge"
MAPPED = VERSION + "_mapped_" + MAPPING
DEV = FORGE / MAPPED / ("forge-" + MAPPED + ".jar")
SERVER = CACHE / "mcp_repo/de/oceanlabs/mcp/mcp_config/1.12.2/joined/downloadServer/server.jar"
MAPPINGS = next((REPO / "de/oceanlabs/mcp/mcp_config").glob("*/srg_to_" + MAPPING + ".tsrg"))
SPECIAL = CACHE / "maven_downloader/net/md-5/SpecialSource/1.8.3/SpecialSource-1.8.3-shaded.jar"
DEST = ROOT / "build/libs/simple-platform-1.12.2-1.1.1.jar"


def jars():
    for spec in [
        "org/apache/logging/log4j/log4j-api/2.17.0",
        "org/apache/logging/log4j/log4j-core/2.17.0",
        "org/ow2/asm/asm-debug-all/5.2", "net/minecraft/launchwrapper/1.12",
        "org/apache/maven/maven-artifact/3.5.3", "net/sf/jopt-simple/jopt-simple/5.0.3",
        "java3d/vecmath/1.5.2", "org/jline/jline/3.5.1",
        "com/typesafe/config/1.2.1", "lzma/lzma/0.0.1",
        "org/scala-lang/scala-library/2.11.1", "net/sf/trove4j/trove4j/3.0.3"
    ]:
        yield from (LIB / spec).glob("*.jar")
    yield SERVER
    yield CACHE / "minecraft_repo/versions/1.12.2/client-extra.jar"


def cp(*paths):
    return os.pathsep.join(map(str, paths))


def run(cmd, *args):
    subprocess.run([str(JDK / cmd)] + list(map(str, args)), check=True, cwd=OUT)


def compile_tree(source_set, dest, libraries):
    files = sorted((ROOT / "src" / source_set / "java").rglob("*.java"))
    dest.mkdir(parents=True, exist_ok=True)
    run("javac", "-encoding", "UTF-8", "-proc:none", "-cp", libraries, "-d", dest, *files)


def remap(src, dst):
    # The cache maps only member names, with identical class names on both sides.
    # SpecialSource 1.8.3 cannot reverse TSRG directly.
    mapping = OUT / "mcp_to_srg.tsrg"
    with mapping.open("w", encoding="utf8") as out:
        for line in MAPPINGS.read_text(encoding="utf8").splitlines():
            fields = line.split()
            if line.startswith("\t"):
                fields[0], fields[-1] = fields[-1], fields[0]
                out.write("\t" + " ".join(fields) + "\n")
            else:
                assert fields[0] == fields[1]
                out.write(line + "\n")
    run("java", "-cp", cp(SPECIAL, src, OUT / "dev.jar", DEV, *jars()), "net.md_5.specialsource.SpecialSource",
        "--live", "--srg-in", mapping, "--in-jar", src, "--out-jar", dst, "--quiet")


def build():
    OUT.mkdir(parents=True, exist_ok=True)
    DEST.parent.mkdir(parents=True, exist_ok=True)
    classes = OUT / "classes"
    compile_tree("main", classes, cp(DEV, *jars()))
    dev_jar = OUT / "dev.jar"
    run("jar", "cf", dev_jar, "-C", classes, ".", "-C", ROOT / "src/main/resources", ".")
    remap(dev_jar, DEST)
    with ZipFile(DEST) as jar:
        assert jar.testzip() is None
        command = jar.read("dev/simpleplatform/PlatformCommand.class")
        for name in (b"func_71517_b", b"func_71518_a", b"func_184881_a", b"func_184883_a"):
            assert name in command, "Missing remapped command method " + name.decode()
    print("Built", DEST)


if __name__ == "__main__":
    build()
