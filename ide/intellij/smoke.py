"""Launch an isolated macOS IDE and exercise the actual host's Kotlin PSI and the KMR worker."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

root = Path(__file__).resolve().parent
build = root / "build"
home = Path(sys.argv[1]).resolve()
mode = sys.argv[2]
expected = {"idea": "org.jetbrains.kotlin", "studio": "org.jetbrains.kotlin", "ksharp": "dev.dotktr", "evil": "dev.evilkt.kotlin"}[mode]
launch = json.loads((home / "Resources/product-info.json").read_text())["launch"][0]
with tempfile.TemporaryDirectory(prefix="kmr-probe-", dir=build) as folder:
    box = Path(folder)
    # Same local activation convention as KSharp's Rider harness. Never bundle activation files.
    if mode in ("ksharp", "evil") and os.environ.get("KMR_RIDER_PROFILE"):
        key = Path(os.environ["KMR_RIDER_PROFILE"]) / "rider.key"
        if key.is_file():
            (box / "config").mkdir()
            (box / "config/rider.key").symlink_to(key)
    if mode == "studio":
        (box / "config").mkdir(exist_ok=True)
        (box / "config/disabled_plugins.txt").write_text("com.google.tools.ij.aiplugin\ncom.google.lightbuild.aiplugin\n")
    plugins = box / "plugins"
    probe = plugins / "probe/lib"
    probe.mkdir(parents=True)
    shutil.copy2(build / "libs/kmr-probe.jar", probe)
    archives = [build / "distributions/kmr.zip"]
    if mode == "evil":
        archives.append(build / "distributions/evil-kt-local.zip")
    if mode == "ksharp":
        archives.append(Path(sys.argv[3]))
    for archive in archives:
        with zipfile.ZipFile(archive) as z:
            z.extractall(plugins)
    sample = box / "sample"
    shutil.copytree(root.parents[1] / "examples/kjs", sample)
    args = [str((home / "Resources" / launch.get("javaExecutablePath", "../jbr/Contents/Home/bin/java")).resolve())]
    args += [v.replace("$APP_PACKAGE", str(home.parent)).replace("$IDE_HOME", str(home))
             for v in launch["additionalJvmArguments"]]
    args += ["-Xmx1700m", "-XX:ActiveProcessorCount=4", f"-Didea.home.path={home}",
             "-Djava.awt.headless=true", "-Didea.is.integration.test=true",
             "-Dintellij.startup.wizard=false", "-Didea.no.platform.update=true",
             "-Didea.no.plugins.update=true", "-Didea.suppress.statistics.report=true",
             "-Djava.nio.file.spi.DefaultFileSystemProvider=com.intellij.platform.core.nio.fs.MultiRoutingFileSystemProvider"]
    args += [f"-Didea.{name}.path={box / name}" for name in ("config", "system", "plugins", "log")]
    args += ["-cp", os.pathsep.join(str(home / "lib" / f) for f in launch["bootClassPathJarNames"]),
             launch["mainClass"], "kmrProbe", str(sample)]
    log = build / f"smoke-{mode}.log"
    with log.open("w") as output:
        timeout = 540 if os.environ.get("KMR_SMOKE_KGO") == "1" else 160
        result = subprocess.run(args, stdout=output, stderr=subprocess.STDOUT, timeout=timeout, cwd=box)
    marker = sample / "verified"
    if result.returncode or not marker.exists() or marker.read_text() != f"{expected} kjs draft=kotlin.Int":
        if (box / "log/idea.log").exists():
            shutil.copy2(box / "log/idea.log", build / f"smoke-{mode}-idea.log")
        sys.exit(f"{mode} failed ({result.returncode}), inspect {log}")
    print("PASS", marker.read_text())
