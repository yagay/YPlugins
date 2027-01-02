#!/usr/bin/env python3
"""Explicit completion gate: reference trees and partial ports never count as migrated."""
import argparse
import json
import re
from pathlib import Path
parser = argparse.ArgumentParser()
parser.add_argument('--require-complete', action='store_true')
args = parser.parse_args()
status = json.loads(Path('migration/status.json').read_text(encoding='utf-8'))
dirs = {p.name for p in Path('plugins').iterdir() if p.is_dir()}
if dirs != set(status):
    raise SystemExit('Missing or unexpected plugin status entries')
for legacy in (list(Path('plugins').glob('*/feature'))
               + list(Path('plugins').glob('*/rebuilt'))
               + list(Path('plugins').glob('*/ppocr-sdk'))):
    if legacy.is_dir() and not (legacy/'NOT_BUILT').is_file():
        raise SystemExit('Legacy reference tree missing NOT_BUILT marker: '+str(legacy))
report = []
for name, item in sorted(status.items()):
    base = Path('plugins') / name
    manifest = base / 'manifest.json'
    sources = list((base/'src/main').rglob('*.java')) + list((base/'src/main').rglob('*.kt'))
    active = manifest.is_file() and bool(sources)
    descriptor = json.loads(manifest.read_text(encoding='utf-8')) if active else {}
    if active and descriptor['id'] != name:
        raise SystemExit('Manifest identity mismatch: '+ name)
    authorization = None
    if active:
        capabilities = descriptor.get('capabilities')
        if descriptor.get('pluginApi') != 2 or not isinstance(capabilities, list):
            raise SystemExit('Missing hosted authorization contract: '+name)
        authorization = dict(pluginApi=descriptor['pluginApi'],
                             capabilities=[capability['id'] for capability in capabilities])
    if item['state'] not in {'reference','partial','complete'}:
        raise SystemExit('Invalid migration state: '+name)
    if active != (item['state'] != 'reference'):
        raise SystemExit('Migration state contradicts buildable sources: '+name)
    if item['state'] == 'complete' and item['remaining']:
        raise SystemExit('Complete plugin still lists missing features: '+name)
    descriptor_migration = base / 'migration.json'
    if descriptor_migration.is_file():
        migration = json.loads(descriptor_migration.read_text(encoding='utf-8'))
        declared = migration.get('migrationState', '')
        derived = ('reference' if declared == 'SOURCE_IMPORTED_NOT_RUNNABLE'
                   else 'complete' if declared in {'COMPLETE_HOSTED', 'COMPLETE'}
                   else 'partial' if declared.startswith('PARTIAL_') else '')
        if not derived:
            raise SystemExit('Unknown migrationState in migration.json: '+name)
        if item['state'] != derived:
            raise SystemExit('status.json contradicts migration.json: '+name)
        expected_pending = ', '.join(migration.get('pending', []))
        if (item['remaining'] or '').strip() != expected_pending:
            raise SystemExit('status.json remaining does not match migration.json pending: '+name)
        if active:
            pending = migration.get('pending', [])
            if declared == 'SOURCE_IMPORTED_NOT_RUNNABLE':
                raise SystemExit('Buildable plugin still declared not runnable: '+name)
            if not pending and derived != 'complete':
                raise SystemExit('Partial plugin lists no pending features: '+name)
            targets = [p for p in (base/'src/main').rglob('*Target.*')
                       if 'src/main' in p.as_posix() and p.name != 'HookTarget.java']
            for target in targets:
                data = target.read_text(encoding='utf-8')
                if 'context.hook(' not in data and 'ctx.hook(' not in data:
                    raise SystemExit('Target plugin is an empty placeholder: '+str(target))
    compose_ui = []
    for source in sources:
        data = source.read_text(encoding='utf-8')
        if re.search(r'\.services\(\)\s*\.require\(YHostedServices', data):
            raise SystemExit('Plugin must use scoped Common hosted services: '+str(source))
        if re.search(r'\b(?:YHostedViews|createPage)\b', data):
            raise SystemExit('Plugin must use Compose-only hosted UI (YHostedComposePlugin): '+str(source))
        if 'YHostedComposePlugin' in data:
            compose_ui.append(source)
            if not re.search(r'\bYHostedContent\s*\(', data):
                raise SystemExit('Compose plugin must implement YHostedContent: '+str(source))
            if re.search(r'\bandroid\.widget\.|AlertDialog\.Builder', data):
                raise SystemExit('Compose plugin contains native widget UI: '+str(source))
    if active and not compose_ui:
        raise SystemExit('Active plugin missing Compose hosted page: '+name)
    report.append(dict(id=name, state=item['state'], active=active,
                       activeSources=len(sources), authorization=authorization, remaining=item['remaining']))
print(json.dumps(report, ensure_ascii=False, indent=2))
if args.require_complete and any(r['state'] != 'complete' for r in report):
    raise SystemExit('Incomplete business migration; do not mark the migration complete')
