"""Source manifest audit at the reviewed base, not an AGP merger or DEX inspector."""
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[4]
BASE = '82b8bb41'
APP = 'app.smallthingz.reverb'
A = '{http://schemas.android.com/apk/res/android}'
KINDS = {'activity', 'activity-alias', 'service', 'receiver', 'provider'}


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT)


def tree(node):
    return node.tag, tuple(sorted(node.attrib.items())), tuple(tree(child) for child in node)


def inventory(data):
    root = ET.fromstring(data)
    rows = {}
    def add(node, children=True):
        name = node.get(A + 'name')
        if not name:
            raise ValueError('unnamed ' + node.tag)
        if name.startswith('.'):
            name = APP + name
        elif '.' not in name and not name.startswith('${'):
            name = APP + '.' + name
        key = node.tag, name
        if key in rows:
            raise ValueError(f'duplicate {key}')
        rows[key] = tree(node) if children else (node.tag, tuple(sorted(node.attrib.items())))
    for node in root.findall('instrumentation'):
        add(node)
    for app in root.findall('application'):
        if app.get(A + 'name'):
            add(app, False)
        for child in app:
            if child.tag in KINDS:
                add(child)
    return rows


# Reviewed ownership is explicit, not inferred from extending an Android class.
OWNERS = {}
def group(role, *names):
    for name in names:
        OWNERS[APP + '.' + name] = role

group('app lifecycle/policy', 'ReverbApplication', 'MainActivity', 'RecordingOpenActivity',
      'BootResumeActivity', 'ReverbService', 'RecordingPlaybackService',
      'VerifiedRecordingProvider', 'VerifiedRecordingFileProvider')
group('managed broadcast handoff (no native policy)', 'BootCompletedReceiver')
group('tile identity/config; inherited app TileService lifecycle',
      'LoopingRecordingTileService', 'OneShotRecordingTileService', 'LoopingQuickSaveTileService',
      'OneShotQuickSaveTileService', *(f'QuickSaveTile{i}' for i in range(3, 9)))
group('debug or qualification lifecycle', 'DebugUiInitializer', 'DebugUiCommandReceiver',
      'DebugCommandReceiver', 'DebugUiInstrumentation', 'ReliabilityInstrumentation',
      'ReleasedMainActivityOracle', 'NativeParityActivity', 'CaptureFrameIdentityService',
      'DurableDocumentFixtureProvider', 'ReliabilityDocumentsProvider')
for name in ('android.app.Application', 'androidx.activity.ComponentActivity',
             'androidx.startup.InitializationProvider', 'androidx.profileinstaller.ProfileInstallReceiver'):
    OWNERS[name] = 'framework/dependency'
OWNERS['${reliabilityApplicationClass}'] = 'fixture-selected Application: framework or ReverbApplication'


def compare(old, new, what):
    if old != new:
        raise ValueError(f'{what}: differs from reviewed base {BASE}')


def check():
    pattern = 'app/src/*/AndroidManifest.xml'
    old = git('ls-tree', '-r', '--name-only', BASE, 'app/src').decode().splitlines()
    manifests = sorted(p for p in old if Path(p).match(pattern))
    compare(manifests, sorted(str(p.relative_to(ROOT)) for p in ROOT.glob(pattern)), 'source manifests')
    # Use the ordinary Debug/Release source selector also used by the native-only audit.
    sys.path.insert(0, str(ROOT / 'scripts'))
    from audit_native_only import source_model, lexical
    selected = source_model(ROOT, 'debug')
    production = source_model(ROOT, 'release')
    qa = {p for p in (ROOT / 'app/src/reliability/java').rglob('*') if p.suffix in {'.kt', '.java'}}
    lookup = {}
    for p in selected | production | qa:
        code = lexical(p.read_text())
        if not re.search(r'\bpackage\s+app\.smallthingz\.reverb\s*(?:;|\n)', code):
            continue
        for short in re.findall(r'\bclass\s+(\w+)', code):
            name = APP + '.' + short
            if name in OWNERS:
                lookup.setdefault(name, set()).add(p)
    gradle = (ROOT / 'app/build.gradle').read_text()
    if re.findall(r"(?m)^\s*namespace\s*=\s*'([^']+)'", gradle) != [APP]:
        raise ValueError('relative component namespace requires review')
    # A manifest placeholder is not itself a framework class.
    qa_script = 'scripts/reliability.gradle'
    expr = r"reliabilityApplicationClass:\s*[^,]+,"
    compare(re.findall(expr, git('show', BASE + ':' + qa_script).decode()),
            re.findall(expr, (ROOT / qa_script).read_text()), 'QA application selection')
    verified = set()
    for manifest in manifests:
        rows = inventory((ROOT / manifest).read_bytes())
        compare(inventory(git('show', BASE + ':' + manifest)), rows, manifest)
        lane = Path(manifest).parts[2]
        for (kind, name) in sorted(rows):
            role = OWNERS[name]
            source = ''
            if name.startswith(APP + '.'):
                sources = lookup.get(name, set())
                lane_sources = production if lane == 'main' else selected if lane == 'debug' else selected | qa
                paths = sources & lane_sources
                if len(paths) != 1 or (lane == 'main' and sources & selected != paths):
                    raise ValueError(f'{name}: missing/ambiguous implementation: {paths}')
                source = str(next(iter(paths)).relative_to(ROOT))
                verified.add(source)
            print(lane, kind, name, role, source, sep='\t')
    # Pin the reviewed implementations, not just names: a copied JNI shell is not a port.
    # Include the two actual completion/error owners outside the manifest.
    for stem in ('BootResumeNotification', 'RecordingIncidentStore'):
        p = ROOT / f'app/src/main/java/app/smallthingz/reverb/{stem}.kt'
        if p not in production or p not in selected:
            raise ValueError(f'{stem}: no longer selected')
        verified.add(str(p.relative_to(ROOT)))
    for p in sorted(verified):
        reviewed = git('show', BASE + ':' + p)
        if p == 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt':
            reviewed = reviewed.replace(b'\nimport ', b'\nimport app.smallthingz.nativecomponents.reverb.NativeRouteStack\nimport ', 1)
        compare(reviewed, (ROOT / p).read_bytes(), p)


if __name__ == '__main__':
    check()
