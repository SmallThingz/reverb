"""Source manifest audit at the reviewed base, not an AGP merger or DEX inspector."""
from pathlib import Path
from hashlib import sha256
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
    # The public component is still the app Activity: pin its implementation AND the
    # supplier lifecycle/route bootstrap, not merely the unchanged manifest name.
    main = 'app/src/main/java/app/smallthingz/reverb/'
    native = 'app/src/nativeAndroid/java/app/smallthingz/reverb/'
    supplier = 'native-components/app/reverb/android/java/app/smallthingz/nativecomponents/reverb/'
    boundary = {
        supplier + 'BootStatusBridge.java': '5a63333d1b4c2c29ebef6d3751099d7a39956792de53a4e337ec31495dbf3fbc',
        native + 'BootCaptureResumeHost.kt': '6faa7f26aea23ff6a1b6399d9af6d40651eb92fd9f560501fe52e2132e0e6029',
        main + 'MainActivity.kt': '3e861e508ec7c15fb72c1e8d14683d706e301911a56812f51e4a3cf2e0256e34',
        supplier + 'ReverbEntryWindow.java': '11396eb87372adccdfce493d0498dc9d805b3bdf5c08a70ffefbd4f8cea77cff',
        supplier + 'EntryPolicy.java': '80d49b3e38060bb99299d662df972ff1aa38389a316d8b35f3ef741a1419cf9e',
        supplier + 'NativeRouteStack.java': '2910571efaf90502daad4d83eee2bd28b5dcfab58d46880d28a74d9b54b1ba13',
    }
    # Native launch target, saved Bundle precedence and route decoding are part of this
    # reviewed component boundary, not managed behavior hidden behind the supplier name.
    compare('c8d470a01253da408e1c1f6b039ac09c273f845ed020cc26994dc9e258936565', sha256((ROOT /
            'native-components/app/reverb/android/route_policy.c').read_bytes()).hexdigest(), 'entry JNI policy')
    compare('859181511cf957e42ee564c327258f19bdf133ff7979d75b75c75e366cd3164c', sha256((ROOT /
            'app/src/main/res/layout/native_boot_status.xml').read_bytes()).hexdigest(), 'admitted boot status layout')
    producers = {main + name + '.kt' for name in (
        'BootResumeNotification', 'DurableSaveNotifications', 'RecordingOpenActivity',
        'RecordingPlaybackRequest', 'RecordingPlaybackService', 'ReverbService',
    )} | {native + 'RecordingSaveNotification.kt'}
    for p in boundary.keys() | producers:
        if ROOT / p not in production or ROOT / p not in selected:
            raise ValueError(f'{p}: entry contract no longer selected')
        verified.add(p)
    for p in sorted(verified):
        actual = (ROOT / p).read_bytes()
        if p in boundary:
            compare(boundary[p], sha256(actual).hexdigest(), p)
        elif p in producers:
            # Outside explicit Intent construction, retain the exact pre-bootstrap bytes,
            # including request codes, flags, extras and capture/consent operations.
            prior = git('show', '38401aed:' + p)
            restored = actual.replace(
                b'\nimport app.smallthingz.nativecomponents.reverb.EntryPolicy.launchIntent\n', b'', 1)
            restored, count = re.subn(rb'launchIntent\((this|context)\)',
                                      rb'Intent(\1, MainActivity::class.java)', restored)
            compare(1, count, p)
            compare(prior, restored, p)
        else:
            compare(git('show', BASE + ':' + p), actual, p)


if __name__ == '__main__':
    check()
