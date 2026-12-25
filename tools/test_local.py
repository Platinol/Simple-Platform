"""Run integration tests against the actual SRG-mapped distribution jar."""
import sys
from build_local import *

build()
tests = OUT / "tests"
compile_tree("test", tests, cp(OUT / "dev.jar", DEV, *jars()))
run("jar", "cf", "tests-dev.jar", "-C", tests, ".")
remap(OUT / "tests-dev.jar", OUT / "tests.jar")
forge = OUT / "forge-srg-runtime.jar"
if not forge.exists():
    # Use the access-transformed Forge library, with runtime member names.
    remap(DEV, forge)
runtime = cp(OUT / "tests.jar", DEST, forge, *jars())
config = "-Dlog4j.configurationFile=" + (ROOT / "tools/log4j2-test.xml").as_uri()
run("java", config, "-cp", runtime, "dev.simpleplatform.PrepareEvents")
run("java", "-ea", "-Xmx768m", config, "-cp", cp(OUT / "events", runtime), "dev.simpleplatform.PlatformTest", *sys.argv[1:])
