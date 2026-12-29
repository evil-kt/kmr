#!/usr/bin/env python3
"""Build the version-bound KMR bridge against a host's local K2 distribution."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SOURCES = ROOT / "compiler/k2/src/main/kotlin"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lib", type=Path, required=True, help="trusted directory with one Kotlin compiler and its dependencies")
    parser.add_argument("--out", type=Path, required=True, help="output JAR for this K2 version")
    args = parser.parse_args()
    deps = []
    for name in ("type", "compiler"):
        matches = list((ROOT / name / "build/libs").glob(name + "-*.jar"))
        if len(matches) != 1:
            parser.error(f"Run :type:jar :compiler:jar in {ROOT} first")
        deps.extend(matches)
    if len(list(args.lib.glob("kotlin-compiler-embeddable-*.jar"))) != 1:
        parser.error("Expected one kotlin-compiler-embeddable distribution")
    compiler = os.pathsep.join(str(p) for p in sorted(args.lib.glob("*.jar"))
                               if p.name.startswith(("kotlin-", "kotlinx-", "annotations-", "trove4j-")))
    cp = os.pathsep.join([compiler, *map(str, deps)])
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.out.parent) as tmp:
        jar = Path(tmp) / "kmr-k2.jar"
        subprocess.run([
            "java", "-XX:ActiveProcessorCount=3", "-Xmx1800m", "-cp", compiler,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
            "-jvm-target", "21", "-cp", cp, "-d", jar, *sorted(SOURCES.rglob("*.kt")),
        ], check=True)
        jar.replace(args.out)
    print("Built", args.out)


if __name__ == "__main__":
    main()
