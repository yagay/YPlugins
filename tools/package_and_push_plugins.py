#!/usr/bin/env python3
"""Package locally built unsigned plugin payloads into dist_zip (gitignored).

Pushing to a device is opt-in via --push and takes the serial from ANDROID_SERIAL
or --device; no device identifier is stored in this repository. Payloads are
unsigned: install them only for local debugging with a matching YPlugs build.
"""
import argparse
import os
import pathlib
import re
import subprocess
import sys
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
VALID_ENTRY = re.compile(r"^(manifest\.json|classes\.dex|extras/(resources\.apk|assets/[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*|lib/arm64-v8a/lib[A-Za-z0-9_.-]+\.so))$")


def package(build_dir: pathlib.Path, dist_dir: pathlib.Path, plugins: list[str]) -> list[pathlib.Path]:
    dist_dir.mkdir(parents=True, exist_ok=True)
    packaged = []
    for plugin in plugins:
        plugin_build = build_dir / plugin
        manifest = plugin_build / "manifest.json"
        dex = plugin_build / "dex" / "classes.dex"
        if not (manifest.is_file() and dex.is_file()):
            print(f"Skipping incomplete build: {plugin}", file=sys.stderr)
            continue
        zip_path = dist_dir / f"{plugin}.zip"
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.write(manifest, "manifest.json")
            zf.write(dex, "classes.dex")
            extras = plugin_build / "extras"
            if extras.is_dir():
                for item in sorted(extras.rglob("*")):
                    if item.is_file():
                        name = item.relative_to(plugin_build).as_posix()
                        if not VALID_ENTRY.fullmatch(name) or item.is_symlink():
                            raise SystemExit(f"Unsafe extra entry: {name}")
                        zf.write(item, name)
        packaged.append(zip_path)
        print(f"Packaged unsigned payload: {zip_path.name}")
    return packaged


def push(files: list[pathlib.Path], device: str, remote_dir: str) -> None:
    if not files:
        raise SystemExit("No payloads to push")
    subprocess.run(["adb", "-s", device, "shell", "mkdir", "-p", remote_dir], check=True)
    for path in files:
        dest = f"{remote_dir.rstrip('/')}/{path.name}"
        subprocess.run(["adb", "-s", device, "push", str(path), dest], check=True)
        print(f"Pushed {path.name} -> {dest}")


def main() -> int:
    os.chdir(ROOT)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--push", action="store_true", help="Push packaged ZIPs with adb")
    parser.add_argument("--device", default=None, help="adb serial (default: ANDROID_SERIAL)")
    parser.add_argument("--remote-dir", default="/sdcard/Download/YPlugins")
    parser.add_argument("--dist", default="dist_zip")
    parser.add_argument("plugins", nargs="*", help="optional plugin id filter")
    args = parser.parse_args()

    all_dirs = sorted(p.name for p in (ROOT / "plugins").iterdir() if (p / "manifest.json").is_file())
    wanted = set(args.plugins) if args.plugins else set(all_dirs)
    unknown = wanted - set(all_dirs)
    if unknown:
        raise SystemExit(f"Unknown plugin id(s): {', '.join(sorted(unknown))}")
    files = package(ROOT / "build", ROOT / args.dist, [p for p in all_dirs if p in wanted])
    if args.push:
        device = args.device or os.environ.get("ANDROID_SERIAL")
        if not device:
            raise SystemExit("Specify --device or ANDROID_SERIAL for --push")
        push(files, device, args.remote_dir)
    else:
        print("Unsigned payloads are in dist_zip/ (gitignored); pass --push with --device to deploy for local debugging.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
