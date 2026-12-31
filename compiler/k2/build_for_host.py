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
    parser.add_argument("--kmr-version", help="match a -PkmrVersion override when building the model JARs")
    args = parser.parse_args()
    version = args.kmr_version or next(
        line.split("=", 1)[1].strip() for line in (ROOT / "gradle.properties").read_text().splitlines()
        if line.startswith("kmrVersion=")
    )
    deps = []
    for name in ("type", "compiler"):
        model = ROOT / name / "build/libs" / f"{name}-{version}.jar"
        if not model.is_file():
            parser.error(f"Missing {model}. Run :type:jar :compiler:jar -PkmrVersion={version} first")
        deps.append(model)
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
