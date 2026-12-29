"""Recreate both binding fixtures from built kjs and kgo checkouts in throwaway copies."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

examples = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("--kjs", required=True, type=Path)
parser.add_argument("--kgo", required=True, type=Path)
args = parser.parse_args()
cli = examples.parent / "compiler/jvm/build/install/kmr/bin/kmr"


def stdout(*command):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE).stdout


with tempfile.TemporaryDirectory(prefix="kmr-interop-") as temp:
    for name in ("kjs", "kgo"):
        folder = Path(temp) / name
        shutil.copytree(examples / name, folder)
        if name == "kjs":
            output = stdout("node", folder / "export.mjs", args.kjs.resolve())
            (folder / "hints.json").write_text(output)
            expected = {"total": "kotlin.Double", "title": "kotlin.String"}
        else:
            output = stdout(args.kgo.resolve() / "kgo", "-C", folder, "kgobind")
            (folder / "kgobind.json").write_text(output)
            expected = {"message": "kotlin.String"}
        result = json.loads(stdout(cli, folder / "kmr.json"))
        found = {d["name"]: d.get("type") for d in result["declarations"]}
        if result["target"] != name or any(found.get(k) != v for k, v in expected.items()):
            raise RuntimeError(result)
        if not any(r["target"]["path"].startswith("bindings/") for r in result["references"]):
            raise RuntimeError("Expected a reference to a generated declaration")
        print(name, "PASS", expected)
