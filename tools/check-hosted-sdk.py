#!/usr/bin/env python3
"""Verify the full pinned runtime classpath before a plugin is compiled or signed."""
import hashlib
import json
import pathlib
import sys
import zipfile

base = pathlib.Path(sys.argv[1]).resolve()
lock = json.loads(pathlib.Path('ycommon.lock.json').read_text())
version = lock['version']
expected = {'core','ui','hook','hook-modern','dexkit','media','services','androidx','compose','web','files','sync','security','package'}
def require(ok, message):
    if not ok:
        raise SystemExit(message)
require((base/'sdk.commit').read_text().strip() == lock['commit'], 'SDK source commit differs from lock')
require((base/'sdk.version').read_text().strip() == version, 'SDK version differs from lock')
require(set((base/'sdk.modules').read_text().splitlines()) == expected, 'Incomplete SDK profile')
jars = []
seen = set()
modules = set()
shared = set()
for line in (base/'classpath.tsv').read_text().splitlines():
    coord, filename, digest = line.split('\t')
    group, artifact, resolved = coord.split(':')
    require(pathlib.Path(filename).name == filename and filename.endswith('.jar') and filename not in seen, 'Invalid classpath entry')
    seen.add(filename)
    path = base/filename
    require(path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == digest, 'SDK checksum mismatch: '+filename)
    if group == 'com.yagay.ycommon':
        require(resolved == version, 'SDK dependency version drift')
        if artifact.startswith('common-'):
            modules.add(artifact[7:])
    require(not (group == 'io.github.libxposed' and artifact == 'api'), 'Raw LSPosed API in runtime')
    jars.append(str(path))
    if len(sys.argv) > 2:
        with zipfile.ZipFile(path) as archive:
            shared.update(n for n in archive.namelist() if n.endswith('.class'))
require(expected <= modules, 'SDK JARs missing: '+str(expected-modules))
require(seen == {p.name for p in base.glob('*.jar')}, 'Unlisted SDK jars')
args = [a for a in sys.argv[2:] if a != '--lines']
if args:
    with zipfile.ZipFile(args[0]) as payload:
        for name in payload.namelist():
            if name.endswith('.class'):
                require(name not in shared and not name.startswith(('com/yagay/common/','com/yagay/hook/','androidx/','kotlin/','kotlinx/','io/github/libxposed/','de/robv/android/xposed/')), 'Shared class packaged: '+name)
if '--lines' in sys.argv[2:]:
    sys.stdout.buffer.write(('\n'.join(jars)+'\n').encode('utf-8'))
else:
    print(':'.join(jars))
