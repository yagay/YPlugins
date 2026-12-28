import pathlib, zipfile, subprocess, shutil, json

def main():
    build_dir = pathlib.Path('build')
    dist_dir = pathlib.Path('dist_zip')
    if dist_dir.exists(): shutil.rmtree(dist_dir)
    dist_dir.mkdir(parents=True, exist_ok=True)

    device_serial = "adb-3B15B100PLC00000-YwQgmW._adb-tls-connect._tcp"

    all_plugins = ['ydiag', 'ydownload', 'yentrycleaner', 'yfiles', 'yfloat', 'yminiguard', 'ynfc', 'ynotify', 'yparam', 'ypower', 'ytaskmanager']

    zipped_files = []
    for plugin in all_plugins:
        plugin_build = build_dir / plugin
        if not plugin_build.exists():
            print(f"Skipping missing build: {plugin}")
            continue

        zip_path = dist_dir / f"{plugin}.zip"
        with zipfile.ZipFile(zip_path, 'w', zipfile.ZIP_DEFLATED) as zf:
            # manifest.json
            manifest_file = plugin_build / 'manifest.json'
            if manifest_file.exists():
                zf.write(manifest_file, 'manifest.json')

            # classes.dex
            dex_file = plugin_build / 'dex' / 'classes.dex'
            if dex_file.exists():
                zf.write(dex_file, 'classes.dex')

            # extras/
            extras_dir = plugin_build / 'extras'
            if extras_dir.exists():
                for f in extras_dir.rglob('*'):
                    if f.is_file():
                        rel = f.relative_to(plugin_build)
                        zf.write(f, rel.as_posix())

        zipped_files.append(zip_path)
        print(f"Packaged payload ZIP: {zip_path.name}")

    # Create remote folder on phone
    subprocess.run(['adb', '-s', device_serial, 'shell', 'mkdir', '-p', '/sdcard/Download/YPlugins/'], check=True)

    # Push zipped payloads
    for zp in zipped_files:
        remote_dest = f"/sdcard/Download/YPlugins/{zp.name}"
        subprocess.run(['adb', '-s', device_serial, 'push', str(zp), remote_dest], check=True)
        print(f"Pushed {zp.name} to {remote_dest}")

if __name__ == '__main__':
    main()
