import subprocess, pathlib, json, sys, shutil, zipfile

def main():
    sdk_dir = pathlib.Path('C:/Users/jieei/AndroidStudioProjects/YPlugs/app/build/ycommon/hosted-classpath')
    android_jar = 'C:/Users/jieei/AppData/Local/Android/Sdk/platforms/android-37.0/android.jar'
    d8_jar = 'C:/Users/jieei/AppData/Local/Android/Sdk/build-tools/36.0.0/lib/d8.jar'
    aapt2_exe = 'C:/Users/jieei/AppData/Local/Android/Sdk/build-tools/36.0.0/aapt2.exe'
    gradle_bat = 'C:/Users/jieei/AndroidStudioProjects/YPlugs/gradlew.bat'
    java_exe = 'C:/Program Files/Android/Android Studio/jbr/bin/java.exe'

    tsv = (sdk_dir / 'classpath.tsv').read_text(encoding='utf-8')
    jars = [str(sdk_dir / line.split('\t')[1]) for line in tsv.splitlines() if line.strip()]
    win_cp = ';'.join(jars)

    all_plugins = ['ydiag', 'ydownload', 'yentrycleaner', 'yfiles', 'yfloat', 'yminiguard', 'ynfc', 'ynotify', 'yparam', 'ypower', 'ytaskmanager']

    for plugin in all_plugins:
        out = pathlib.Path(f'build/{plugin}')
        if out.exists(): shutil.rmtree(out)
        (out/'classes').mkdir(parents=True, exist_ok=True)
        (out/'dex').mkdir(parents=True, exist_ok=True)
        (out/'extras').mkdir(parents=True, exist_ok=True)
        (out/'generated-r').mkdir(parents=True, exist_ok=True)

        # Check res
        res_dir = pathlib.Path(f'plugins/{plugin}/src/main/res')
        if res_dir.exists():
            pkg = f'com.yagay.yplugins.{plugin.replace("-", "_")}.resources'
            rf = pathlib.Path(f'plugins/{plugin}/resource-package.txt')
            if rf.exists(): pkg = rf.read_text().strip()
            manifest_xml = f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{pkg}"><application android:hasCode="false"/></manifest>'
            (out/'resource-manifest.xml').write_text(manifest_xml)
            subprocess.run([aapt2_exe, 'compile', '--dir', str(res_dir), '-o', str(out/'compiled-res.zip')], check=True)
            subprocess.run([aapt2_exe, 'link', '-I', android_jar, '--manifest', str(out/'resource-manifest.xml'), '--min-sdk-version', '31', '--target-sdk-version', '37', '--java', str(out/'generated-r'), '-o', str(out/'extras/resources.apk'), str(out/'compiled-res.zip')], check=True)

        kt_dir = pathlib.Path(f'plugins/{plugin}/src/main/kotlin')
        if kt_dir.exists():
            plugin_abs = pathlib.Path(f'plugins/{plugin}').resolve()
            classpath_abs = sdk_dir.resolve()
            gen_r_abs = (out/'generated-r').resolve()

            subprocess.run([gradle_bat, '-p', 'tools/payload-compiler', '--no-daemon', ':assembleRelease',
                            f'-PpayloadDir={plugin_abs}', f'-PhostedClasspath={classpath_abs}', f'-PgeneratedR={gen_r_abs}'], check=True)
            aar = pathlib.Path('tools/payload-compiler/build/outputs/aar/hosted-payload-release.aar')
            if not aar.exists(): raise RuntimeError(f'AAR missing for {plugin}')
            with zipfile.ZipFile(aar) as zf:
                zf.extract('classes.jar', out)
            shutil.move(out/'classes.jar', out/'plugin.jar')
        else:
            sources = [str(p) for p in (pathlib.Path(f'plugins/{plugin}/src/main/java')).rglob('*.java')]
            sources += [str(p) for p in (out/'generated-r').rglob('*.java')]
            if not sources: continue

            sources_file = out/'sources.txt'
            sources_file.write_text('\n'.join(sources))

            cmd_javac = ['javac', '--release', '17', '-classpath', f'{android_jar};{win_cp}', '-d', str(out/'classes'), f'@{sources_file}']
            subprocess.run(cmd_javac, check=True)
            subprocess.run(['jar', 'cf', str(out/'plugin.jar'), '-C', str(out/'classes'), '.'], check=True)

        # D8 via java -cp d8.jar
        d8_cmd = [java_exe, '-cp', d8_jar, 'com.android.tools.r8.D8', '--min-api', '31', '--lib', android_jar]
        for j in jars:
            d8_cmd.extend(['--classpath', j])
        d8_cmd.extend(['--output', str(out/'dex'), str(out/'plugin.jar')])
        subprocess.run(d8_cmd, check=True)

        # Write manifest
        manifest = json.load(open(f'plugins/{plugin}/manifest.json'))
        manifest['sdkVersion'] = json.load(open('ycommon.lock.json'))['version']
        (out/'manifest.json').write_text(json.dumps(manifest, separators=(',', ':')))
        print(f'Successfully compiled payload: {plugin}')

if __name__ == '__main__':
    main()
