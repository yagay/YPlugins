#!/usr/bin/env python3
"""Local convenience wrapper around the authoritative tools/build-plugin.sh.

All security checks (manifest, extras allowlist, forbidden legacy API scan,
SDK class isolation, single-DEX check and unit tests) live in build-plugin.sh.
This script only discovers toolchain paths from the environment and loops over
plugins; it never hardcodes machine-specific paths or bypasses validation.
"""
import os
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent


def find_sdk_root() -> pathlib.Path | None:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(key)
        if value and pathlib.Path(value).is_dir():
            return pathlib.Path(value)
    for candidate in (
        pathlib.Path.home() / "AppData/Local/Android/Sdk",
        pathlib.Path("/opt/android-sdk"),
        pathlib.Path("/usr/local/lib/android/sdk"),
    ):
        if candidate.is_dir():
            return candidate
    return None


def discover(name: str, env_key: str, candidates: list[pathlib.Path]) -> str:
    value = os.environ.get(env_key)
    if value:
        return value
    for path in candidates:
        if path.is_file():
            return str(path)
    raise SystemExit(f"Missing {name}: set {env_key} to the full path")


def main() -> int:
    os.chdir(ROOT)
    sdk = find_sdk_root()
    sdk_candidates = sorted(sdk.glob("platforms/android-37*/android.jar"), reverse=True) if sdk else []
    # Prefer the newest build-tools: older D8 cannot read Java 17 class files (major 61).
    d8_candidates = (
        sorted(sdk.glob("build-tools/*/d8"), reverse=True)
        + sorted(sdk.glob("build-tools/*/d8.bat"), reverse=True)
    ) if sdk else []
    android_jar = discover("API 37 android.jar", "ANDROID_JAR", sdk_candidates)
    d8 = discover("D8", "D8", d8_candidates)
    classpath = os.environ.get("YCOMMON_HOSTED_CLASSPATH")
    if not classpath:
        raise SystemExit(
            "Missing YCOMMON_HOSTED_CLASSPATH: export the verified YPlugs hosted classpath "
            "(see tools/prepare-sdk.sh or YPlugs :app:ycommonExportHostedClasspath)"
        )
    # Fail fast with the full SDK inventory checksum verification.
    subprocess.run([sys.executable, "tools/check-hosted-sdk.py", classpath], check=True, stdout=subprocess.DEVNULL)

    env = os.environ.copy()
    env.update({"ANDROID_JAR": android_jar, "D8": d8, "YCOMMON_HOSTED_CLASSPATH": classpath})
    env.setdefault("GRADLE", "gradle")

    plugins = [p for p in sorted((ROOT / "plugins").iterdir()) if (p / "manifest.json").is_file()]
    wanted = set(sys.argv[1:])
    if wanted:
        plugins = [p for p in plugins if p.name in wanted]
        unknown = wanted - {p.name for p in plugins}
        if unknown:
            raise SystemExit(f"Unknown plugin id(s): {', '.join(sorted(unknown))}")

    bash_exe = shutil.which("bash") or "bash"
    failed = []
    for plugin in plugins:
        result = subprocess.run([bash_exe, "tools/build-plugin.sh", plugin.name], env=env)
        if result.returncode != 0:
            failed.append(plugin.name)
    if failed:
        print("FAILED=" + ",".join(failed), file=sys.stderr)
        return 1
    print("ALL_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
