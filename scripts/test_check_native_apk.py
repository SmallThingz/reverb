"""Regression tests for the final APK and production-source boundary."""
import hashlib
import io
import json
import os
import re
import subprocess
import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import check_native_apk as gate


RANGE_MOUNT_SIG = '(Landroid/widget/FrameLayout;Ljava/lang/String;IIII)V'
HOME_RANGE = 'Lapp/smallthingz/nativecomponents/reverb/HomeRangeMath;'
HOME_LOADER = 'Lapp/smallthingz/nativecomponents/reverb/ReverbNativeLibraries;'
HOME_CALLER = 'Lfixture/HomeRangeCaller;'
HOME_ABI = {
    'rangeSnapshotStartSeconds': '(DFF)D', 'rangeSnapshotEndSeconds': '(DFF)D',
    'snapshotLength': '(DFF)D', 'homeRangeEndpointsValid': '(DDD)Z',
    'limits': '(DZ[D)V', 'moved': '(DZDDD[D)V', 'resizedEndpoint': '(DFFZDD)D',
}
HOME_CALLER_JAVA = '''package fixture;
import app.smallthingz.nativecomponents.reverb.HomeRangeMath;
class HomeRangeCaller {
    static void exercise(double d, float start, float end, boolean editingEnd, double requested, double[] out) {
        HomeRangeMath.rangeSnapshotStartSeconds(d, start, end);
        HomeRangeMath.rangeSnapshotEndSeconds(d, start, end);
        HomeRangeMath.snapshotLength(d, start, end);
        HomeRangeMath.homeRangeEndpointsValid(d, start, end);
        HomeRangeMath.limits(d, editingEnd, out);
        double lower = out[0], upper = out[1];
        HomeRangeMath.moved(d, editingEnd, requested, lower, upper, out);
        HomeRangeMath.resizedEndpoint(d, start, end, editingEnd, upper, requested);
    }
}'''


ATTACH_CALLER_JAVA = '''package fixture;
import android.view.View;
import app.smallthingz.nativecomponents.reverb.LibraryAttachPlayback;
class AttachCaller {
    private final LibraryAttachPlayback grant = new LibraryAttachPlayback();
    void arm(View row, Runnable start) { grant.arm(row, start); }
    void retire() { grant.retire(); }
}'''


def manifest(activity='.MainActivity', extra=''):
    return f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
      package="{gate.PACKAGE}"><application><activity android:name="{activity}" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN"/>
      <category android:name="android.intent.category.LAUNCHER"/></intent-filter>
      </activity>{extra}</application></manifest>'''


def dex_class(name, body='', parent='Ljava/lang/Object;'):
    return f"  Class descriptor  : '{name}'\n  Superclass        : '{parent}'\n{body}\n"


def method(name, signature, flags="PRIVATE NATIVE"):
    return f"      name : '{name}'\n      type : '{signature}'\n      access : 0x0102 ({flags})\n"


def call(target, name, signature):
    return f'000000: 7040 1700 0231 |0002: invoke-direct {{v1}}, {target}.{name}:{signature}\n'


def callback(owner, name):
    signature = gate.CURRENT_MANAGED.get(owner, {}).get(name, '()V')
    return f"000000: |[000000] {owner[1:-1].replace('/', '.')}.{name}:{signature}\n"


def managed(owner):
    return ''.join(method(name, sig, 'PRIVATE' if owner == gate.WINDOW and name == 'incidentDetailHeights' else 'PUBLIC STATIC' if
                   (owner in gate.STATIC_OWNERS and name != '<init>') or name == 'applyRadioState'
                   else 'PUBLIC ABSTRACT' if owner == gate.BINDER else 'PUBLIC') for name, sig in gate.CURRENT_MANAGED.get(owner, {}).items())


def projection_fixture(owner):
    flags = 'FINAL' if owner == gate.IDS else 'PUBLIC FINAL'
    body = f'  Access flags      : 0x0010 ({flags})\n  Instance fields   -\n'
    for name, sig in gate.PROJECTION_FIELDS.get(owner, {}).items():
        body += method(name, sig, 'FINAL')
    body += '  Direct methods    -\n'
    if owner == gate.READOUT:
        body += callback(owner, '<init>').replace('()V', '('+gate.VIEW+')V') + '000001: |0000: return-void\n'
    for (c, m, sig), calls in gate.PROJECTION_CALLS.items():
        if c == owner:
            body += callback(c, m).replace('()V', sig)
            for op, t, n, desc in calls:
                body += call(t, n, desc).replace('invoke-direct', 'invoke-'+op)
    return body


REFRESH_SURFACE = gate.SUPPLIER + 'LibraryRefreshSurface;'
REFRESH_MOUNT = gate.SUPPLIER + 'LibraryRefreshMount;'
REFRESH_LEAVES = tuple(gate.SUPPLIER + 'LibraryRefresh' + leaf + ';' for leaf in ('Arrow', 'Spinner'))
DRAW_CANVAS = '(Landroid/graphics/Canvas;)V'
PAINT_LEAF = '(Landroid/view/View;Landroid/graphics/Canvas;Landroid/graphics/Paint;Landroid/graphics/Path;Landroid/graphics/Path;Z)V'
REFRESH_SAMPLE = '(JIIFZ[F)I'
REFRESH_INK = '(Landroid/graphics/Canvas;Landroid/graphics/Paint;Landroid/graphics/Path;Landroid/graphics/Path;Landroid/graphics/Paint;[FIZ)V'
REFRESH_RENDERER = {
    REFRESH_SURFACE: {'open': '()J', 'close': '(J)V', 'measureSurface': '(IIF)V',
                      'placeSurface': '(IIIIF)V', 'bindFrame': '(JZFIIJFFI)Z', 'sample': REFRESH_SAMPLE},
    REFRESH_MOUNT: {'percent': '(F)I'},
}


def refresh_method(owner, name, sig, flags, edges=()):
    return (method(name, sig, flags) + f"000000: |[000000] {owner[1:-1].replace('/', '.')}.{name}:{sig}\n"
            + ''.join(call(t, n, desc).replace('invoke-direct', 'invoke-' + op) for op, t, n, desc in edges))


def refresh_fixture(owner):
    if owner in REFRESH_LEAVES:
        return refresh_method(owner, 'onDraw', DRAW_CANVAS, 'PROTECTED',
                              [('virtual/range', REFRESH_SURFACE, 'paintLeaf', PAINT_LEAF)])
    if owner == REFRESH_SURFACE:
        return refresh_method(owner, 'paintLeaf', PAINT_LEAF, 'FINAL',
                              [('static/range', owner, 'sample', REFRESH_SAMPLE),
                               ('static/range', gate.REFRESH, 'draw', REFRESH_INK)])
    return ''


def wheel_fixture():
    owner = gate.DURATION_WHEEL
    sig = '(' + gate.CANVAS + ')V'
    return dex_class(owner, refresh_method(owner, 'onDraw', sig, 'PROTECTED',
                     [('virtual/range', gate.WHEEL_REPLAY, 'draw', gate.WHEEL_DRAW)]), gate.WHEEL_PARENT)


def wheel_replay_fixture():
    replay = gate.WHEEL_REPLAY
    return dex_class(replay, refresh_method(replay, 'draw', gate.WHEEL_DRAW, 'PUBLIC', [
        ('static/range', gate.WHEEL_BRIDGE, 'access$000', gate.WHEEL_PROJECT),
        ('virtual/range', gate.CANVAS, 'drawLine', '(FFFF' + gate.PAINT + ')V'),
        ('virtual/range', gate.CANVAS, 'drawText', '(' + gate.STRING + 'FF' + gate.PAINT + ')V')]))


def other_classes():
    blocks = [dex_class(gate.REFRESH_VIEWPORT), wheel_fixture(), wheel_replay_fixture()]
    blocks.extend(dex_class(leaf, refresh_fixture(leaf), gate.VIEW) for leaf in REFRESH_LEAVES)
    load_core = '000000: 7100 0000 0000 |0000: invoke-static {}, ' + HOME_LOADER + '.loadCore:()V\n'
    blocks.extend((
        dex_class(HOME_RANGE, ''.join(method(n, s, 'PUBLIC STATIC NATIVE') for n, s in HOME_ABI.items())
                  + callback(HOME_RANGE, '<clinit>') + load_core),
        dex_class('Lfixture/RevealCaller;',
                  call(gate.DETAIL_REVEAL, 'library', '(IIIIZZIIII)I').replace('invoke-direct', 'invoke-static/range') +
                  call(gate.DETAIL_REVEAL, 'creation', '(IIII)I').replace('invoke-direct', 'invoke-static')),
        dex_class(HOME_CALLER, ''.join(call(HOME_RANGE, n, s).replace('invoke-direct', 'invoke-static/range')
                                       for n, s in HOME_ABI.items())),
    ))
    blocks.append(dex_class('Lfixture/CatalogCaller;', ''.join(
        call(gate.LIBRARY_WINDOW, name, sig).replace('invoke-direct', 'invoke-static/range')
        for name, sig in gate.CURRENT_EXPORTS[gate.LIBRARY_WINDOW].items())))
    blocks.append(dex_class('Lfixture/EntryCaller;', ''.join(
        call(gate.ENTRY_POLICY, name, sig).replace('invoke-direct', 'invoke-static')
        for name, sig in gate.CURRENT_EXPORTS[gate.ENTRY_POLICY].items())))
    for owner in (gate.BRAND_PLATE, gate.SETTINGS_CURVE):
        caller = ''.join(call(owner, n, sig).replace('invoke-direct', 'invoke-static' if gate.supplier_static(owner, n) else 'invoke-virtual')
                         for n, sig in gate.CURRENT_EXPORTS[owner].items()
                         if (owner, n) not in gate.PRIVATE_NATIVES and n != 'rasterize')
        blocks.append(dex_class('Lfixture/' + owner.split('/')[-1][:-1] + 'Caller;', caller))
    blocks.append(dex_class(gate.VIS_SERVICE,
        refresh_method(gate.VIS_SERVICE, 'consumeQueuedCapture', gate.VIS_CONSUME, 'PRIVATE',
                       [('direct', gate.VIS_SERVICE, 'publishVisualization', gate.VIS_PUBLISH)]) +
        refresh_method(gate.VIS_SERVICE, 'publishVisualization', gate.VIS_PUBLISH, 'PRIVATE',
                       [('direct', gate.VIS_SERVICE, 'visualizationAnalyzerForAudioOwner', gate.VIS_FACTORY),
                        ('virtual/range', gate.VIS_ANALYZER, 'analyze', gate.VIS_ANALYZE)]) +
        refresh_method(gate.VIS_SERVICE, 'visualizationAnalyzerForAudioOwner', gate.VIS_FACTORY, 'PRIVATE',
                       [('direct', gate.VIS_ANALYZER, '<init>', '()V')])))
    blocks.append(dex_class(gate.VIS_ANALYZER, refresh_method(gate.VIS_ANALYZER, '<init>', '()V', 'PUBLIC',
        [('direct', 'Ljava/lang/Object;', '<init>', '()V')]) + refresh_method(gate.VIS_ANALYZER, 'analyze',
        gate.VIS_ANALYZE, 'PUBLIC FINAL', [('static/range', gate.VIS_FFT, 'spectrum256', gate.VIS_SPECTRUM)])))
    blocks.append(dex_class(gate.APP + 'PcmNormalizer;', call(gate.SUPPLIER + 'ExportPcmTile;', 'convert',
                                                               '([BIIZII[BIII)V').replace('invoke-direct', 'invoke-static/range')))
    blob = gate.MIGRATED[gate.BLOB]
    blocks.append(dex_class('Lfixture/BlobCalls;', ''.join(call(blob, name, sig).replace('invoke-direct', 'invoke-static')
                  for name, sig in (('shape', '(FZZF[F[F)V'), ('baseRadius', '(FZZF)F')))))
    native = gate.MIGRATED[gate.SWITCH]
    feedback = gate.MIGRATED[gate.ABOUT]
    blocks.append(dex_class('Lfixture/Footer;', ''.join(call(feedback, m, gate.CURRENT_EXPORTS[feedback][m])
                  .replace('invoke-direct', 'invoke-static/range') for m in ('addAction', 'layoutActions'))))
    blocks.append(dex_class('Lfixture/SwitchLeaf;', ''.join(call(native, m, gate.CURRENT_EXPORTS[native][m])
                  .replace('invoke-direct', 'invoke-static/range') for m in ('advance', 'bindActive'))))
    blocks.append(dex_class(gate.WINDOW_PORT, '  Instance fields   -\n' + ''.join(
        method(name, sig, 'PRIVATE FINAL') for name, sig in gate.WINDOW_PORT_FIELDS.items()) + '  Direct methods    -\n'))
    blocks.append(dex_class(gate.READOUT, projection_fixture(gate.READOUT)))
    for owner in (gate.CURRENT_EXPORTS.keys() | gate.CURRENT_MANAGED.keys()) - {gate.WINDOW, gate.SETTINGS_DIAL, HOME_RANGE, *gate.BRIDGES}:
        natives = ''.join(method(name, sig, 'PRIVATE STATIC NATIVE' if (owner, name) in gate.PRIVATE_NATIVES and gate.supplier_static(owner, name) else
                                 'PRIVATE NATIVE' if (owner, name) in gate.PRIVATE_NATIVES else
                                 'PUBLIC STATIC NATIVE' if gate.supplier_static(owner, name) else
                                 'PUBLIC NATIVE' if owner in gate.SUPPLIER_OWNERS else
                                 'PUBLIC FINAL NATIVE' if owner in gate.CONTROL_SOURCES else
                                 'STATIC NATIVE' if owner in gate.STATIC_OWNERS else 'PRIVATE NATIVE')
                          for name, sig in gate.CURRENT_EXPORTS.get(owner, {}).items())
        if owner == gate.WHEEL_BRIDGE:
            natives += refresh_method(owner, 'access$000', gate.WHEEL_PROJECT, 'STATIC SYNTHETIC', [
                ('static/range', owner, 'project', gate.WHEEL_PROJECT)])
            natives += refresh_method(owner, 'draw', gate.WHEEL_DRAW, 'PUBLIC STATIC', [
                ('virtual/range', gate.WHEEL_REPLAY, 'draw', gate.WHEEL_DRAW)])
        if owner == gate.VIS_FFT:
            natives += callback(owner, '<clinit>') + '000000: |0000: const-string v0, "reverb_file_move"\n' + (
                '000001: |0002: invoke-static {v0}, Ljava/lang/System;.loadLibrary:(Ljava/lang/String;)V\n')
        if owner == gate.ROW_SAMPLER:
            for name in gate.ROW_OS:
                natives += method(name, gate.ROW_OS[name], 'PUBLIC') + callback(owner, name)
                natives += ('000000: |0000: return v0\n' if name == 'onTouch' else
                            call(gate.ROW_PORT, 'deliver', gate.ROW_DELIVER).replace('invoke-direct', 'invoke-virtual/range'))
        if owner == gate.ROW_PORT:
            natives += method('deliver', '(Landroid/view/View;IJJJ)I', 'PUBLIC NATIVE')
        if owner == gate.BRAND_PLATE:
            fields = ''.join(method(n, sig, 'PRIVATE') for n, sig in gate.BRAND_FIELDS.items())
            natives = '  Instance fields   -\n' + fields + '  Direct methods    -\n' + natives
            natives += call(owner, 'bindIds', '()V').replace('invoke-direct', 'invoke-static')
            natives += call(owner, 'initialize', gate.CURRENT_EXPORTS[owner]['initialize'])
        if owner == gate.BUTTON_PORT:
            natives += call(gate.GLYPH, '<init>', gate.GLYPH_CTOR)
        if owner in gate.PROJECTION_EXPORTS:
            natives = projection_fixture(owner) + natives
        if owner == REFRESH_SURFACE:
            natives += refresh_fixture(owner)
        if owner == gate.LIBRARY_ATTACH:
            for wrapper, sig in (('arm', '(' + gate.VIEW + 'Ljava/lang/Runnable;)V'), ('retire', '()V')):
                natives += callback(owner, wrapper).replace(':()V', ':' + sig) + call(owner, 'transition', gate.CURRENT_EXPORTS[owner]['transition'])
        if owner == gate.TEXT_PORT:
            natives += call(gate.MIGRATED[gate.TYPOGRAPHY], 'resolve', gate.CURRENT_EXPORTS[gate.MIGRATED[gate.TYPOGRAPHY]]['resolve']).replace('invoke-direct', 'invoke-static/range')
            natives += callback(owner, 'measureTimestamp') + call(gate.TIMESTAMP, 'measure',
                gate.CURRENT_EXPORTS[gate.TIMESTAMP]['measure']).replace('invoke-direct', 'invoke-static/range')
        if owner == gate.ROUTE_STACK:
            fields = ('  Static fields     -\n' + method('NAMES', '[' + gate.STRING, 'PRIVATE STATIC FINAL')
                      + '  Instance fields   -\n' + ''.join(method(n, sig, 'PRIVATE') for n, sig in
                                                          (('entries', '[B'), ('depth', 'I'), ('current', gate.STRING))))
            natives = fields + '  Direct methods    -\n' + method('<init>', '()V', 'PRIVATE CONSTRUCTOR') + natives + callback(owner, '<init>').replace(':()V', ':(ZLjava/util/List;)V') + call(owner, 'restore', '(ZLjava/util/List;)V')
        interface = f"    #0 : '{gate.CLICK}'\n" if owner == gate.ABOUT_MOUNT else ''
        parent = gate.DIALOG if owner == gate.CONFIRM_DIALOG else 'Ljava/lang/Object;'
        loader = ''
        if owner == gate.SURFACE:
            loader = (callback(owner, '<clinit>') +
                      '000000: 1a00 0000 |0000: const-string v0, "smallthingz_ui_jni"\n'
                      '000004: 7110 0000 0000 |0002: invoke-static {v0}, Ljava/lang/System;.loadLibrary:(Ljava/lang/String;)V\n'
                      '00000a: 7120 0000 0000 |0005: invoke-static {v0, v1}, ' + owner + '.colorNative:(ZI)I\n')
        blocks.append(dex_class(owner, interface + natives + ('' if owner == gate.WHEEL_BRIDGE else managed(owner)) + loader, parent))
    for owner, caller in ((gate.FINE_SEEK, 'NativeFineSeekPuck'), (gate.CLEARANCE_DIAL, 'FixtureClearanceCaller'),
                          (gate.COMPRESSION_SLIDER, 'NativeCompressionSlider')):
        owner = gate.MIGRATED[owner]
        calls = ''.join(call(owner, name, sig).replace('invoke-direct', 'invoke-static')
                        for name, sig in gate.CURRENT_EXPORTS[owner].items())
        target = gate.APP + caller + ';'
        if target in gate.MANAGED:
            # Keep the managed callback and the actual native invocations on their single DEX owner.
            calls = managed(target) + calls
        blocks.append(dex_class(target, calls))
    return ''.join(blocks)


def window():
    return dex_class(gate.WINDOW, ''.join(call(gate.RENDERER, name, sig).replace('invoke-direct', 'invoke-static')
                                          for name, sig in gate.CURRENT_METHODS.items()) + managed(gate.WINDOW)
        + call(gate.PROJECTION, '<init>', '()V') + ''.join(call(gate.PROJECTION, n, sig).replace('invoke-direct', 'invoke-virtual')
            for n, sig in [('bind', '(Landroid/view/ViewGroup;' + gate.STRING + 'FF)V'), ('pose', '(ZFF)V'), ('unbind', '()V')] ))


def listener():
    sig = '(JLandroid/view/View;)V'
    return dex_class(gate.LISTENER, "  Interfaces -\n    #0 : 'Landroid/view/View$OnClickListener;'\n"
                     + managed(gate.LISTENER) + method('onClickWithToken', sig) + callback(gate.LISTENER, 'onClick')
                     + call(gate.LISTENER, 'onClickWithToken', sig))


def fixture_blocks(*secondary, primary=None):
    if primary is None:
        primary = dex_class(gate.ACTIVITY, callback(gate.ACTIVITY, 'onCreate') + call(gate.WINDOW, '<init>', '()V'),
                            'Landroid/app/Activity;') + window()
    interface, name, sig = gate.BRIDGES[gate.WATCHER]
    primary += other_classes() + dex_class(gate.WATCHER, managed(gate.WATCHER) + f"    #0 : '{interface}'\n" + method(name, sig)
                         + callback(gate.WATCHER, 'afterTextChanged') + call(gate.WATCHER, name, sig))
    for dex in (primary, *secondary):
        yield from gate.class_blocks(io.StringIO(dex))


class DexBoundaryTest(unittest.TestCase):
    def check(self, *secondary, primary=None):
        gate.check_dex(fixture_blocks(*secondary, primary=primary))

    def test_host_catalog_extent_injector_must_not_ship(self):
        good = dict(fixture_blocks(listener()))
        for descriptor in (gate.SUPPLIER + 'NativeViewportProof;', gate.APP + 'Mode4Fixture;'):
            with self.subTest(descriptor=descriptor), self.assertRaisesRegex(ValueError, 'host-only class'):
                gate.check_dex([*good.items(), (descriptor, '')])

    def test_unused_catalog_poll_is_not_a_boundary(self):
        good = dict(fixture_blocks(listener()))
        caller = 'Lfixture/CatalogCaller;'
        good[caller] = good[caller].replace(gate.LIBRARY_WINDOW + '.poll:', gate.LIBRARY_WINDOW + '.unused:')
        with self.assertRaisesRegex(ValueError, 'unused Library window JNI'):
            gate.check_dex(good.items())

    def test_pcm_probe_alone_is_not_an_export_caller(self):
        good = dict(fixture_blocks(listener()))
        with self.assertRaisesRegex(ValueError, 'missing PcmNormalizer'):
            gate.check_dex((k, v) for k, v in good.items() if k != gate.APP + 'PcmNormalizer;')

    def test_spectrum_is_called_in_production_analyze_not_just_a_helper(self):
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for caller, target, msg in ((gate.VIS_SERVICE, 'publishVisualization:', 'owner construction'),
                                    (gate.VIS_SERVICE, '<init>:', 'owner construction'),
                                    (gate.VIS_SERVICE, '.analyze:', 'disconnected'),
                                    (gate.VIS_FFT, '"reverb_file_move"', 'core load')):
            # Replace the call/load only, not another valid edge in a decoy class.
            with self.subTest(target=target), self.assertRaisesRegex(ValueError, msg):
                gate.check_dex((good | {caller: good[caller].replace(target, 'decoy')}).items())
        old = good[gate.VIS_ANALYZER]
        eager = old.replace('Ljava/lang/Object;.<init>:()V', gate.VIS_FFT + '.spectrum256:' + gate.VIS_SPECTRUM)
        with self.assertRaisesRegex(ValueError, 'eager visualization analyzer constructor'):
            gate.check_dex((good | {gate.VIS_ANALYZER: eager.replace('invoke-direct', 'invoke-static')}).items())
        with self.assertRaisesRegex(ValueError, 'missing VisualizationFft.spectrum256'):
            gate.check_dex((good | {gate.VIS_ANALYZER: old.replace('analyze', 'decoy')}).items())
        extra = call(gate.VIS_FFT, 'transform256', '([F[F[F[F)V').replace('invoke-direct', 'invoke-static')
        both = re.sub(r'^.*\.spectrum256:.*\n', lambda m: m[0] + extra, old, flags=re.M)
        with self.assertRaisesRegex(ValueError, 'legacy FFT in production analyzer'):
            gate.check_dex((good | {gate.VIS_ANALYZER: both}).items())
        with self.assertRaisesRegex(ValueError, 'test-only visualization oracle'):
            gate.check_dex((good | {gate.APP + 'ReferenceVisualizationAnalyzer;': ''}).items())

    def test_material_drawable_owner_is_distinct_from_edge_export(self):
        drawable = 'Lapp/smallthingz/nativecomponents/reverb/ReverbMaterialBinding;'
        edge = gate.SUPPLIER + 'MaterialEdgeJni;'
        good = dict(fixture_blocks(listener()))
        for profile in ('current', gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exports, callbacks = gate.contract_tables(profile)
            current = profile == 'current'
            owner, retired = (drawable, gate.MATERIAL) if current else (gate.MATERIAL, drawable)
            self.assertEqual(callbacks[owner], gate.MANAGED[gate.MATERIAL])
            self.assertNotIn(retired, callbacks)
            self.assertIn(owner[1:-1], gate.lookup_literals(profile))
            self.assertNotIn(retired[1:-1], gate.lookup_literals(profile))
            self.assertEqual(exports[edge if current else gate.MATERIAL], gate.EXPORTED[gate.MATERIAL])
        with self.assertRaisesRegex(ValueError, 'obsolete app-owned ReverbMaterialBinding'):
            gate.check_dex((good | {gate.MATERIAL: managed(drawable)}).items())
        for name, sig in (('release', '(' + gate.VIEW + ')V'), ('foregroundGrain', '(' + gate.VIEW + ')Landroid/graphics/BitmapShader;'),
                          ('windowEdge', '(' + gate.VIEW + 'ZZ)' + gate.DRAWABLE)):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'obsolete material invocation'):
                self.check(listener(), dex_class('Lfixture/Stale;', call(gate.MATERIAL, name, sig).replace('invoke-direct', 'invoke-static')))
        for name, sig in gate.MANAGED[gate.MATERIAL].items():
            wrong = good[drawable].replace("name : '" + name + "'", "name : 'wrong'")
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'incompatible method'):
                gate.check_dex((good | {drawable: wrong, edge: good[edge] + method(name, sig, 'PUBLIC STATIC')}).items())
        body = good.pop(drawable)
        for wrong in (edge, gate.MATERIAL):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(ValueError, 'missing DEX definition.*ReverbMaterialBinding|obsolete app-owned ReverbMaterialBinding'):
                gate.check_dex((good | {wrong: good.get(wrong, '') + body}).items())

    def test_about_repository_listener_cannot_stay_on_retired_owner(self):
        good = dict(fixture_blocks(listener()))
        bad = dict(good)
        iface = "    #0 : '" + gate.CLICK + "'"
        bad[gate.ABOUT] = iface + "\n" + managed(gate.ABOUT_MOUNT)
        self.assertIn(iface, bad[gate.ABOUT_MOUNT])
        bad[gate.ABOUT_MOUNT] = bad[gate.ABOUT_MOUNT].replace(iface, '')
        with self.assertRaisesRegex(ValueError, 'repository callback missing'):
            gate.check_dex(bad.items())
        self.assertIn('onClick', gate.MANAGED[gate.ABOUT])
        self.assertNotIn(gate.ABOUT, gate.CURRENT_MANAGED)

    def test_recording_port_epoch_is_a_real_current_registration(self):
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for owner, old, replacement in (
            (gate.ROW_PORT, '(Landroid/view/View;IJJJ)I', '(Landroid/view/View;IJJ)I'),
            (gate.ROW_SAMPLER, '(Lio/smallthingz/nativeui/RootAdjunct;)V', '(J)V'),
            (gate.WINDOW, 'dispatchRecordingMenu', 'retiredMenu')):
            with self.subTest(owner=owner), self.assertRaisesRegex(ValueError, 'missing|incompatible'):
                gate.check_dex((good | {owner: good[owner].replace(old, replacement)}).items())
        sampler = good[gate.ROW_SAMPLER]
        for name in ('onLongClick', 'onTouch'):
            key = callback(gate.ROW_SAMPLER, name)
            bad = (sampler.replace(key, key + call(gate.ROW_PORT, 'deliver', gate.ROW_DELIVER).replace(
                'invoke-direct', 'invoke-virtual/range')) if name == 'onTouch' else
                sampler.replace(key, key.replace('onLongClick', 'retiredLongClick')))
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'terminal delivery'):
                gate.check_dex((good | {gate.ROW_SAMPLER: bad}).items())
        with self.assertRaisesRegex(ValueError, 'obsolete managed recording row binder'):
            gate.check_dex((good | {gate.APP + 'NativeLibraryRecordingRows;': ''}).items())

    def test_retired_library_attach_owner(self):
        with self.assertRaisesRegex(ValueError, 'obsolete app-owned Library attachment grant'):
            self.check(listener(), dex_class(gate.APP + 'NativeLibraryAttachPlayback;'))

    def test_wheel_draw_is_an_external_view_callback(self):
        good = dict(fixture_blocks(listener()))
        owner = gate.DURATION_WHEEL
        bridge = gate.MIGRATED[owner]
        wheel = good[owner]
        replay = gate.WHEEL_REPLAY
        wrong = wheel.replace(replay + '.draw:', 'Ldecoy;.draw:')
        for bad in (wrong, wheel.replace('.onDraw:', '.helper:'), wheel.replace('PROTECTED', 'STATIC'),
                    wheel.replace(gate.WHEEL_PARENT, 'Ljava/lang/Object;'), wheel.replace('invoke-virtual', 'invoke-static'),
                    wheel.replace('(Landroid/graphics/Canvas;)V', '()V')):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                gate.check_dex((good | {owner: bad}).items())
        # A bridge self-call or unrelated callback cannot repair an inert named wheel.
        for decoy in (bridge, 'Lfixture/Other;'):
            with self.subTest(decoy=decoy), self.assertRaisesRegex(ValueError, 'wheel onDraw'):
                gate.check_dex((good | {owner: wrong, decoy: good.get(decoy, '') + wheel.replace(
                    owner[1:-1].replace('/', '.'), decoy[1:-1].replace('/', '.'))}).items())
        # Feed renamed, visibility-widened bytecode through the real streaming parser.
        renamed = wheel_fixture().replace(owner, 'La/b;').replace(owner[1:-1].replace('/', '.'), 'a.b')
        del good[owner]
        gate.check_dex((good | dict(gate.class_blocks(io.StringIO(renamed.replace('PROTECTED', 'PUBLIC'))))).items())

    def test_wheel_packet_has_one_private_projection_and_real_replay(self):
        good = dict(fixture_blocks(listener()))
        b, r = gate.WHEEL_BRIDGE, gate.WHEEL_REPLAY
        replay, outer = good[r], good[b]
        for before, after in [('access$000:', 'fake:'), ('invoke-static/range', 'invoke-virtual/range'),
                              (gate.CANVAS + '.drawLine', 'Lother;.drawLine'), ('.drawText:', '.noText:'),
                              (gate.WHEEL_PROJECT, '()I')]:
            with self.subTest(before=before), self.assertRaises(ValueError):
                gate.check_dex((good | {r: replay.replace(before, after)}).items())
        for before, after in [(b + '.project:', b + '.other:'), ('STATIC SYNTHETIC', 'STATIC'),
                              (r + '.draw:', b + '.draw:'), ('PRIVATE STATIC NATIVE', 'PUBLIC STATIC NATIVE')]:
            with self.subTest(before=before), self.assertRaises(ValueError):
                gate.check_dex((good | {b: outer.replace(before, after)}).items())
        for name, sig in [('draw', gate.WHEEL_DRAW), ('project', '(I)I')]:
            with self.subTest(extra=name), self.assertRaises(ValueError):
                gate.check_dex((good | {b: outer + method(name, sig, 'PUBLIC STATIC NATIVE')}).items())
        # A correct invocation in an unrelated method cannot repair an inert replay.
        dead = replay.replace('access$000:', 'unused:') + refresh_method(r, 'dead', gate.WHEEL_DRAW, 'PUBLIC',
                    [('static', b, 'access$000', gate.WHEEL_PROJECT)])
        with self.assertRaises(ValueError):
            gate.check_dex((good | {r: dead}).items())

    def test_range_view_mount_declaration(self):
        owner = gate.RANGE_VIEW_SLOTS
        good = dict(fixture_blocks(listener()))
        gate.check_dex((good | {owner: method('mount', RANGE_MOUNT_SIG, 'PUBLIC STATIC')}).items())
        with self.assertRaisesRegex(ValueError, 'RangeViewSlots'):
            gate.check_dex((k, v) for k, v in good.items() if k != owner)
        for sig, flags in ((RANGE_MOUNT_SIG.replace('IIII', 'III'), 'PUBLIC STATIC'),
                           *((RANGE_MOUNT_SIG, f) for f in ('PUBLIC', 'STATIC', 'PRIVATE STATIC',
                                                           'PUBLIC STATIC NATIVE'))):
            with self.subTest(sig=sig, flags=flags), self.assertRaisesRegex(ValueError, 'mount'):
                gate.check_dex((good | {owner: method('mount', sig, flags)}).items())

    def test_range_view_mount_secondary_calls_and_legacy_owner(self):
        old, new = gate.LEGACY_RANGE_SLOTS, gate.RANGE_VIEW_SLOTS

        def invoke(owner, name, sig, opcode='static/range'):
            return call(owner, name, sig).replace('invoke-direct', 'invoke-' + opcode)

        # The app facade and calls to unrelated helpers are not themselves stale.
        helper_sig = '(Ljava/lang/String;)V'
        caller = 'Lsecondary/Caller;'
        self.check(listener(), dex_class(old, method('retire', helper_sig, 'PUBLIC STATIC')),
                   dex_class(caller, invoke(old, 'retire', helper_sig) + invoke(new, 'retire', helper_sig)
                             + invoke(new, 'mount', RANGE_MOUNT_SIG)))
        for stale in (dex_class(old, method('mount', RANGE_MOUNT_SIG, 'PUBLIC STATIC')),
                      dex_class(caller, invoke(old, 'mount', RANGE_MOUNT_SIG)),
                      dex_class(caller, invoke(new, 'mount', RANGE_MOUNT_SIG, 'virtual/range')),
                      dex_class(caller, invoke(new, 'mount', RANGE_MOUNT_SIG.replace('IIII', 'IIIJ')))):
            with self.subTest(stale=stale), self.assertRaisesRegex(ValueError, 'mount'):
                self.check(listener(), stale)

    def test_home_range_static_native_descriptors(self):
        good = dict(fixture_blocks(listener()))
        bridge = good[HOME_RANGE]
        for name, sig in HOME_ABI.items():
            # In particular [D is not [F, and resize takes two floats followed by ZDD.
            wrong_sig = (sig.replace('[D', '[F') if '[D' in sig else
                         '(DFFZFD)D' if name == 'resizedEndpoint' else sig.replace('D', 'F', 1))
            decl = method(name, sig, 'PUBLIC STATIC NATIVE')
            self.assertIn(decl, bridge)
            for bad in (method(name, wrong_sig, 'PUBLIC STATIC NATIVE'), method(name, sig, 'PUBLIC NATIVE'),
                        method(name, sig, 'PUBLIC STATIC')):
                with self.subTest(name=name, bad=bad), self.assertRaisesRegex(ValueError, name):
                    gate.check_dex((good | {HOME_RANGE: bridge.replace(decl, bad)}).items())
        stale = method('homeRangeMinimumSeconds', '(D)F', 'PUBLIC STATIC NATIVE')
        with self.assertRaisesRegex(ValueError, 'unexpected native methods.*homeRangeMinimumSeconds'):
            gate.check_dex((good | {HOME_RANGE: bridge + stale}).items())

    def test_home_range_requires_each_call(self):
        good = dict(fixture_blocks(listener()))
        caller = good[HOME_CALLER]
        for name, sig in HOME_ABI.items():
            target = HOME_RANGE + '.' + name + ':' + sig
            self.assertIn(target, caller)
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing control invocation.*' + name):
                gate.check_dex((good | {HOME_CALLER: caller.replace(target, 'Lother/Math;.' + name + ':' + sig)}).items())

    def test_home_range_rejects_stale_secondary_calls(self):
        for name, sig in (('limits', '(DZ[F)V'), ('limits', '(D[DZ)V'),
                          ('moved', '(DZDDD[F)V'), ('moved', '(DZDD[DD)V'),
                          ('resizedEndpoint', '(DFFZD)D'), ('resizedEndpoint', '(DFFZFD)D'),
                          ('homeRangeMinimumSeconds', '(D)F')):
            stale = call(HOME_RANGE, name, sig).replace('invoke-direct', 'invoke-static/range')
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, name):
                self.check(listener(), dex_class('Lsecondary/OldRangeCaller;', stale))

    def test_home_range_load_core_in_clinit(self):
        good = dict(fixture_blocks(listener()))
        bridge = good[HOME_RANGE]
        for old, new in (('.<clinit>:', '.unused:'), ('.loadCore:', '.loadRenderer:'),
                         (HOME_LOADER, 'Lother/Loader;'), ('invoke-static {}', 'invoke-direct {}')):
            self.assertIn(old, bridge)
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'loadCore'):
                gate.check_dex((good | {HOME_RANGE: bridge.replace(old, new)}).items())

    def test_actual_secondary_bridge_and_saved_state_model(self):
        self.check(listener() + dex_class(gate.APP + 'nativeui/NativeListSavedPosition;'))

    def test_class_reference_is_not_a_definition(self):
        with self.assertRaisesRegex(ValueError, 'missing DEX definition'):
            self.check(dex_class('Lother/Decoy;', gate.LISTENER))

    def test_placeholder_bridge_methods(self):
        for old, new in [('PRIVATE NATIVE', 'PRIVATE'), ('PRIVATE NATIVE', 'STATIC NATIVE'),
                         ('(JLandroid/view/View;)V', '()V'), ('invoke-direct', 'nop')]:
            with self.subTest(new=new), self.assertRaises(ValueError):
                self.check(listener().replace(old, new))

    def test_bridge_invocation_in_unused_helper_fails(self):
        with self.assertRaisesRegex(ValueError, 'missing invocation'):
            self.check(listener().replace('.onClick:', '.unused:'))

    def test_unused_window_fails(self):
        with self.assertRaisesRegex(ValueError, 'missing invocation'):
            self.check(listener(), primary=dex_class(gate.ACTIVITY) + window())

    def test_secondary_obsolete_package(self):
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI'):
            self.check(listener(), dex_class('Lsmallthingz/ui/common/Legacy;'))

    def test_native_runner_may_delegate_and_own_android_views(self):
        activity = dex_class(gate.ACTIVITY, parent='Landroid/app/Activity;')
        factory = dex_class(gate.APP + 'WindowFactory;', call(gate.WINDOW, '<init>', '()V'))
        for parent in ('Landroid/view/SurfaceView;', 'Landroid/webkit/WebView;', 'Landroid/view/TextureView;'):
            control = dex_class(gate.APP + 'NativeMainScreenView;', parent=parent)
            self.check(listener(), primary=activity + factory + window() + control)

    def test_entry_policy_contract(self):
        owner = gate.SUPPLIER + 'EntryPolicy;'
        self.assertEqual(gate.contract_tables('current')[0][owner], {
            'orientation': '(I)I',
            'launchIntent': '(Landroid/content/Context;)Landroid/content/Intent;',
            'restoreRoutes': '(ZLandroid/os/Bundle;Landroid/os/Bundle;)Lapp/smallthingz/nativecomponents/reverb/NativeRouteStack;',
        })
        self.assertIn(owner, gate.library_owners(gate.MOVE_LIB, 'current'))
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            self.assertNotIn(owner, gate.contract_tables(profile)[0])

    def test_supplier_declarations_have_exact_receivers_and_descriptors(self):
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        for owner in gate.SUPPLIER_OWNERS:
            source = (java / (owner[1:-1] + '.java')).read_text()
            gate.check_supplier_source(source, owner)
            declaration = re.search(r'\b(public|private)\s+(static\s+)?native\s+', source)
            access = declaration[1] + ' '
            other = 'private ' if access == 'public ' else 'public '
            static = declaration[2] or ''
            for wrong in (source.replace(access + static + 'native', other + static + 'native', 1),
                          source.replace(access + static + 'native', access + ('' if static else 'static ') + 'native', 1),
                          source.replace(access + static + 'native ', access + static, 1)):
                with self.subTest(owner=owner), self.assertRaises(ValueError):
                    gate.check_supplier_source(wrong, owner)

    def test_curve_brand_bindings(self):
        root = Path(gate.__file__).resolve().parents[1]
        good = dict(fixture_blocks(listener()))
        for owner in (gate.SETTINGS_CURVE, gate.BRAND_PLATE):
            source = (root / gate.SUPPLIER_ROOT / 'java' / (owner[1:-1] + '.java')).read_text()
            for name, sig in gate.CURRENT_EXPORTS[owner].items():
                with self.subTest(owner=owner, name=name):
                    with self.assertRaises(ValueError):
                        gate.check_supplier_source(source.replace(' ' + name + '(', ' wrongName('), owner)
                    with self.assertRaises(ValueError):
                        gate.check_dex((good | {owner: good[owner].replace("name : '" + name + "'", "name : 'wrong'")}).items())
                    if name != 'rasterize':
                        with self.assertRaisesRegex(ValueError, 'missing invocation'):
                            gate.check_dex((k, v.replace(owner + '.' + name + ':' + sig, 'Lother/Decoy;.x:' + sig)) for k, v in good.items())
        owner = gate.BRAND_PLATE
        native = (root / gate.SUPPLIER_ROOT / 'cpp/about_plate.inc').read_text()
        rules = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
        gate.check_brand_bindings(native, rules)
        for name in gate.BRAND_FIELDS:
            with self.subTest(lookup=name), self.assertRaisesRegex(ValueError, 'field lookups'):
                gate.check_brand_bindings(native.replace('self, "' + name + '"', 'self, "wrong"'), rules)
            with self.subTest(keep=name), self.assertRaisesRegex(ValueError, 'keep rule'):
                gate.check_brand_bindings(native, rules.replace(' ' + name + ';', ' wrong;'))
            with self.subTest(field=name), self.assertRaisesRegex(ValueError, 'missing AboutBrandJni instance field'):
                gate.check_dex((good | {owner: good[owner].replace("'" + name + "'", "'wrong'")}).items())

    def test_projection_contract_is_current_only(self):
        for owner in gate.PROJECTION_EXPORTS:
            self.assertIn(owner, gate.library_owners(gate.MOVE_LIB, 'current'))
            self.assertNotIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
            for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
                self.assertNotIn(owner, gate.contract_tables(profile)[0])
        root = Path(gate.__file__).resolve().parents[1]
        ids = (root / gate.SUPPLIER_ROOT / 'java' / (gate.IDS[1:-1] + '.java')).read_text()
        with self.assertRaisesRegex(ValueError, 'wrong supplier class'):
            gate.check_supplier_source(ids.replace('final class HomeProjectionIds', 'public final class HomeProjectionIds'), gate.IDS)
        with self.assertRaisesRegex(ValueError, 'incompatible Java native declarations'):
            gate.check_supplier_source(ids.replace('boolean resolve', 'void resolve'), gate.IDS)

    def test_projection_bindings_are_owner_and_method_local(self):
        good = dict(fixture_blocks(listener()))
        for (owner, method_name, sig), calls in gate.PROJECTION_CALLS.items():
            for _, target, name, desc in calls:
                ref = target + '.' + name + ':' + desc
                bad = good[owner].replace(ref, ref.replace('.'+name+':', '.wrong:'))
                self.assertNotEqual(bad, good[owner])
                with self.subTest(owner=owner, method=method_name, ref=ref), self.assertRaises(ValueError):
                    gate.check_dex((good | {owner: bad}).items())
        for owner in gate.PROJECTION_EXPORTS:
            with self.subTest(owner=owner), self.assertRaisesRegex(ValueError, 'initializer'):
                gate.check_dex((good | {owner: good[owner] + method('<clinit>', '()V', 'STATIC')}).items())
        for owner, fields in gate.PROJECTION_FIELDS.items():
            for name in fields:
                with self.subTest(field=name), self.assertRaisesRegex(ValueError, 'projection field'):
                    gate.check_dex((good | {owner: good[owner].replace("name : '"+name+"'", "name : 'wrong'")}).items())
        glyph = call(gate.GLYPH, '<init>', gate.GLYPH_CTOR)
        port = gate.BUTTON_PORT
        with self.assertRaisesRegex(ValueError, 'wrong button glyph constructor'):
            gate.check_dex((good | {port: good[port].replace(glyph, glyph.replace('invoke-direct', 'invoke-static'))}).items())

    def test_both_reveal_paths_must_reach_native_geometry(self):
        owner = 'Lfixture/RevealCaller;'
        blocks = dict(fixture_blocks(listener()))
        for name in ('library', 'creation'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing control invocation.*' + name):
                gate.check_dex((blocks | {owner: blocks[owner].replace('.' + name + ':', '.notUsed:')}).items())

    def test_selected_refresh_mount_not_legacy_draw(self):
        path = Path(gate.__file__).resolve().parents[1] / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeLibraryRefreshViewport.kt'
        source = path.read_text()
        gate.check_refresh_source(source)
        for old, new in (('nativecomponents.reverb.LibraryRefreshMount', 'other.LibraryRefreshMount'),
                         ('LibraryRefreshMount(this,', '/* LibraryRefreshMount(this, */ Decoy(this,'),
                         ('fun bindRefresh(', 'fun unused('),
                         ('sample(SystemClock.uptimeMillis())', 'Unit /* sample(SystemClock.uptimeMillis()) */'),
                         ('        sample(now)', '        Unit /* sample(now) */'),
                         ('viewTreeObserver.addOnPreDrawListener(sampleFrame)', 'Unit /* addOnPreDrawListener(sampleFrame) */'),
                         ('indicator?.sample(', '/* indicator?.sample( */ indicator?.unused(')):
            with self.subTest(old=old):
                self.assertIn(old, source)
                with self.assertRaises(ValueError):
                    gate.check_refresh_source(source.replace(old, new))
        legacy = source[:source.rindex('}')] + 'override fun draw(canvas: Canvas) { super.draw(canvas) }\n}'
        with self.assertRaises(ValueError):
            gate.check_refresh_source(legacy)

    def test_jni_route_field_lookups(self):
        path = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'route_policy.c'
        source = path.read_text()
        gate.check_route_lookups(source)
        for name, sig in gate.ROUTE_FIELDS.items():
            lookup = 'GetStaticFieldID' if name == 'NAMES' else 'GetFieldID'
            call = f'{lookup}, cls, "{name}", "{sig}"'
            for wrong in (call.replace(name, 'missing'), call.replace(f'"{sig}"', '"J"'),
                          call.replace(lookup, 'GetFieldID' if name == 'NAMES' else 'GetStaticFieldID')):
                with self.subTest(field=name), self.assertRaisesRegex(ValueError, 'route field lookups'):
                    gate.check_route_lookups(source.replace(call, wrong))

    def test_legacy_provider_and_stale_secondary_calls(self):
        for owner, name, sig, opcode in (
                (gate.RENDERER, 'nativeOpen', gate.WINDOW_METHODS['nativeOpen'], 'static'),
                (gate.WINDOW, 'nativeClose', '(J)V', 'direct'),
                (gate.RENDERER, 'nativePresent', gate.CURRENT_METHODS['nativePresent'], 'virtual'),
                (gate.MIGRATED[gate.CLEARANCE_DIAL], 'close', '(J)V', 'virtual')):
            body = call(owner, name, sig).replace('invoke-direct', 'invoke-' + opcode)
            with self.subTest(owner=owner, name=name), self.assertRaisesRegex(ValueError, 'incompatible'):
                self.check(listener(), dex_class('Lsecondary/Decoy;', body))
        legacy = call(gate.FINE_SEEK, 'close', '(J)V').replace('invoke-direct', 'invoke-virtual')
        with self.assertRaisesRegex(ValueError, 'obsolete control invocation'):
            self.check(listener(), dex_class('Lsecondary/OldPuck;', legacy))
        with self.assertRaisesRegex(ValueError, 'obsolete native DEX provider'):
            self.check(listener(), dex_class(gate.MOVE, method('renameNoReplace', '([B[B[B)I')))

    def test_duplicate_definition(self):
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            self.check(listener(), listener())


# These Java declarations are independent of the verifier's JVM descriptor table.
# Compile them to classfiles, then use D8 and the same dexdump parser as the APK.
APP_FIXTURE = """
package app.smallthingz.reverb;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.*;
import androidx.activity.ComponentDialog;
import java.nio.ByteBuffer;
class MainActivity extends android.app.Activity {
    void mount(FrameLayout f) {
        NativeReverbWindow w = new NativeReverbWindow();
        long h = w.nativeOpen(f,f,f,getClassLoader());
        w.nativePresent(h,new byte[0],1,2,1f,false,true,1f);
        w.nativeClose(h);
    }
}
class NativeReverbWindow {
    native long nativeOpen(FrameLayout host, FrameLayout backdrop, FrameLayout fields, ClassLoader loader);
    native int[] nativePresent(long h, byte[] packet, int w, int ht, float density, boolean dark, boolean rtl, float scale);
    native void nativeClose(long h);
    private void dispatch(String id, String value) {}
    private void bindActionKeys(View view, String action) {}
    private void bindRecordingRow(Button button, String key, boolean selected, int rippleColor) {}
}
class NativeAboutScreen implements View.OnClickListener {
    native ComponentDialog createDialog(Context c, int theme, int layout, int slot, int icon, String title, String url);
    public void onClick(View v) {}
}
class NativeConfirmationDialog extends ComponentDialog {
    NativeConfirmationDialog(Context c,int theme) {super(c,theme);}
    public void cancel() {}
}
class NativeConfirmationWindow {
    native NativeConfirmationDialog createDialog(Context c,int theme,int layout,int width,int title,String t,int message,String m);
    native void addAction(ComponentDialog d,int host,String label,boolean enabled,boolean destructive,int icon,
                          boolean primary,boolean dark,float density,View.OnClickListener click);
    native void layoutActions(ComponentDialog d,int host,int width,float density,boolean rtl);
}
class NativeSettingsDropdownWindow {private static native long mountedRows(int count,float position,int above,int below);}
class NativeFeedbackOverlay {native void mount(FrameLayout host,String text,String tone,boolean dark,float density);}
class BootResumeContentView {native void render(View c,View m,FrameLayout h,View p,String msg,boolean done,float density,boolean dark);}
class NativeLibraryRaster {
    native long create();
    native void release(long h);
    native void waveform(long h,float[] coarse,float[] detail);
    native void bind(long h,int duration,int start,int end,long transport,long epoch,int pos,long at,boolean play,int lo,int hi);
    native boolean draw(long h,ByteBuffer buf,int w,int ht,float d,long now,int ink,int accent);
}
class RangeLayers {
    native ByteBuffer body(long h,int w,int ht,float d,int ink,int accent);
    native void retireWaveform(long h);
    native void releaseBody(long h);
    native int line(long h,ByteBuffer buf,int w,int ht,float d,long now,int ink);
    native boolean needsFrameAfterDraw(long h,long sampledAt,long finishedAt);
}
class NativeLibraryRangeSlots {static void mount(FrameLayout f,String id,int x,int y,int w,int h) {}}
class ReverbToolbarIcons {static void bind(Button b,String role,int dp,boolean leading,int edge) {}}
class ReverbSwitchMark {
    static native int sampleColor(int from,int to,long time);
    static void bind(CheckedTextView v,float d,boolean dark,int a,int b,int c,int e) {}
}
class ReverbMaterialBinding extends android.graphics.drawable.LayerDrawable {
    ReverbMaterialBinding(Drawable[] layers,int fill,int edge,int recipe,float density) {super(layers);}
    static native Drawable nativeWindowEdge(View v,boolean dark,boolean status,float d);
    static boolean matches(View v,int fill,int edge,int recipe,float d) {return false;}
    static Bitmap cachedGrain() {return null;}
    static void publishGrain(Bitmap b) {}
    static Drawable grainLayer(Bitmap b,int a,int x,int y) {return null;}
    static void release(View v) {}
}
class NoReplaceMoveNative {native int renameNoReplace(byte[] parent,byte[] src,byte[] dest);}
"""

def switch_core_classpath(directory):
    # androidx.core:core:1.18.0 resolved by the ordinary app. Never add this jar as D8 program input.
    api = os.environ.get('REVERB_ANDROIDX_CORE_API')
    if api:
        path = Path(api)
        if hashlib.sha256(path.read_bytes()).hexdigest() != 'e40dc80e32472b7b615052e79a5372c8e553d2d76edadab64f36c03ea8ffd7dc':
            raise ValueError('unexpected androidx.core:core:1.18.0 compile API')
        return path
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches/modules-2/files-2.1'
    aar = cache / 'androidx.core/core/1.18.0/ff046a9f2725d94c2eaaa82e08674bb761c17792/core-1.18.0.aar'
    if not aar.is_file() or hashlib.sha256(aar.read_bytes()).hexdigest() != '311d83ac67d394076ec21d12ed2d10a44b59cb2929b7dce00e5a90a93842e37d':
        raise ValueError('need resolved androidx.core:core:1.18.0 in GRADLE_USER_HOME or REVERB_ANDROIDX_CORE_API')
    path = directory / 'androidx-core-classpath.jar'
    with ZipFile(aar) as archive:
        path.write_bytes(archive.read('classes.jar'))
    return path


def check_compiled_switch_factory(dump):
    # Plain javac fixture only: release R8 may inline the factory and its singleton field.
    owner = 'app/smallthingz/nativecomponents/reverb/SwitchBinding'
    def instructions(header):
        body = re.search(header + r'\s*Code:\n((?:[ \t]+\d+:[^\n]+\n)+)', dump)
        return re.findall(r'^\s*\d+: (\w+).*?(?:// (.*))?$', body[1], re.M) if body else []
    expected = [('getstatic', 'Field PORT:L' + owner + ';'), ('areturn', '')]
    init = [('new', 'class ' + owner), ('dup', '')] + [
        ('getstatic', 'Field app/smallthingz/reverb/R$string.' + name + ':I')
        for name in ('switch_role', 'state_on', 'state_off')] + [
        ('invokespecial', 'Method ' + owner + '."<init>":(III)V'), ('putstatic', expected[0][1]), ('return', '')]
    if instructions(r'SwitchBinding binding\(\);') != expected or instructions(r'static \{\};') != init:
        raise ValueError('wrong compiled switch factory')


def check_unshrunk_switch_edges(classes):
    # Only the pre-R8 fixture has stable private method names. Check the actual producer
    # methods so a call in SupplierCaller or an unrelated helper cannot qualify the leaf.
    port, mark, native = gate.SWITCH_PORT, gate.SUPPLIER + 'ReverbSwitchMark;', gate.MIGRATED[gate.SWITCH]
    bind = gate.CURRENT_MANAGED[port]['bind']
    leaf_bind = '(' + port + bind[1:]
    update = '(Landroid/widget/CheckedTextView;FZIIII)V'
    for owner, method, sig, opcode, target, name, desc in (
            (port, 'bind', bind, 'static', mark, 'bind', leaf_bind),
            (mark, 'bind', leaf_bind, 'direct', mark, 'update', update),
            (mark, 'update', update, 'static', native, 'bindActive', '([JDIIIZ)V'),
            (mark, 'doFrame', '(J)V', 'direct', mark, 'sample', '(J)V'),
            (mark, 'sample', '(J)V', 'static', native, 'advance', '([JJF)V')):
        body = gate.method_code(classes.get(owner, ''), owner, method, sig)
        gate.require(re.search(r'\|[0-9a-f]+: invoke-' + opcode + r'(?:/range)? [^\n]+, '
                               + re.escape(target + '.' + name + ':' + desc) + r'(?=\s|$)', body),
                     f'missing pre-R8 {owner}.{method} -> {target}.{name}')


def fixture_arguments(signature):
    # Consume each complete field descriptor; a skipped token changes the Java overload.
    field = r'\[*(?:[BCDFIJSZ]|L[^.;\[()/\s]+(?:/[^.;\[()/\s]+)*;)'
    method = re.fullmatch(r'\(((?:' + field + r')*)\)(?:V|' + field + ')', signature)
    if not method:
        raise ValueError(f'invalid fixture method descriptor: {signature}')
    scalars = {'B': '(byte)0', 'C': '(char)0', 'S': '(short)0', 'I': '0', 'J': '0L',
               'F': '0f', 'D': '0d', 'Z': 'false'}
    return ', '.join(scalars.get(t, 'null') for t in re.findall(field, method[1]))


class FixtureArgumentsTest(unittest.TestCase):
    def test_all_parameter_forms(self):
        self.assertEqual(fixture_arguments('(BCSIJFDZ[[C[S[[Ljava/lang/String;Ljava/lang/Object;)[B'),
                         '(byte)0, (char)0, (short)0, 0, 0L, 0f, 0d, false, null, null, null, null')
        self.assertEqual(fixture_arguments('()V'), '')
        self.assertEqual(fixture_arguments('(JJIII[C[BZ[I)I'), '0L, 0L, 0, 0, 0, null, null, false, null')
        for bad in ('(I?J)V', '(V)V', '([V)V', '(Ljava/lang/String)V', '()I!', '(I)', '()VV'):
            with self.subTest(signature=bad), self.assertRaises(ValueError):
                fixture_arguments(bad)


def d8_fixture(directory, app_source, *, legacy_blob=False, typography=False, supplier=False):
    directory.mkdir()
    sources = {
        'App.java': app_source,
        'ComponentDialog.java': """package androidx.activity;
            public class ComponentDialog extends android.app.Dialog {
                public ComponentDialog(android.content.Context c,int t) {super(c,t);}
            }""",
        'NativeMeasuredBlob.java': """package app.smallthingz.reverb.nativeui;
            class NativeMeasuredBlob {native void shape(float s,boolean compact,boolean visuallyEnabled,float a,float[] bins,float[] points);}""",
        'NativeSurfaceMaterial.java': """package org.smallthingz.ui;
            public class NativeSurfaceMaterial {
                static {
                    try {
                        System.loadLibrary("smallthingz_ui_jni");
                        colorNative(false, 0);
                    } catch (UnsatisfiedLinkError e) {
                        System.loadLibrary("smallthingz_inspection_jni");
                    }
                }
                private static native int colorNative(boolean dark,int role);
                private static native int grainNative(int seed,int[] pixels);
                public static native long pageInk(int background,int alpha,int preferred);
            }""",
        'Callbacks.java': """package io.smallthingz.nativeui;
            import android.view.View;
            import android.text.*;
            class RustActionListener implements View.OnClickListener {
                private final long token;
                RustActionListener(long token) {this.token=token;}
                private native void onClickWithToken(long token,View v);
                private static void applyRadioState(android.widget.CheckedTextView v,boolean p,boolean s) {}
                public void onClick(View v) {onClickWithToken(token,v);}
            }
            class RustTextWatcher implements TextWatcher {
                private final long token;
                RustTextWatcher(long token) {this.token=token;}
                private native void afterTextChangedWithToken(long token,Editable e);
                public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
                public void onTextChanged(CharSequence s,int start,int before,int count) {}
                public void afterTextChanged(Editable e) {afterTextChangedWithToken(token,e);}
            }""",
    }
    if typography:
        sources['ReverbAndroidTypography.java'] = """package app.smallthingz.reverb.nativeui;
            class ReverbAndroidTypography {
                private static native float convert(float v,float d,float scale,boolean inverse);
                static void bind(android.widget.TextView view,String kind) {}
            }"""
        sources['NativeSettingsStorage.java'] = """package app.smallthingz.reverb.nativeui;
            import android.widget.FrameLayout;
            import android.widget.Button;
            class NativeSettingsStorage {
                public static int[] measure(FrameLayout host, String path, int width, String move, int inner, boolean rtl) {
                    return new int[]{width, inner};
                }
                public static void surface(FrameLayout host, Button button, boolean move, int fill, int ripple) {}
            }"""
        sources['ReverbSettingsAppearance.java'] = """package app.smallthingz.reverb.nativeui;
            class ReverbSettingsAppearance {
                static void bindEditor(android.widget.EditText view,int accent) {}
                static void bindEditor(android.widget.EditText view,int accent,float width,int alpha) {}
            }"""
    if supplier:
        # Compile the selected production declarations, not Java generated from the checker.
        pkg = 'app.smallthingz.nativecomponents.reverb.'
        src = sources['App.java']
        src = src.replace('private void bindRecordingRow(Button button, String key, boolean selected, int rippleColor) {}',
            'private String bindRecordingRow(Button button, String key, boolean selected) {return "";} '
            'private void dispatchRecordingMenu(View button, String key, android.graphics.PointF origin) {}')
        sources['RootAdjunct.java'] = """package io.smallthingz.nativeui;
            public final class RootAdjunct { private RootAdjunct(long id) {}
                public native int deliver(android.view.View view,int op,long a,long b,long c); }"""

        # Current builds compile the drawable from the supplier Java source set below.
        # Pure Java ABI fixture, not the production Kotlin dial or bootstrap.
        src = src.replace('class NativeSettingsClearanceDial {', 'class FixtureClearanceCaller {')
        sources['ClearanceDialResources.java'] = ('package ' + pkg.rstrip('.') + '; '
            + 'public final class ClearanceDialResources { public int maximumLabelHeight(android.widget.FrameLayout host,int width,boolean rtl){return width;} }')
        src = re.sub(r'^class NativeConfirmation(?:Dialog|Window)\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class ReverbSwitchMark\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class ReverbMaterialBinding\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class NativeLibraryRangeSlots .*$', '', src, flags=re.M)  # historical fixture only
        src = re.sub(r'(?:(?:public|private|static|final)\s+)*native\s+[^{;]+;', '', src)
        src = src.replace('w.nativeOpen(f,f,f,getClassLoader())', pkg + 'RendererBridge.openConfigured(w,f,f,f,getClassLoader(),new ' + pkg + 'ReverbWindowBindings('
                          + 'app.smallthingz.reverb.nativeui.ReverbAndroidTypography.port(),ReverbSwitchPorts.binding(),new ' + pkg + 'ClearanceDialResources(),new ' + pkg + 'ButtonPresentation(app.smallthingz.reverb.nativeui.ReverbAndroidTypography.port(),' + ','.join(['1'] * 22) + ')))')
        src = src.replace('w.nativePresent', pkg + 'RendererBridge.nativePresent').replace('w.nativeClose', pkg + 'RendererBridge.nativeClose')
        for var, cls in [('puck', 'NativeFineSeekRust'), ('dial', 'NativeClearanceDialRust'), ('slider', 'NativeCompressionSliderRust')]:
            src = src.replace(var + '.', pkg + cls + '.')
        src = src.replace('class NativeReverbWindow {', 'class NativeReverbWindow { '
            + pkg + 'NativeHomeBufferProjection projection = new ' + pkg + 'NativeHomeBufferProjection(); '
            + 'void place(FrameLayout v) { projection.bind(v,"",0f,0f); projection.pose(false,0f,1f); projection.unbind(); }')
        # The Java-only D8 fixture checks the static ABI; executed Kotlin inputs prove placement.
        src = re.sub(r'^class NativeLibraryRenameField \{.*?^}', '', src, flags=re.M | re.S)
        sources['NativeLibraryRenameField.java'] = ('package ' + pkg.rstrip('.') + '; public final class NativeLibraryRenameField {'
            'public static long measureParts(android.widget.FrameLayout layer,int width){return width;}}')
        sources.pop('ReverbSettingsAppearance.java', None)
        sources.pop('NativeSettingsStorage.java', None)
        src = re.sub(r'^class ReverbToolbarIcons .*$', '', src, flags=re.M)
        # The current wheel paints in an Android callback, not the generic supplier caller.
        src = src.replace('class NativeHomeDurationWheel {', """class NativeHomeDurationWheel extends android.view.ViewGroup {
            NativeHomeDurationWheel(android.content.Context c) { super(c); }
            protected void onLayout(boolean changed,int l,int t,int r,int b) {}
            protected void onDraw(android.graphics.Canvas c) {
                new app.smallthingz.nativecomponents.reverb.HomeDurationBridge.Replay().draw(c,null,null,null,null,null,":",
                    0,0,1f,0,0f,0,0,0,0,0,0f,0f,0f);
            }""")
        sources['App.java'] = src
        sources['HomeRangeCaller.java'] = HOME_CALLER_JAVA
        sources.pop('NativeMeasuredBlob.java')
        root = Path(gate.__file__).resolve().parents[1]
        java = root / gate.SUPPLIER_ROOT / 'java'
        sources['ReverbSwitchPorts.java'] = (root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ReverbSwitchPorts.java').read_text()
        sources['ReverbAndroidTypography.java'] = (root / 'app/src/nativeAndroid/java' /
            (gate.TYPOGRAPHY[1:-1] + '.java')).read_text()
        sources['R.java'] = '''package app.smallthingz.reverb;
            public final class R {
                public static final class string { public static final int template_percent=3, in_progress=4;
                    public static int switch_role=5, state_on=6, state_off=7; }
                public static final class dimen { public static final int native_editor_cursor_width=8; }
                public static final class integer { public static final int native_editor_selection_alpha=9; }
                public static final class id {
                public static final int native_text_binding=1, native_timestamp_measure=2;
            }}'''
        for path in java.rglob('*.java'):
            if path == java / (gate.SUPPLIER[1:] + 'ReverbEntryWindow.java'):
                continue  # Managed Activity; this JNI fixture has no AndroidX activity classpath.
            sources[path.name] = path.read_text()
        sources['NativeLibraryRefreshViewport.java'] = '''package app.smallthingz.reverb;
            import app.smallthingz.nativecomponents.reverb.LibraryRefreshMount;
            class NativeLibraryRefreshViewport extends android.view.View {
                NativeLibraryRefreshViewport(android.content.Context c) { super(c); }
                private LibraryRefreshMount indicator;
                void bindRefresh(boolean busy) { indicator = new LibraryRefreshMount(this,1,2,null); sample(0L); }
                void sample(long now) { indicator.sample(false,.5f,80,58,now,1f); }
            }'''
        # The window and controls already have independent caller fixtures. Exercise
        # the remaining owners from another package using ordinary Java call sites.
        calls = ['app.smallthingz.nativecomponents.reverb.DetailRevealGeometry.library(0,1,0,1,false,false,0,1,0,1);',
                 'app.smallthingz.nativecomponents.reverb.DetailRevealGeometry.creation(0,1,0,1);']
        calls.extend(pkg + 'EntryPolicy.' + call for call in (
            'orientation(600);', 'launchIntent(null);', 'restoreRoutes(false, null, null);'))
        for owner in sorted(gate.SUPPLIER_OWNERS - gate.CALL_OWNERS - {gate.RENDERER, gate.REFRESH, gate.TIMESTAMP}):
            target = owner[1:-1].replace('/', '.')
            if owner in REFRESH_RENDERER or owner in gate.PROJECTION_EXPORTS:
                continue  # Private entries are exercised by the production Java wrappers.
            if owner == gate.MIGRATED[gate.TYPOGRAPHY]:
                calls.append(f'{target}.convert(1f,1f,1f,false);')  # Retained ABI; resolve uses the real port.
                continue
            if owner == gate.VIS_FFT:
                sources['AudioVisualizationAnalyzer.java'] = (
                    'package app.smallthingz.reverb; class PcmSampleFormat {} '
                    'class CaptureReadIdentity {} class CaptureIoCoordinator {static class Input {}} '
                    'class CapturePcmRing {static class Packet {}} '
                    'class ReverbService {static class BufferSlot {} static class VisualizationFrame {} '
                    'void consumeQueuedCapture(CaptureIoCoordinator.Input i,CapturePcmRing.Packet p,byte[] b){'
                    'publishVisualization(b,0,0,null,null);} '
                    'private AudioVisualizationAnalyzer visualizationAnalyzerForAudioOwner(){return new AudioVisualizationAnalyzer();} '
                    'private void publishVisualization(byte[] b,int off,int n,BufferSlot slot,CaptureReadIdentity read){'
                    'visualizationAnalyzerForAudioOwner().analyze(b,off,n,null,1,48000,false,slot,0L,0L);} } '
                    'class AudioVisualizationAnalyzer { ReverbService.VisualizationFrame analyze(byte[] pcm,'
                    'int offset,int count,PcmSampleFormat format,int channels,int rate,boolean quiet,'
                    'ReverbService.BufferSlot slot,long command,long continuity){'
                    + target + '.spectrum256(null,null,null,null,1,1,rate,0,null); return null;}}')
                continue
            if owner == gate.SUPPLIER + 'ExportPcmTile;':
                sources['PcmNormalizer.java'] = ('package app.smallthingz.reverb; class PcmNormalizer { static void tile(byte[] a, byte[] b) {'
                                                 + target + '.convert(a,0,1,false,1,1,b,0,1,2); } }')
                continue
            if owner == gate.ABOUT_ROUTE:
                calls.append(f'{target} about = new {target}(null,null,1,2,3,4,5,6,7,8); about.start(false); about.theme(false); about.closeControl(); about.save(null); about.restore(null); about.repository(); about.back(); about.stop();')
                continue
            if owner == gate.BRAND_PLATE:
                calls.append(f'{target} plate = new {target}(null,0,0,0,0); plate.refresh(null); plate.detach(); '
                             f'plate.resize(0,0); plate.beginDraw(null); plate.paint(null,null,0,0); {target}.outline(null,0,0);')
                continue
            if owner == gate.FEEDBACK_VISIBILITY:
                calls.append(f'{target} feedback = new {target}(); feedback.target(true,101); feedback.frame(1L,1f); feedback.reset();')
                continue
            if owner == gate.LIBRARY_ATTACH:
                sources['AttachCaller.java'] = ATTACH_CALLER_JAVA
                continue
            if owner == gate.LIBRARY_TOOLBAR:
                calls.append(f'new {target}().sample(.5f, true, false);')
                continue
            if owner == gate.HOME_BUFFER:
                calls.append(f'{target} motion = {target}.create(0); {target}.dragStarted(motion); {target}.dragged(motion,1f,2f);')
                continue
            if owner == gate.FEEDBACK_TIMEOUT:
                calls.append(f'{target}.bind(null).calculateRecommendedTimeoutMillis(0L, false, true, true);')
                continue
            if owner == gate.ROUTE_STACK:
                calls.append(f'{target} routes = new {target}(false, null);')
                calls.extend(['routes.snapshot();', 'routes.navigate(null);', 'routes.openSavedRecordingLibrary();', 'routes.back();'])
                continue
            if owner not in gate.SUPPLIER_STATIC:
                target += '.INSTANCE'
            for name, sig in gate.CURRENT_EXPORTS[owner].items():
                if owner == gate.MIGRATED[gate.SWITCH] and name in ('advance', 'bindActive'):
                    continue  # Actual supplier mark invokes both; no synthetic substitute.
                if owner == gate.WHEEL_BRIDGE and name == 'project':
                    continue  # Only the production replay calls the private projection.
                calls.append(f"{target}.{name}({fixture_arguments(sig)});")
        sources['SupplierCaller.java'] = 'package fixture; class SupplierCaller { void call() {' + '\n'.join(calls) + '} }'
        for annotation in ('Keep', 'Nullable'):
            sources[annotation + '.java'] = 'package androidx.annotation; public @interface ' + annotation + ' {}'
    if legacy_blob:
        sources['NativeSurfaceMaterial.java'] = sources['NativeSurfaceMaterial.java'].replace(
            '"smallthingz_ui_jni"', '"smallthingz_inspection_jni"')
        sources['NativeMeasuredBlob.java'] = sources['NativeMeasuredBlob.java'].replace('boolean visuallyEnabled,', '')
    compiler_cp = os.getenv('REVERB_KOTLIN_COMPILER_CP') if supplier else None
    if compiler_cp:
        # Compile the actual viewport/gesture parent against the supplier and fixture resource/material adapters.
        del sources['NativeLibraryRefreshViewport.java']
        sources['NativeSurfaceMaterial.java'] = sources['NativeSurfaceMaterial.java'].replace('static {', '''
            public static final int NEUTRAL_FILL=1, MUTED_INK=2;
            public static int color(android.content.Context c,boolean d,int role) { return 0; }
            public static int foregroundGrainAlpha(boolean d) { return 0; }
            static {''', 1)
    for name, source in sources.items():
        (directory / name).write_text(source)
    android = os.environ['ANDROID_JAR']
    core = switch_core_classpath(directory) if supplier else None
    compile_cp = os.pathsep.join([android, str(core)]) if core else android
    subprocess.run([os.environ.get('JAVAC', 'javac'), '--release', '8', '-Xlint:-options', '-classpath', compile_cp, '-d', directory,
                    *(directory / name for name in sources)], check=True)
    d8_classpath = ['--classpath', str(core)] if core else []
    if supplier:
        dump = subprocess.check_output([os.environ.get('JAVAP', 'javap'), '-p', '-c', '-classpath', directory,
                                        'app.smallthingz.reverb.ReverbSwitchPorts'], text=True)
        check_compiled_switch_factory(dump)
        facade = subprocess.check_output([os.environ.get('JAVAP', 'javap'), '-p', '-c', '-classpath', directory,
            'app.smallthingz.reverb.nativeui.ReverbAndroidTypography'], text=True)
        gate.require(re.search(r'invokespecial\s+#\d+\s+// Method app/smallthingz/nativecomponents/reverb/'
                               r'TextViewTypography\."<init>":\(IIII\)V', facade.partition('static {};')[2]),
                     'missing four-resource typography factory constructor')
    if compiler_cp:
        stdlib = os.environ['REVERB_KOTLIN_STDLIB']
        d8_classpath += ['--classpath', stdlib]
        stubs = directory / 'CatalogDependencies.kt'
        stubs.write_text('''package app.smallthingz.reverb
            internal open class NativeCatalogScrollView(c: android.content.Context): android.widget.ScrollView(c) {
                var pinnedHeaderHeight = 0
                var darkThumb = false
                fun canStartThumbDrag(x: Float, y: Float) = false
                fun cancelCatalogMotion() {}
            }
            internal object ReverbAndroidRuntime { fun ensureLoaded() {} }
        ''')
        product = Path(gate.__file__).resolve().parents[1] / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        subprocess.run(['java', '-Xmx384m', '-cp', compiler_cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-jvm-target', '1.8', '-classpath',
                        os.pathsep.join((android, str(directory), stdlib)), '-d', directory, stubs,
                        product / 'NativeLibraryPanelViewport.kt', product / 'NativeLibraryRefreshViewport.kt'], check=True)
    blocks = dump_fixture_classes(directory, android, d8_classpath)
    if supplier:
        check_unshrunk_switch_edges(blocks)
    return blocks


def dump_fixture_classes(directory, android, d8_classpath=()):
    subprocess.run([os.environ['D8'], '-JXmx256M', '--thread-count', '1', '--min-api', '28', '--lib', android, *d8_classpath, '--output', directory,
                    *sorted(directory.rglob('*.class'))], check=True)
    dump = subprocess.check_output([os.environ.get('DEXDUMP', 'dexdump'), '-d', '-n', directory / 'classes.dex'], text=True)
    return dict(gate.class_blocks(io.StringIO(dump)))


@unittest.skipUnless(os.getenv('D8') and os.getenv('ANDROID_JAR'), 'set D8 and ANDROID_JAR for SDK fixtures')
class CompiledDexBoundaryTest(unittest.TestCase):
    def test_compiled_library_attach_calls(self):
        owner = gate.LIBRARY_ATTACH
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        android = os.environ['ANDROID_JAR']
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            caller = directory / 'AttachCaller.java'
            caller.write_text(ATTACH_CALLER_JAVA)
            subprocess.run([os.environ.get('JAVAC', 'javac'), '--release', '8', '-classpath', android,
                            '-d', directory, caller, *(java / (o[1:-1] + '.java') for o in (owner, HOME_LOADER))], check=True)
            real = dump_fixture_classes(directory, android)
        edge = owner + '.transition:' + gate.CURRENT_EXPORTS[owner]['transition']
        for public in ('arm', 'retire'):
            self.assertIn(owner + '.' + public + ':', real['Lfixture/AttachCaller;'])
        good = dict(fixture_blocks(listener())) | real
        gate.check_dex(good.items())
        # Keep the real private native declaration but remove every instruction that reaches it.
        with self.assertRaisesRegex(ValueError, 'missing LibraryAttachPlayback.transition'):
            gate.check_dex((good | {owner: real[owner].replace(edge, edge.replace('.transition:', '.unused:'))}).items())

    def test_compiled_projection_owners(self):
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        android = os.environ['ANDROID_JAR']
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            subprocess.run([os.environ.get('JAVAC', 'javac'), '--release', '8', '-classpath', android, '-d', directory,
                            *(java / (o[1:-1] + '.java') for o in (*gate.PROJECTION_EXPORTS, HOME_LOADER))], check=True)
            real = dump_fixture_classes(directory, android)
        self.assertEqual(set(real), {*gate.PROJECTION_EXPORTS, gate.READOUT, HOME_LOADER})
        gate.check_dex((dict(fixture_blocks(listener())) | real).items())

    def test_compiled_range_view_slots(self):
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        production = java / (gate.RANGE_VIEW_SLOTS[1:-1] + '.java')
        android = os.environ['ANDROID_JAR']
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            subprocess.run([os.environ.get('JAVAC', 'javac'), '--release', '8', '-classpath', android,
                            '-d', directory, production], check=True)
            real = dump_fixture_classes(directory, android)
        self.assertIn(gate.RANGE_VIEW_SLOTS, real)
        gate.check_dex((dict(fixture_blocks(listener())) | real).items())

    def test_compiled_home_range_math(self):
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        android = os.environ['ANDROID_JAR']
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            caller = directory / 'HomeRangeCaller.java'
            caller.write_text(HOME_CALLER_JAVA)
            subprocess.run([os.environ.get('JAVAC', 'javac'), '--release', '8', '-classpath', android,
                            '-d', directory, caller, *(java / (o[1:-1] + '.java') for o in (HOME_RANGE, HOME_LOADER))],
                           check=True)
            real = dump_fixture_classes(directory, android)
        self.assertEqual(real.keys(), {HOME_RANGE, HOME_LOADER, HOME_CALLER})
        good = dict(fixture_blocks(listener())) | real
        gate.check_dex(good.items())
        calls = re.findall(r'\|[0-9a-f]+: invoke-static(?:/range)? [^\n]+, ' + re.escape(HOME_RANGE)
                           + r'\.([^:]+):(\S+)', real[HOME_CALLER])
        self.assertCountEqual(calls, HOME_ABI.items())

    def test_compiled_jni_owners_and_independently_broken_dex_definitions(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            static = d8_fixture(root / 'static', APP_FIXTURE)
            gate.check_dex(static.items(), gate.STATIC_SHIM_CAPTURE)
            successor_source = APP_FIXTURE.replace(
                'float d,boolean dark,int a,int b,int c,int e)',
                'float d,boolean checked,boolean enabled,int a,int b,int c,int e,Bitmap tile,int alpha)')
            linked = d8_fixture(root / 'linked', successor_source)
            gate.check_dex(linked.items(), gate.LINKED_SHIM_CAPTURE)
            successor_source = successor_source.replace('boolean rtl, float scale);',
                'boolean rtl, float scale, int clearanceWidthDp, int tileGutterDp);').replace(
                '1f,false,true,1f);', '1f,false,true,1f,12,4);')
            menu_source = '''
class NativeAnchoredMenu {
    private final native Button mountAction(LinearLayout host, String label, boolean enabled,
        View.OnClickListener action);
}
'''
            successor_source += menu_source
            menu_capture = d8_fixture(root / 'menu-capture', successor_source, typography=True)
            gate.check_dex(menu_capture.items(), gate.MENU_CAPTURE)
            with self.assertRaisesRegex(ValueError, 'NativeHomeDurationWheel'):
                gate.check_dex(menu_capture.items(), gate.RENAME_CAPTURE)
            successor_source += '''
class NativeLibraryRenameField {
    static long measureParts(FrameLayout layer, int width) {return width;}
}
class NativeHomeDurationWheel {
    private static native void readFaces(double position, double phase, int count, int width,
                                         int height, int[] output);
}
'''
            successor_source = successor_source.replace('private void dispatch(',
                'private int[] captureControlInputs() {return new int[11];} '
                'private int[] incidentDetailHeights() {return new int[0];} private void dispatch(')
            fine_seek = """
final class NativeFineSeekRust {
    final native long create();
    final native void close(long handle);
    final native void step(long handle, int op, int width, int height, int logicalHeight,
        float density, float slop, float duration, boolean compact, boolean enabled, long key,
        float x, float y, long nanos, float[] output);
}
"""
            dial = """
final class NativeClearanceDialRust {
    public final native long create(float min, float max, float reset);
    public final native void bind(long handle, float value, boolean enabled);
    public final native long event(long handle, int op, int id, float x, float y, float density);
    public final native void face(long handle, int width, int height, int maxLabelHeight,
        int labelWidth, int labelHeight, float density, float[] out);
    public final native void close(long handle);
}
"""
            slider = """
final class NativeCompressionSliderRust {
    public final native long create();
    public final native void bind(long id, int level, boolean enabled, int width, int height, float density, boolean rtl);
    public final native int input(long id, int operation, float argument);
    public final native boolean draw(long id, ByteBuffer pixels, int thumb, int active, int inactive, int tick, int grainAlpha);
    public final native void close(long id);
}
"""
            range_updates = """
    native void progress(long handle, float[] coarse, int coarseBuilt, float[] detail, int detailBuilt);
    native void motion(long handle, float morph, float coarse, float detail, float phase);
"""
            successor_source = successor_source.replace('class RangeLayers {', 'class RangeLayers {' + range_updates)
            successor_source += fine_seek + dial + slider
            caller = """
class NativeCompressionSlider {
    void exercise(NativeCompressionSliderRust slider, ByteBuffer pixels) {
        long id = slider.create();
        slider.bind(id, 2, true, 192, 48, 2f, false);
        slider.input(id, 1, 4f);
        slider.draw(id, pixels, 1, 2, 3, 4, 51);
        slider.close(id);
    }
}
class NativeSettingsClearanceDial {
    public static int maximumLabelHeight(FrameLayout layer, int width, boolean rtl) {return width;}
    void exercise(NativeClearanceDialRust dial) {
        long handle = dial.create(0f, 8f, 3f);
        dial.bind(handle, 3f, true);
        dial.event(handle, 1, 2, 1f, 2f, 3f);
        dial.face(handle, 100, 120, 20, 30, 40, 1f, new float[9]);
        dial.close(handle);
    }
}
class NativeFineSeekPuck {
    void exercise(NativeFineSeekRust puck) {
        long handle = puck.create();
        puck.step(handle,1,2,3,4,1f,2f,3f,true,false,5L,6f,7f,8L,new float[64]);
        puck.close(handle);
    }
}
"""
            pre_grain = (successor_source + caller).replace('int tick, int grainAlpha);', 'int tick);').replace(
                'slider.draw(id, pixels, 1, 2, 3, 4, 51);', 'slider.draw(id, pixels, 1, 2, 3, 4);')
            before_height = d8_fixture(root / 'before-height', pre_grain, typography=True)
            old_window = {owner: before_height[owner] for owner in (gate.WINDOW, gate.ACTIVITY)}
            successor_source = successor_source.replace('int clearanceWidthDp, int tileGutterDp);',
                'int clearanceWidthDp, int tileGutterDp, int compressionHeightPx);').replace(
                '1f,false,true,1f,12,4);', '1f,false,true,1f,12,4,60);')
            selector = """class NativeSettingsSelectorSlots {
    public static int[] measure(FrameLayout layer, String id, int width, boolean rtl) {return new int[]{(int) width};}
}
"""
            successor_source += selector
            good = d8_fixture(root / 'good', successor_source + caller, typography=True, supplier=True)
            gate.check_dex(good.items())
            invocations = set(re.findall(r'\|[0-9a-f]+: invoke-(static|virtual|direct)(?:/range)? [^\n]+, (L[^;]+;)\.([^:]+):(\S+)',
                                         '\n'.join(good.values())))
            for owner in gate.SUPPLIER_OWNERS:
                for name, sig in gate.CURRENT_EXPORTS[owner].items():
                    if (owner, name) == (gate.BRAND_PLATE, 'rasterize'):
                        continue  # Retained exported native, no Java call from the plate.
                    opcode = ('static' if gate.supplier_static(owner, name) else
                              'direct' if (owner, name) in gate.PRIVATE_NATIVES else 'virtual')
                    self.assertIn((opcode, owner, name, sig), invocations)
            for owner in gate.MIGRATED:
                self.assertNotRegex(good.get(owner, ''), r'access\s*: 0x[\da-fA-F]+ \([^)]*\bNATIVE\b')
            with self.assertRaisesRegex(ValueError, 'obsolete native DEX provider'):
                gate.check_dex((good | {gate.MOVE: static[gate.MOVE]}).items())
            wrapper = good[gate.TEXT_PORT]
            decoy = wrapper.replace(gate.TIMESTAMP + '.measure:', 'Lother/Decoy;.measure:')
            with self.assertRaisesRegex(ValueError, 'measureTimestamp'):
                gate.check_dex((good | {gate.TEXT_PORT: decoy}).items())
            # A correct invocation in a helper or the other leaf does not satisfy either Android callback.
            for leaf in REFRESH_LEAVES:
                body = good[leaf]
                for old, new in ((REFRESH_SURFACE + '.paintLeaf:', 'Lother/Decoy;.paintLeaf:'),
                                 ('.onDraw:' + DRAW_CANVAS, '.unused:' + DRAW_CANVAS),
                                 ('(PROTECTED)', '(STATIC)')):
                    self.assertIn(old, body)
                    with self.subTest(leaf=leaf, old=old), self.assertRaises(ValueError):
                        gate.check_refresh_draw(good | {leaf: body.replace(old, new), 'Lother/Decoy;': body})
                with self.subTest(missing=leaf), self.assertRaises(ValueError):
                    gate.check_refresh_draw({k: v for k, v in good.items() if k != leaf})
            body = good[REFRESH_SURFACE]
            for old, new in ((REFRESH_SURFACE + '.sample:' + REFRESH_SAMPLE, 'Lother/Decoy;.sample:' + REFRESH_SAMPLE),
                             (gate.REFRESH + '.draw:' + REFRESH_INK, 'Lother/Decoy;.draw:' + REFRESH_INK),
                             ('.paintLeaf:' + PAINT_LEAF + '\n', '.unused:' + PAINT_LEAF + '\n')):
                self.assertIn(old, body)
                with self.subTest(edge=old), self.assertRaises(ValueError):
                    gate.check_refresh_draw(good | {REFRESH_SURFACE: body.replace(old, new), 'Lother/Decoy;': body})
            legacy = refresh_method(gate.REFRESH_VIEWPORT, 'draw', DRAW_CANVAS, 'PUBLIC',
                                    [('static/range', gate.REFRESH, 'draw',
                                      '(Landroid/graphics/Canvas;Landroid/graphics/Paint;IIIIIFFZZJ)V')])
            with self.assertRaises(ValueError):
                gate.check_refresh_draw(good | {gate.REFRESH_VIEWPORT: good[gate.REFRESH_VIEWPORT] + legacy})
            bridge = good[gate.REFRESH]
            with self.assertRaises(ValueError):
                gate.check_dex((good | {gate.REFRESH: bridge.replace('PUBLIC STATIC NATIVE', 'PUBLIC NATIVE')}).items())
            retired = gate.SUPPLIER + 'RoutePolicy;'
            stale_route = good[gate.ROUTE_STACK].replace(gate.ROUTE_STACK + '.restore:', retired + '.apply:')
            with self.assertRaisesRegex(ValueError, 'obsolete control invocation.*RoutePolicy'):
                gate.check_dex((good | {gate.ROUTE_STACK: stale_route}).items())
            route = good[gate.ROUTE_STACK]
            stripped, hits = re.subn(r"(name\s*: '<init>'\s+type\s*: ')\(\)V(')", r'\g<1>(Z)V\2', route)
            self.assertEqual(hits, 1)
            with self.assertRaisesRegex(ValueError, 'missing private entry route constructor'):
                gate.check_dex((good | {gate.ROUTE_STACK: stripped}).items())
            public = route.replace('PRIVATE NATIVE', 'PUBLIC NATIVE')
            self.assertNotEqual(route, public)
            with self.assertRaisesRegex(ValueError, 'private native restore'):
                gate.check_dex((good | {gate.ROUTE_STACK: public}).items())
            unused = route.replace(gate.ROUTE_STACK + '.restore:', 'Lother/Route;.restore:')
            with self.assertRaisesRegex(ValueError, 'missing private route restore'):
                gate.check_dex((good | {gate.ROUTE_STACK: unused}).items())
            for name, sig in gate.CURRENT_EXPORTS[gate.ROUTE_STACK].items():
                header = r"(name\s*: '" + name + r"'\s+type\s*: '" + re.escape(sig) + r"'\s+access\s*: 0x[\da-f]+ \()"
                wrong, hits = re.subn(header, r'\g<1>STATIC ', route)
                self.assertEqual(hits, 1)
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, name):
                    gate.check_dex((good | {gate.ROUTE_STACK: wrong}).items())
            for field, sig in gate.ROUTE_FIELDS.items():
                header = r"(name\s*: '" + field + r"'\s+type\s*: ')" + re.escape(sig) + r"('\s+access\s*: 0x[\da-f]+ \()([^)]*)\)"
                for replacement in (r"\g<1>J\g<2>\3)", r"\g<1>" + sig + r"\g<2>PUBLIC)"):
                    wrong, hits = re.subn(header, replacement, route)
                    self.assertEqual(hits, 1)
                    with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'wrong JNI route field ' + field):
                        gate.check_dex((good | {gate.ROUTE_STACK: wrong}).items())
            # Storage.measure exists in both sets. It cannot fulfill the missing selector callback.
            with self.assertRaisesRegex(ValueError, 'missing DEX definition .*NativeSettingsSelectorSlots'):
                gate.check_dex({owner: body for owner, body in good.items() if owner != gate.SETTINGS_SELECTORS}.items())
            # The four-color predecessor and the foreground-grain ABI share an ELF short name.
            grain_owner = gate.MIGRATED[gate.COMPRESSION_SLIDER]
            old_sig = re.search(r"name\s*: 'draw'\s+type\s*: '([^']+)'", before_height[gate.COMPRESSION_SLIDER])[1]
            before_draw = good[grain_owner].replace(gate.CURRENT_EXPORTS[grain_owner]['draw'], old_sig)
            with self.assertRaisesRegex(ValueError, 'NativeCompressionSliderRust.*draw'):
                gate.check_dex((good | {grain_owner: before_draw}).items())
            old_draw_calls = before_height[gate.APP + 'NativeCompressionSlider;'].replace(gate.COMPRESSION_SLIDER, gate.MIGRATED[gate.COMPRESSION_SLIDER]).replace('invoke-virtual', 'invoke-static')
            with self.assertRaisesRegex(ValueError, 'incompatible control invocation.*draw'):
                gate.check_dex((good | {'Lfixture/SecondaryDraw;': old_draw_calls}).items())
            # A stale secondary caller must fail even while the live call and declaration match.
            for old_caller in (old_window[gate.ACTIVITY],
                               good[gate.ACTIVITY].replace('invoke-static/range', 'invoke-virtual/range')):
                with self.assertRaisesRegex(ValueError, 'incompatible native(Open|Present) invocation'):
                    gate.check_dex((good | {'Lfixture/SecondaryWindow;': old_caller}).items())
            with self.assertRaisesRegex(ValueError, 'obsolete native DEX provider'):
                gate.check_dex((good | {gate.WINDOW: old_window[gate.WINDOW]}).items())
            probes = """
                final native void geometry(int w,int h,int logical,float density,float start,float delta,float[] out);
                final native void sampleHorizontal(int w,int h,int logical,float density,float pull,long elapsed,float[] out);
            """
            leaked = d8_fixture(root / 'leaked-probes', (successor_source + caller).replace(
                'final class NativeFineSeekRust {', 'final class NativeFineSeekRust {' + probes) +
                'class NativeFineSeekProbe {' + probes + '} class NativeFineSeekPhaseProbe {}', typography=True)
            for owner in gate.HOST_PROBES:
                with self.assertRaisesRegex(ValueError, 'host-only class'):
                    gate.check_dex((good | {owner: leaked[owner]}).items())
            for retain, remove in (('geometry', 'sampleHorizontal'), ('sampleHorizontal', 'geometry')):
                body = leaked[gate.FINE_SEEK].replace(remove, 'unused')
                with self.assertRaisesRegex(ValueError, retain):
                    gate.check_dex((good | {gate.FINE_SEEK: body}).items())
                gate.check_dex((before_height | {gate.FINE_SEEK: body}).items(), gate.INCIDENT_CAPTURE)
            body = good[gate.WINDOW]
            header = r"(name\s*: 'captureControlInputs'\s+type\s*: ')\(\)\[I('\s+access\s*: 0x[0-9a-f]+ \()[^)]*\)"
            for sig, flags in (('()[J', 'PRIVATE'), ('()[I', 'PRIVATE STATIC'), ('()[I', 'PRIVATE NATIVE')):
                wrong, hits = re.subn(header, r'\g<1>' + sig + r'\g<2>' + flags + ')', body)
                self.assertEqual(hits, 1)
                with self.assertRaisesRegex(ValueError, 'captureControlInputs'):
                    gate.check_dex((good | {gate.WINDOW: wrong}).items())
            incident = header.replace('captureControlInputs', 'incidentDetailHeights')
            for sig, flags in (('()[J', 'PRIVATE'), ('()[I', 'PRIVATE STATIC'),
                               ('()[I', 'PRIVATE NATIVE'), ('()[I', 'PUBLIC')):
                wrong, hits = re.subn(incident, r'\g<1>' + sig + r'\g<2>' + flags + ')', body)
                self.assertEqual(hits, 1)
                with self.assertRaisesRegex(ValueError, 'incidentDetailHeights'):
                    gate.check_dex((good | {gate.WINDOW: wrong}).items())
            caller_owner = gate.APP + 'NativeFineSeekPuck;'
            for name in ('create', 'step', 'close'):
                wrong = good[caller_owner].replace(gate.MIGRATED[gate.FINE_SEEK] + '.' + name + ':', 'Lother/Owner;.' + name + ':')
                self.assertNotEqual(wrong, good[caller_owner])
                with self.assertRaisesRegex(ValueError, 'missing control invocation.*' + name):
                    gate.check_dex((good | {caller_owner: wrong}).items())
            dial_caller = gate.APP + 'FixtureClearanceCaller;'
            before_dial = {owner: body for owner, body in good.items() if owner not in (gate.MIGRATED[gate.CLEARANCE_DIAL], dial_caller)}
            gate.check_dex({k: v for k, v in before_height.items() if k not in (gate.CLEARANCE_DIAL, gate.SETTINGS_DIAL)}.items(), gate.INCIDENT_CAPTURE)
            with self.assertRaisesRegex(ValueError, 'NativeClearanceDialRust'):
                gate.check_dex(before_dial.items())
            for owner, mount, operations in (
                (gate.CLEARANCE_DIAL, dial_caller, ('create', 'bind', 'event', 'face', 'close')),
                (gate.COMPRESSION_SLIDER, gate.APP + 'NativeCompressionSlider;', ('create', 'bind', 'input', 'draw', 'close')),
            ):
                owner = gate.MIGRATED[owner]
                for name in operations:
                    symbol = owner + '.' + name + ':'
                    wrong = good[mount].replace(symbol, 'Lother/Owner;.' + name + ':')
                    self.assertNotEqual(wrong, good[mount])
                    with self.subTest(owner=owner, name=name), self.assertRaisesRegex(ValueError, 'missing control invocation.*' + name):
                        gate.check_dex((good | {mount: wrong}).items())
                wrong_opcode = good[mount].replace('invoke-static', 'invoke-virtual')
                with self.assertRaisesRegex(ValueError, 'incompatible control invocation'):
                    gate.check_dex((good | {mount: wrong_opcode}).items())
                extra_native = good[owner] + method('oldInput', '(JII)J')
                with self.assertRaisesRegex(ValueError, 'unexpected native methods'):
                    gate.check_dex((good | {owner: extra_native}).items())
            before_fine_seek = {owner: body for owner, body in good.items() if owner != gate.MIGRATED[gate.FINE_SEEK]}
            gate.check_dex({k: v for k, v in before_height.items() if k != gate.FINE_SEEK}.items(), gate.RENAME_CAPTURE)
            with self.assertRaisesRegex(ValueError, 'NativeFineSeekRust'):
                gate.check_dex(before_fine_seek.items())
            for label, changed in (
                ('static', fine_seek.replace('final native', 'static final native')),
                ('signature', fine_seek.replace('long create()', 'int create()')
                                       .replace('close(long', 'close(int')
                                       .replace('long nanos, float[]', 'int nanos, double[]')),
            ):
                range_change = (range_updates.replace('native void', 'static native void') if label == 'static'
                                else range_updates.replace('int coarseBuilt', 'long coarseBuilt')
                                                  .replace('float phase', 'double phase'))
                variant = successor_source.replace(fine_seek, changed).replace(range_updates, range_change)
                dial_change = (dial.replace('final native', 'static final native') if label == 'static'
                               else dial.replace('float min', 'double min').replace('boolean enabled', 'int enabled')
                                        .replace('long event', 'int event').replace('float[] out', 'int[] out')
                                        .replace('close(long', 'close(int'))
                slider_change = (slider.replace('final native', 'static final native') if label == 'static'
                                 else slider.replace('long create', 'int create').replace('boolean rtl', 'int rtl')
                                            .replace('float argument', 'double argument').replace('ByteBuffer pixels', 'byte[] pixels')
                                            .replace('close(long', 'close(int'))
                variant = variant.replace(dial, dial_change).replace(slider, slider_change)
                selector_change = (selector.replace('static int[]', 'int[]') if label == 'static'
                                   else selector.replace('int width', 'long width'))
                variant = variant.replace(selector, selector_change)
                dial_callback = ('public int maximumLabelHeight(FrameLayout layer, int width, boolean rtl)'
                                 if label == 'static' else
                                 'public static int maximumLabelHeight(FrameLayout layer, int width, int rtl)')
                variant += 'class NativeSettingsClearanceDial {' + dial_callback + ' {return width;}}'
                bad = d8_fixture(root / ('native-' + label), variant, typography=True)
                with self.assertRaisesRegex(ValueError, 'obsolete app clearance owner'):
                    gate.check_dex((good | {gate.SETTINGS_DIAL: bad[gate.SETTINGS_DIAL]}).items())
                with self.assertRaisesRegex(ValueError, 'NativeSettingsSelectorSlots.*measure'):
                    gate.check_dex((good | {gate.SETTINGS_SELECTORS: bad[gate.SETTINGS_SELECTORS]}).items())
                for owner, name in ((gate.FINE_SEEK, 'create'), (gate.FINE_SEEK, 'close'), (gate.FINE_SEEK, 'step'),
                                    (gate.RANGE, 'progress'), (gate.RANGE, 'motion'),
                                    *((gate.CLEARANCE_DIAL, n) for n in ('create', 'bind', 'event', 'face', 'close')),
                                    *((gate.COMPRESSION_SLIDER, n) for n in ('create', 'bind', 'input', 'draw', 'close'))):
                    declaration = r"name\s*: '" + name + r"'\s+type\s*: '[^']+'\s+access\s*: [^\n]+"
                    replacement = re.search(declaration, bad[owner]).group()
                    owner = gate.MIGRATED[owner]
                    if label == 'static' and owner in gate.SUPPLIER_STATIC:
                        replacement = replacement.replace('STATIC ', '')
                    wrong, hits = re.subn(declaration, replacement, good[owner])
                    self.assertEqual(hits, 1)
                    with self.subTest(method=name, change=label), self.assertRaisesRegex(ValueError, name):
                        gate.check_dex((good | {owner: wrong}).items())
            for owner, name, signature in (
                (gate.CLEARANCE_PORT, 'maximumLabelHeight', '(Landroid/widget/FrameLayout;IZ)I'),
                (gate.SETTINGS_SELECTORS, 'measure', '(Landroid/widget/FrameLayout;Ljava/lang/String;IZ)[I'),
                (gate.BUTTON_PORT, 'measure', '(Landroid/widget/FrameLayout;Ljava/lang/String;ILjava/lang/String;IZ)[I'),
                (gate.BUTTON_PORT, 'bind', '(Landroid/widget/Button;IIZI)V'),
                (gate.BUTTON_PORT, 'bindStorage', '(Landroid/widget/Button;IIZIZIII)V'),
                (gate.TEXT_PORT, 'measureTimestamp', '(Landroid/widget/FrameLayout;Ljava/lang/String;IZ)J'),
                (gate.TEXT_PORT, 'bindRole', '(Landroid/widget/TextView;I)V'),
                (gate.TEXT_PORT, 'bindSettingsEditor', '(Landroid/widget/EditText;I)V'),
            ):
                self.assertTrue(({name, signature} if owner in (gate.TEXT_PORT, gate.CLEARANCE_PORT, gate.BUTTON_PORT) else {owner[1:-1], name, signature}) <= gate.lookup_literals())
                header = r"(type\s*: '" + re.escape(signature) + r"'\s+access\s*: 0x[0-9a-f]+ \()[^)]*\)"
                for wrong in (good[owner].replace(signature, '()I'),
                              re.sub(header, r'\g<1>PUBLIC STATIC)' if owner in (gate.TEXT_PORT, gate.CLEARANCE_PORT, gate.BUTTON_PORT) else r'\g<1>PUBLIC)', good[owner]),
                              re.sub(header, r'\g<1>STATIC NATIVE)', good[owner])):
                    self.assertNotEqual(good[owner], wrong)
                    broken = good | {owner: wrong}
                    with self.assertRaisesRegex(ValueError, name):
                        gate.check_dex(broken.items())
                    legacy_wrong = before_height.get(owner, '').replace(signature, '()I')
                    gate.check_dex((before_height | {owner: legacy_wrong}).items(), gate.RENAME_CAPTURE)
            rename = good[gate.SUPPLIER_RENAME]
            for wrong in (rename.replace('STATIC', ''), rename.replace('STATIC', 'STATIC NATIVE'),
                          rename.replace('(Landroid/widget/FrameLayout;I)J', '(Landroid/widget/FrameLayout;I)I')):
                with self.assertRaisesRegex(ValueError, 'measureParts'):
                    gate.check_dex((good | {gate.SUPPLIER_RENAME: wrong}).items())
            instance = good[gate.MIGRATED[gate.DURATION_WHEEL]].replace('STATIC ', '')
            with self.assertRaisesRegex(ValueError, 'readFaces'):
                gate.check_dex((good | {gate.MIGRATED[gate.DURATION_WHEEL]: instance}).items())
            wrong_menu = d8_fixture(root / 'wrong-menu', successor_source.replace(
                'mountAction(LinearLayout', 'mountAction(FrameLayout'), typography=True)
            static_menu = d8_fixture(root / 'static-menu', successor_source.replace(
                'private final native Button mountAction', 'private static final native Button mountAction'),
                typography=True)
            for fixture in (wrong_menu, static_menu):
                with self.assertRaisesRegex(ValueError, 'NativeAnchoredMenu.*mountAction'):
                    gate.check_dex((before_height | {gate.ANCHORED_MENU: fixture[gate.ANCHORED_MENU]}).items(), gate.INCIDENT_CAPTURE)
            for fixture, profile in ((good, gate.LINKED_SHIM_CAPTURE), (linked, 'current')):
                with self.assertRaisesRegex(ValueError, 'invocation|obsolete native DEX provider|obsolete NativeLibraryRangeSlots|obsolete app-owned ReverbMaterialBinding|obsolete app switch mark Lapp/smallthingz/reverb/ReverbSwitchMark;|obsolete app confirmation owner|obsolete app clearance owner|obsolete app measured blob View|obsolete app settings editor owner Lapp/smallthingz/reverb/nativeui/ReverbSettingsAppearance;|obsolete app rename field Lapp/smallthingz/reverb/NativeLibraryRenameField;'):
                    gate.check_dex(fixture.items(), profile)
            with self.assertRaisesRegex(ValueError, 'TextViewTypography'):
                gate.check_dex(((owner, body) for owner, body in good.items() if owner != gate.TEXT_PORT))

            for candidate, contract in ((static, gate.LINKED_SHIM_CAPTURE), (linked, gate.STATIC_SHIM_CAPTURE)):
                with self.assertRaisesRegex(ValueError, 'ReverbSwitchMark.*bind'):
                    gate.check_dex(candidate.items(), contract)
            gate.check_dex(good.items())
            # Mutate one real dexdump declaration at a time; unused methods in
            # another class or correct method references cannot mask a bad definition.
            for owner, methods in gate.CURRENT_EXPORTS.items():
                for name, sig in methods.items():
                    header = r"(name\s*: '" + re.escape(name) + r"'\s+type\s*: ')" + re.escape(sig) + "'"
                    wrong, substitutions = re.subn(header, r"\g<1>()D'", good[owner], count=1)
                    self.assertEqual(substitutions, 1)
                    with self.subTest(owner=owner, method=name), self.assertRaisesRegex(ValueError, name):
                        gate.check_dex((good | {owner: wrong}).items())
            overload = good[gate.MIGRATED[gate.BLOB]] + method('shape', '(I)V')
            with self.assertRaisesRegex(ValueError, 'ambiguous JNI export'):
                gate.check_dex((good | {gate.MIGRATED[gate.BLOB]: overload}).items())
            changes = [
                ('NativeAboutScreen', 'native ComponentDialog createDialog', 'native NativeConfirmationDialog createDialog'),
                ('NativeConfirmationWindow', 'native NativeConfirmationDialog createDialog', 'native ComponentDialog createDialog'),
                ('NativeConfirmationDialog', 'public void cancel()', 'public void renamedCancel()'),
                ('RangeLayers', 'needsFrameAfterDraw(long h,long sampledAt,long finishedAt)', 'advancing(long h,long now)'),
                ('NativeLibraryRaster', 'int pos,long at', 'long pos,long at'),
                ('NativeFeedbackOverlay', 'String text,String tone', 'String text,int tone'),
                ('BootResumeContentView', 'View p,String msg,boolean done', 'View p,String msg,int done'),
                ('ReverbMaterialBinding', 'static native Drawable nativeWindowEdge', 'native Drawable nativeWindowEdge'),
                ('ReverbSwitchMark', 'long time', 'int time'),
                ('NativeReverbWindow', 'boolean selected, int rippleColor', 'boolean selected'),
                ('ReverbToolbarIcons', 'boolean leading,int edge', 'int leading,boolean edge'),
                ('NativeLibraryRangeSlots', 'static void mount(FrameLayout', 'void mount(FrameLayout'),
                ('NativeSettingsDropdownWindow', 'static native long mountedRows', 'native long mountedRows'),
            ]
            replacements = {old: new for _, old, new in changes}
            source = re.sub('|'.join(map(re.escape, replacements)), lambda m: replacements[m[0]], APP_FIXTURE)
            source = source.replace('private void bindActionKeys(View view, String action) {}', '')
            bad = d8_fixture(root / 'bad', source, legacy_blob=True)
            blob = gate.APP + 'nativeui/NativeMeasuredBlob;'
            with self.assertRaisesRegex(ValueError, 'NativeMeasuredBlob.*shape'):
                gate.check_dex((good | {gate.MIGRATED[blob]: bad[blob]}).items())
            captured = static | {blob: bad[blob], gate.WINDOW: bad[gate.WINDOW], gate.RANGE: bad[gate.RANGE]}
            del captured[gate.DROPDOWN]
            del captured[gate.SURFACE]
            with self.assertRaisesRegex(ValueError, 'NativeSurfaceMaterial load'):
                gate.check_dex((good | {gate.SURFACE: bad[gate.SURFACE]}).items())
            for method_name in ('colorNative', 'grainNative', 'pageInk'):
                header = r"(name\s*: '" + method_name + r"'\s+type\s*: '[^']+'\s+access\s*: 0x[0-9a-fA-F]+ \()[^)]*\)"
                for flags in ('PUBLIC STATIC', 'PUBLIC NATIVE'):
                    broken, hits = re.subn(header, r'\g<1>' + flags + ')', good[gate.SURFACE])
                    self.assertEqual(hits, 1)
                    with self.subTest(method=method_name, flags=flags), self.assertRaisesRegex(ValueError, method_name):
                        gate.check_dex((good | {gate.SURFACE: broken}).items())
            with self.assertRaisesRegex(ValueError, 'missing DEX definition.*NativeSurfaceMaterial'):
                gate.check_dex(((owner, body) for owner, body in good.items() if owner != gate.SURFACE))
            gate.check_dex(captured.items(), gate.CAPTURE)
            # Test the instance callback independently of bindRecordingRow.
            key_sig = '(Landroid/view/View;Ljava/lang/String;)V'
            header = r"(name\s*: 'bindActionKeys'\s+type\s*: ')" + re.escape(key_sig) + r"('\s+access\s*: 0x[0-9a-fA-F]+ \()[^)]*\)"
            for sig, flags in [(key_sig, 'PRIVATE STATIC'), (key_sig, 'PRIVATE NATIVE'),
                               ('(Landroid/view/View;)V', 'PRIVATE')]:
                wrong, hits = re.subn(header, r'\g<1>' + sig + r'\g<2>' + flags + ')', good[gate.WINDOW])
                self.assertEqual(hits, 1)
                with self.subTest(sig=sig, flags=flags), self.assertRaisesRegex(ValueError, 'bindActionKeys'):
                    gate.check_dex((good | {gate.WINDOW: wrong}).items())

            # Each capture method must survive with its original descriptor.
            for owner in (blob, gate.WINDOW, gate.RANGE):
                with self.subTest(captured_owner=owner), self.assertRaisesRegex(ValueError, 'shape|bindRecordingRow|advancing'):
                    gate.check_dex((captured | {owner: linked[owner]}).items(), gate.CAPTURE)
            for name, _, _ in changes:
                owner = gate.APP + name + ';'
                with self.subTest(owner=owner), self.assertRaisesRegex(ValueError, name):
                    if owner in (gate.CONFIRM_DIALOG, gate.APP + 'NativeConfirmationWindow;', gate.LEGACY_RANGE_SLOTS):
                        gate.check_dex((static | {owner: bad[owner]}).items(), gate.STATIC_SHIM_CAPTURE)
                    else:
                        gate.check_dex((good | {owner: bad[owner]}).items())


class ManifestBoundaryTest(unittest.TestCase):
    def test_explicit_variant_matches_actual_debuggable_flag(self):
        for variant, xml in (('release', manifest()), ('debug', manifest().replace(
                '<application>', '<application android:debuggable="true">'))):
            gate.check_apk_variant(xml, variant)
            for wrong in (None, 'release' if variant == 'debug' else 'debug'):
                with self.assertRaises(ValueError):
                    gate.check_apk_variant(xml, wrong)

    def test_normal_launcher(self):
        gate.check_manifest(manifest())

    def test_split_filter_disabled_alias_or_native_launcher(self):
        xml = manifest()
        for bad in (xml.replace('<category', '</intent-filter><intent-filter><category'),
                    xml.replace('exported="true"', 'enabled="false" android:exported="true"'),
                    xml.replace('activity', 'activity-alias'), manifest('android.app.NativeActivity')):
            with self.subTest(xml=bad), self.assertRaises(ValueError):
                gate.check_manifest(bad)


class PackageBoundaryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def apk(self, skip=None):
        apk = self.root / 'candidate.apk'
        with ZipFile(apk, 'w') as out:
            out.writestr('classes.dex', b'dex')
            for abi in gate.ABIS:
                for library in (gate.MOVE_LIB, gate.RENDERER_LIB, gate.SURFACE_LIB):
                    name = f'lib/{abi}/{library}'
                    if name != skip:
                        out.writestr(name, b'fixture')
        return apk

    def test_apk_inputs_are_retired_before_the_next_tool(self):
        import hashlib
        scratch = self.root / 'unpacked'
        scratch.mkdir()
        apk = self.apk()
        payload = bytes(range(256)) * 2049
        with ZipFile(apk, 'a') as archive:
            archive.writestr('classes2.dex', payload)
        with ZipFile(apk) as archive:
            for name in ('classes.dex', 'classes2.dex', 'lib/arm64-v8a/' + gate.MOVE_LIB):
                with gate.apk_input(archive, name, scratch, fingerprint=True) as (path, sha):
                    self.assertEqual(list(scratch.iterdir()), [path])
                    self.assertEqual(path.read_bytes(), archive.read(name))
                    self.assertEqual(sha, hashlib.sha256(archive.read(name)).hexdigest())
                self.assertEqual(list(scratch.iterdir()), [])
            with self.assertRaisesRegex(ValueError, 'tool failure'):
                with gate.apk_input(archive, 'classes2.dex', scratch):
                    raise ValueError('tool failure')
            self.assertEqual(list(scratch.iterdir()), [])
            prior = scratch / 'classes.dex'
            prior.write_bytes(b'already owned')
            with self.assertRaises(FileExistsError):
                with gate.apk_input(archive, 'classes.dex', scratch):
                    self.fail('unpacked over an existing member')
            self.assertEqual(prior.read_bytes(), b'already owned')

    def test_each_missing_library_in_each_abi(self):
        with patch.object(gate, 'run', return_value=manifest()), patch.object(gate, 'check_library'):
            for abi in gate.ABIS:
                for lib in (gate.RENDERER_LIB, gate.MOVE_LIB, gate.SURFACE_LIB):
                    missing = f'lib/{abi}/{lib}'
                    with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, missing):
                        gate.check_apk(self.apk(missing), 'apkanalyzer', 'dexdump', variant='release')

    def test_filename_and_strings_do_not_establish_elf_abi_or_exports(self):
        lib = self.root / 'libreverb_ui.so'
        lib.write_bytes(b'Java_app_smallthingz_reverb_NativeReverbWindow_nativeOpen')
        with self.assertRaisesRegex(ValueError, 'wrong ELF'):
            gate.check_library(lib, 'arm64-v8a', True)
        header = b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\xb7\x00'
        lib.write_bytes(header)
        with self.assertRaisesRegex(ValueError, 'wrong ELF'):
            gate.check_library(lib, 'x86_64', True)
        with patch.object(gate, 'run', return_value='FUNC GLOBAL DEFAULT UND fake'):
            with self.assertRaisesRegex(ValueError, 'missing JNI export'):
                gate.check_library(lib, 'arm64-v8a', True)

    def test_motion_jni_checks_real_clock_and_offset_widths(self):
        root = Path(__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java/app/smallthingz/nativecomponents/reverb'
        for cls, arg in [('CatalogScrollMotionJni', 'long durationMillis'),
                         ('OnboardingViewport', 'long offset')]:
            with self.subTest(cls=cls):
                owner = gate.SUPPLIER + cls + ';'
                self.assertIn(owner, gate.library_owners(gate.MOVE_LIB, 'current'))
                self.assertNotIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
                source = (root / (cls + '.java')).read_text()
                gate.check_supplier_source(source, owner)
                # JVM native linkage does not encode arg widths in a short JNI symbol.
                # The same ELF symbol list must not excuse a stale 32-bit declaration.
                bad = source.replace(arg, arg.replace('long', 'int'), 1)
                self.assertNotEqual(source, bad)
                with self.assertRaisesRegex(ValueError, 'incompatible Java native declarations'):
                    gate.check_supplier_source(bad, owner)

    def test_refresh_core_export_required_only_in_current(self):
        core = gate.library_owners(gate.MOVE_LIB, 'current')
        self.assertIn(gate.REFRESH, core)
        self.assertNotIn(gate.REFRESH, gate.library_owners(gate.RENDERER_LIB, 'current'))
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            self.assertNotIn(gate.REFRESH, gate.contract_tables(profile)[0])
        self.assertEqual(gate.CURRENT_EXPORTS[gate.REFRESH], {'draw': REFRESH_INK})
        for owner, descriptors in REFRESH_RENDERER.items():
            self.assertEqual(gate.CURRENT_EXPORTS[owner], descriptors)
            self.assertNotIn(owner, core)
            self.assertIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
            for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
                self.assertNotIn(owner, gate.contract_tables(profile)[0])
        missing = 'Java_app_smallthingz_nativecomponents_reverb_LibraryRefreshJni_draw'
        symbols = {'Java_' + owner[1:-1].replace('/', '_') + '_' + name
                   for owner in core for name in gate.CURRENT_EXPORTS[owner]}
        self.assertIn(missing, symbols)
        path = self.root / gate.MOVE_LIB
        path.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        table = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols - {missing})
        with self.assertRaisesRegex(ValueError, 'missing JNI export ' + missing):
            gate.check_library(path, 'x86_64', report=table)

    def test_home_range_exports_only_in_current_small_core(self):
        core = 'libreverb_file_move.so'
        exports, _ = gate.contract_tables('current')
        self.assertEqual(exports[HOME_RANGE], HOME_ABI)
        self.assertIn(HOME_RANGE, gate.library_owners(core, 'current'))
        for other in ('libreverb_ui.so', 'libsmallthingz_ui_jni.so'):
            self.assertNotIn(HOME_RANGE, gate.library_owners(other, 'current'))
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            with self.subTest(profile=profile):
                exported, managed = gate.contract_tables(profile)
                self.assertNotIn(HOME_RANGE, exported)
                self.assertNotIn(HOME_RANGE, managed)
                self.assertNotIn(HOME_RANGE, gate.library_owners(core, profile))
        symbols = {'Java_' + owner[1:-1].replace('/', '_') + '_' + name
                   for owner in gate.library_owners(core, 'current') for name in exports[owner]}
        path = self.root / core
        path.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        for name in HOME_ABI:
            missing = 'Java_app_smallthingz_nativecomponents_reverb_HomeRangeMath_' + name
            table = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols - {missing})
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing JNI export ' + missing):
                gate.check_library(path, 'x86_64', report=table)

    def test_selected_material_drawable_sources(self):
        root = Path(gate.__file__).resolve().parents[1]
        owner = gate.SUPPLIER_MATERIAL[1:-1]
        java = (root / gate.SUPPLIER_ROOT / 'java' / (owner + '.java')).read_text()
        rules = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
        rust = (root / gate.RENDERER_SRC / 'appearance.rs').read_text()
        gate.check_material_bindings(java, rules, rust)
        old = gate.MATERIAL[1:-1]
        for changed in (
            (java.replace('package ' + owner.rsplit('/', 1)[0].replace('/', '.'), 'package wrong'), rules, rust),
            (re.sub(r'\bstatic\s+void\s+release\b', 'void release', java), rules, rust),
            (re.sub(r'\bboolean\s+matches\b', 'int matches', java), rules, rust),
            (java, rules.replace(owner.replace('/', '.'), old.replace('/', '.')), rust),
            (java, rules.replace(owner.replace('/', '.'), 'absent.Drawable'), rust),
            (java, rules, rust.replace(owner, old)),
            (java, rules, rust.replace('"release"', '"unused"')),
        ):
            with self.assertRaisesRegex(ValueError, 'material|drawable'):
                gate.check_material_bindings(*changed)

    def test_range_view_mount_lookup(self):
        rust = (Path(gate.__file__).resolve().parents[1] / gate.RENDERER_SRC / 'library.rs').read_text()
        gate.check_range_mount_lookup(rust)
        old, new = gate.LEGACY_RANGE_SLOTS[1:-1], gate.RANGE_VIEW_SLOTS[1:-1]
        decoy = rust.replace('fn mount_range(', 'fn unused(')
        for change, wrong in (('owner', rust.replace(new, old)), ('name', rust.replace('"mount"', '"publish"')),
                              ('signature', rust.replace(RANGE_MOUNT_SIG, '()V')),
                              ('dispatch', rust.replace('call_static_method', 'call_method')),
                              ('outside', decoy + '\npub fn mount_range() {\n}')):
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, 'mount'):
                gate.check_range_mount_lookup(wrong)
        self.assertTrue({new, 'mount', RANGE_MOUNT_SIG} <= gate.lookup_literals())
        self.assertNotIn(old, gate.lookup_literals())
        for contract in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            with self.subTest(contract=contract):
                self.assertIn(old, gate.lookup_literals(contract))
                self.assertNotIn(new, gate.lookup_literals(contract))

    def test_each_renderer_export_must_be_defined_and_each_lookup_present(self):
        path = self.root / 'libreverb_ui.so'
        literals = gate.lookup_literals()
        symbols = {'Java_' + owner[1:-1].replace('/', '_') + '_' + name
                   for owner in gate.library_owners(gate.RENDERER_LIB, 'current') for name in gate.CURRENT_EXPORTS[owner]}
        rows = {name: 'FUNC GLOBAL DEFAULT 12 ' + name for name in symbols}
        table = '\n'.join(rows.values()) + '\n'
        for abi, (elf_class, machine) in gate.ABIS.items():
            header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
            path.write_bytes(header + b'\0'.join(s.encode() for s in literals) + b'\0')
            gate.check_library(path, abi, report=table)
            for symbol, row in rows.items():
                broken = table.replace(row + '\n', row.replace('DEFAULT 12', 'DEFAULT UND') + '\n')
                with self.subTest(abi=abi, symbol=symbol), self.assertRaisesRegex(ValueError, symbol):
                    gate.check_library(path, abi, report=broken)
            for literal in (gate.SUPPLIER_MATERIAL[1:-1], gate.RANGE_VIEW_SLOTS[1:-1], 'bindRecordingRow', 'clearance',
                            'maximumLabelHeight', '(Landroid/widget/FrameLayout;IZ)I',
                            'app/smallthingz/reverb/NativeSettingsSelectorSlots',
                            '(Landroid/widget/FrameLayout;Ljava/lang/String;IZ)[I'):
                path.write_bytes(header + b'\0'.join(s.encode() for s in literals - {literal}) + b'\0')
                with self.subTest(abi=abi, literal=literal), self.assertRaisesRegex(ValueError, re.escape(literal)):
                    gate.check_library(path, abi, report=table)

            path.write_bytes(header + b'\0'.join(s.encode() for s in literals | {gate.MATERIAL[1:-1]}) + b'\0')
            with self.subTest(abi=abi), self.assertRaisesRegex(ValueError, 'obsolete ReverbMaterialBinding'):
                gate.check_library(path, abi, report=table)

            # Correct lookup strings must not mask a retained consumer-owner lookup.
            path.write_bytes(header + b'\0'.join(s.encode() for s in literals | {gate.LEGACY_RANGE_SLOTS[1:-1]}) + b'\0')
            with self.subTest(abi=abi), self.assertRaisesRegex(ValueError, 'NativeLibraryRangeSlots'):
                gate.check_library(path, abi, report=table)

    def test_rename_measurement_is_a_successor_managed_lookup(self):
        literals = {'app/smallthingz/nativecomponents/reverb/NativeLibraryRenameField', 'measureParts',
                    '(Landroid/widget/FrameLayout;I)J'}
        self.assertTrue(literals <= gate.lookup_literals())
        self.assertNotIn(gate.SUPPLIER_RENAME, gate.library_owners(gate.RENDERER_LIB, 'current'))
        self.assertNotIn(gate.RENAME_FIELD[1:-1], gate.lookup_literals())
        for profile in (gate.RENAME_CAPTURE, gate.INCIDENT_CAPTURE):
            self.assertIn(gate.RENAME_FIELD[1:-1], gate.lookup_literals(profile))
            self.assertNotIn(gate.SUPPLIER_RENAME[1:-1], gate.lookup_literals(profile))
        for profile in (gate.MENU_CAPTURE, gate.LINKED_SHIM_CAPTURE, gate.STATIC_SHIM_CAPTURE, gate.CAPTURE):
            self.assertNotIn('measureParts', gate.lookup_literals(profile))
            self.assertNotIn(gate.RENAME_FIELD, gate.contract_tables(profile)[1])

    def test_rename_renderer_owner_literal(self):
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = ('Java_' + owner[1:-1].replace('/', '_') + '_' + name
                   for owner in gate.library_owners(gate.RENDERER_LIB, 'current') for name in gate.CURRENT_EXPORTS[owner])
        report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + symbol for symbol in symbols)
        path = self.root / gate.RENDERER_LIB
        current = gate.lookup_literals()
        for literals, error in ((current, None),
                                (current - {gate.SUPPLIER_RENAME[1:-1]}, 'missing JNI lookup'),
                                (current | {gate.RENAME_FIELD[1:-1]}, 'obsolete app rename field')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in literals) + b'\0')
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)

    def test_current_rename_origin_route_and_retirement(self):
        root = Path(gate.__file__).resolve().parents[1]
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in inputs if p.name == 'NativeReverbWindow.kt')
        field, = (p for p in inputs if p.name == 'NativeLibraryRenameField.kt')
        catalog, renderer = ((root / gate.RENDERER_SRC / (name + '.rs')).read_text() for name in ('catalog', 'window'))
        gate.check_rename_sources(inputs, root, window, renderer, catalog)
        for wrong in (inputs - {field}, inputs | {window.with_name(field.name)}):
            with self.assertRaisesRegex(ValueError, 'selected NativeLibraryRenameField'):
                gate.check_rename_sources(wrong, root, window, renderer, catalog)
        with self.assertRaisesRegex(ValueError, 'live catalog rename measurement'):
            gate.check_rename_sources(inputs, root, window, renderer.replace(gate.SUPPLIER_RENAME[1:-1], gate.RENAME_FIELD[1:-1]), catalog)
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for flags in ('PUBLIC', 'PUBLIC STATIC NATIVE', 'PRIVATE STATIC'):
            bad = good[gate.SUPPLIER_RENAME].replace('PUBLIC STATIC', flags)
            with self.subTest(flags=flags), self.assertRaisesRegex(ValueError, 'measureParts'):
                gate.check_dex((good | {gate.SUPPLIER_RENAME: bad}).items())
        with self.assertRaisesRegex(ValueError, 'obsolete app rename field'):
            gate.check_dex((good | {gate.RENAME_FIELD: ''}).items())
        stale = dex_class('Lother/Caller;', call(gate.RENAME_FIELD, 'measureParts', '(Landroid/widget/FrameLayout;I)J'))
        with self.assertRaisesRegex(ValueError, 'obsolete app rename invocation'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(stale))))

    def test_control_rust_receivers_and_signatures(self):
        src = Path(gate.__file__).resolve().parents[1] / 'app/src'
        for owner, filename, replacements in (
            (gate.MIGRATED[gate.CLEARANCE_DIAL], 'clearance_dial.rs', [('JClass', 'JObject'), ('JFloatArray', 'JIntArray')]),
            (gate.MIGRATED[gate.COMPRESSION_SLIDER], 'compression_slider.rs', [('JClass', 'JObject'), ('JByteBuffer', 'JByteArray')]),
            (gate.RENDERER, 'lib.rs', [('JClass', 'JObject'), ('compression_height_px: jint', 'compression_height_px: jlong'), ('loader: JClassLoader', 'loader: JObject')]),
        ):
            rust = (src.parents[1] / gate.RENDERER_SRC / filename).read_text()
            signature = gate.CURRENT_EXPORTS[owner]
            gate.check_rust_signatures(rust, owner, signature)
            for old, new in replacements:
                wrong = rust.replace(old, new)
                self.assertNotEqual(wrong, rust)
                with self.subTest(owner=owner, change=new), self.assertRaisesRegex(ValueError, 'Rust'):
                    gate.check_rust_signatures(wrong, owner, signature)
        for contract in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exports, _ = gate.contract_tables(contract)
            self.assertTrue(gate.CONTROL_SOURCES.keys().isdisjoint(exports))
            self.assertNotEqual(exports[gate.WINDOW]['nativePresent'], gate.WINDOW_METHODS['nativePresent'])

    def test_measured_blob_profile_and_live_calls(self):
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            self.assertNotIn('baseRadius', gate.contract_tables(profile)[0][gate.BLOB])
        good = dict(fixture_blocks(listener()))
        stale = dex_class('Lother/RetiredBlob;', call(gate.BLOB, '<init>', '(Landroid/content/Context;)V'))
        with self.assertRaisesRegex(ValueError, 'obsolete app measured blob invocation'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(stale))))
        for name in ('shape', 'baseRadius'):
            caller = 'Lfixture/BlobCalls;'
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing measured blob JNI invocation'):
                gate.check_dex((good | {caller: good[caller].replace('.' + name + ':', '.unused:')}).items())

    def test_current_switch_port(self):
        root = Path(gate.__file__).resolve().parents[1]
        factory = (root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ReverbSwitchPorts.java').read_text()
        gate.check_switch_factory(factory)
        for wrong in (factory.replace('R.string.state_on', 'R.string.state_off'),
                      factory.replace('return PORT;', 'return null;')):
            with self.assertRaisesRegex(ValueError, 'switch resource factory'):
                gate.check_switch_factory(wrong)
        self.assertNotIn('openWithTypography', gate.CURRENT_METHODS)
        self.assertNotIn(gate.SWITCH, gate.CURRENT_MANAGED)
        batched = ('advance', 'bindActive')
        self.assertTrue(set(batched) <= gate.CURRENT_EXPORTS[gate.MIGRATED[gate.SWITCH]].keys())
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exports, managed = gate.contract_tables(profile)
            self.assertNotIn(gate.SWITCH_PORT, managed)
            self.assertTrue(set(batched).isdisjoint(exports.get(gate.SWITCH, {})))
        good = dict(fixture_blocks(listener()))
        for name, descriptor in (('bind', gate.MANAGED[gate.SWITCH]['bind']), ('thumbLeft', '(IDZ)I')):
            stale = call(gate.SWITCH, name, descriptor).replace('invoke-direct', 'invoke-static')
            decoy = dex_class('Lother/OldSwitchCaller;', stale)
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'obsolete app switch invocation.*' + name):
                gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(decoy))))
        port = good[gate.SWITCH_PORT].replace("'bind'", "'retired'")
        with self.assertRaisesRegex(ValueError, 'bind'):
            gate.check_dex((good | {gate.SWITCH_PORT: port}).items())

    def test_current_renderer_open_port(self):
        root = Path(gate.__file__).resolve().parents[1]
        window = (root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt').read_text()
        gate.check_window_owner(window)
        for wrong in (window.replace('activity.classLoader, reverbWindowBindings', 'activity.classLoader, null', 1),
                      window.replace('RendererBridge.openConfigured', 'RendererBridge.openWithSwitchBinding', 1),
                      window + '\n' + next(line for line in window.splitlines() if 'RendererBridge.openConfigured' in line)):
            with self.assertRaisesRegex(ValueError, 'renderer opens'):
                gate.check_window_owner(wrong)
        self.assertNotIn('nativeOpen', gate.CURRENT_METHODS)
        for profile in gate.CAPTURE_IDENTITIES:
            exports, _ = gate.contract_tables(profile)
            self.assertEqual(exports[gate.WINDOW]['nativeOpen'], gate.WINDOW_METHODS['nativeOpen'])
            self.assertNotIn(gate.RENDERER, exports)
        good = dict(fixture_blocks(listener()))
        wrong = good[gate.TEXT_PORT].replace('.resolve:', '.unused:')
        with self.assertRaisesRegex(ValueError, 'TextViewTypography.resolve'):
            gate.check_dex((good | {gate.TEXT_PORT: wrong}).items())

    def test_rust_typography_parameters_and_receivers_match_the_java_descriptors(self):
        root = Path(gate.__file__).resolve().parents[1] / gate.RENDERER_SRC
        core = (root / 'appearance.rs').read_text() + '\n' + (root / 'typography.rs').read_text()
        owner = gate.MIGRATED[gate.TYPOGRAPHY]
        expected = gate.CURRENT_EXPORTS[owner]
        gate.check_rust_signatures(core, owner, expected)
        for old, new in (("kind: JString<'a>", "kind: JObject<'a>"),
                         ("out: JIntArray<'a>", "out: JFloatArray<'a>"),
                         ("_: JClass<'a>, token:", "_: JObject<'a>, token:"),
                         ('inverse: bool,', 'inverse: f32,')):
            with self.subTest(change=new):
                self.assertIn(old, core)
                with self.assertRaisesRegex(ValueError, 'Rust'):
                    gate.check_rust_signatures(core.replace(old, new), owner, expected)

    def test_display_range_current_only(self):
        root = Path(gate.__file__).resolve().parents[1]
        owner = gate.MIGRATED[gate.RANGE]
        self.assertIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
        self.assertNotIn(owner, gate.library_owners(gate.MOVE_LIB, 'current'))
        for contract in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exports, _ = gate.contract_tables(contract)
            self.assertNotIn(owner, exports)
            self.assertTrue(gate.DISPLAY_BINDINGS.keys().isdisjoint(exports.get(gate.RANGE, {})))
        lib = self.root / gate.RENDERER_LIB
        lib.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        symbols = {'Java_' + cls[1:-1].replace('/', '_') + '_' + name
                   for cls in gate.library_owners(lib.name, 'current') for name in gate.CURRENT_EXPORTS[cls]}
        for method in gate.DISPLAY_BINDINGS:
            missing = 'Java_app_smallthingz_nativecomponents_reverb_RangeLayers_' + method
            with self.assertRaisesRegex(ValueError, 'missing JNI export ' + missing):
                gate.check_library(lib, 'x86_64', report='\n'.join('FUNC GLOBAL DEFAULT 1 ' + n for n in symbols - {missing}))
        rust = (root / gate.RENDERER_SRC / 'range.rs').read_text()
        for old, new in [('displayActive(', 'obsolete('), ('active: jboolean, now: jlong', 'active: jint, now: jlong')]:
            with self.assertRaisesRegex(ValueError, 'Rust signatures'):
                gate.check_rust_signatures(rust.replace(old, new), owner, gate.DISPLAY_BINDINGS, 'bindDisplay|displayActive')
        src = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        view, library, home = [(src / (name + '.kt')).read_text() for name in
                              ('NativeLibraryRangeView', 'NativeLibraryRange', 'NativeHomeRangeContent')]
        gate.check_display_sources(view, library, home)
        for changed in ((view.replace('if (libraryDisplayBound)', 'if (true)'), library, home),
                        (view, library.replace('view.bindLibrary(', 'view.bind('), home),
                        (view, library, home.replace('view.bind(', 'view.bindLibrary(')),
                        (view.replace('super.onDraw(canvas)', 'super.onDraw(canvas); layers.bindDisplay(handle)'), library, home)):
            with self.assertRaises(ValueError):
                gate.check_display_sources(*changed)

    def test_readout_refresh_edges(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in paths if p.name == 'NativeReverbWindow.kt')
        owner, = (p for p in paths if p.name == 'LibraryTimeReadout.kt')
        facade = (window.parent / 'nativeui/ReverbAndroidTypography.java').read_text()
        gate.check_readout_factory(facade)
        for wrong in (facade.replace('R.dimen.native_editor_cursor_width', 'R.integer.native_editor_selection_alpha'),
                      facade + 'public static void refreshPlayerTimestamp(TextView v) {}'):
            with self.assertRaises(ValueError):
                gate.check_readout_factory(wrong)
        gate.check_readout_sources(paths, root, window)
        for wrong in (paths - {owner}, paths | {window.with_name(owner.name)}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                gate.check_readout_sources(wrong, root, window)
        read = Path.read_text
        for path, edge, diagnostic in (
                (window.with_name('NativeLibraryRange.kt'), 'ReverbAndroidTypography.port()', 'mounted readout'),
                (window.with_name('NativeLibraryRange.kt'), 'R.string.trim_end_accessibility', 'linked resources'),
                (window.with_name('NativeLibraryTimeReadout.kt'), 'it.bind(contentHost', 'bind/update'),
                (window.with_name('NativeLibraryTimeReadout.kt'), 'detail.firstReadoutMillis, detail.lastReadoutMillis', 'bind/update'),
                (window, 'readoutOwner = bindTimeReadout', 'mounted readout'),
                (owner, 'first.write(this, trim, preparing)', 'label owner'),
                (owner, '!TextUtils.equals(target.text, text)', 'Label.write'),
                (owner, 'target.text = text', 'Label.write'),
                (owner, 'refreshPlayerTimestamp(target)', 'Label.write')):
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    gate.check_readout_sources(paths, root, window)

    def test_settings_editor_mount_and_profile(self):
        root = Path(gate.__file__).resolve().parents[1]
        renderer = (root / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_editor_mount(renderer)
        for old, new in [('jni_str!("bindSettingsEditor")', 'jni_str!("bindEditor")'),
                         ('(Landroid/widget/EditText;I)V', '(Landroid/widget/TextView;I)V'),
                         ('if self.page.route == "settings"', 'if true')]:
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'settings editor binding'):
                gate.check_editor_mount(renderer.replace(old, new))
        historical = gate.contract_tables(gate.INCIDENT_CAPTURE)[1]
        self.assertEqual(historical[gate.SETTINGS_APPEARANCE], {'bindEditor': '(Landroid/widget/EditText;I)V'})
        self.assertNotIn(gate.SETTINGS_APPEARANCE, gate.CURRENT_MANAGED)
        self.assertNotIn(gate.SETTINGS_APPEARANCE[1:-1], gate.lookup_literals())
        good = dict(fixture_blocks(listener()))
        stale = dex_class('Lother/Caller;', call(gate.SETTINGS_APPEARANCE, 'bindEditor',
                          '(Landroid/widget/EditText;I)V').replace('invoke-direct', 'invoke-static'))
        with self.assertRaisesRegex(ValueError, 'obsolete app settings editor invocation'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(stale))))

    def test_timestamp_lookup_and_nullable_result(self):
        root = Path(gate.__file__).resolve().parents[1]
        renderer = (root / gate.RENDERER_SRC / 'window.rs').read_text()
        for old, new in (('self.typography.as_obj()', 'self.callbacks.owner.as_obj()'), ('measureTimestamp', 'measure'),
                         (gate.CURRENT_MANAGED[gate.TEXT_PORT]['measureTimestamp'], '()J')):
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'measureTimestamp'):
                gate.check_port_lookup(renderer.replace(old, new), 'self.typography.as_obj()', 'measureTimestamp')
        java = root / gate.SUPPLIER_ROOT / 'java'
        time = (java / (gate.PLAYER_TIME[1:-1] + '.java')).read_text()
        with self.assertRaisesRegex(ValueError, 'parseNativeLibraryTimeInput'):
            gate.check_supplier_source(time.replace('Integer parse', 'int parse'), gate.PLAYER_TIME)
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exported, managed = gate.contract_tables(profile)
            self.assertTrue({gate.PLAYER_TIME, gate.TIMESTAMP, gate.TRIM_GEOMETRY}.isdisjoint(exported))
            self.assertNotIn(gate.BINDER, managed)
            self.assertNotIn('measureTimestamp', managed.get(gate.TYPOGRAPHY, {}))

    def test_settings_static_lookups_in_successor_only(self):
        renderer = (Path(gate.__file__).resolve().parents[1] / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_static_lookups(renderer)
        for owner, other in ((gate.SETTINGS_SELECTORS, gate.SETTINGS_STORAGE),):
            for name, sig in gate.MANAGED[owner].items():
                self.assertTrue({owner[1:-1], name, sig} <= gate.lookup_literals())
                for old, new in ((owner[1:-1], other[1:-1]), ('call_static_method', 'call_method'), (sig, '()I')):
                    with self.subTest(owner=owner, method=name, change=new), self.assertRaisesRegex(ValueError, 'missing Rust static lookup'):
                        gate.check_static_lookups(renderer.replace(old, new))
            self.assertNotIn(owner, gate.EXPORTED)
            for contract in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
                self.assertNotIn(owner, gate.contract_tables(contract)[1])
                self.assertNotIn(owner[1:-1], gate.lookup_literals(contract))

    def test_capture_control_packet_order_and_bound(self):
        src = Path(gate.__file__).resolve().parents[1] / 'app/src'
        managed = src / 'nativeAndroid/java/app/smallthingz/reverb'
        style = (managed / 'NativeCaptureControlStyle.kt').read_text()
        window = (managed / 'NativeReverbWindow.kt').read_text()
        rust = (src.parents[1] / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_capture_packet(style, window, rust)
        for changed, native in ((style.replace('actionSizeDp, one, loop)', 'actionSizeDp, loop, one)'), rust),
                                (style, rust.replace('[0; 11]', '[0; 12]'))):
            with self.assertRaisesRegex(ValueError, 'capture control packet'):
                gate.check_capture_packet(changed, window, native)
        self.assertNotIn('captureControlInputs', gate.CURRENT_EXPORTS[gate.RENDERER])
        self.assertIn('captureControlInputs', gate.lookup_literals())
        self.assertNotIn('captureControlInputs', gate.lookup_literals(gate.RENAME_CAPTURE))

    def test_incident_heights_use_managed_window_receiver(self):
        name = 'incidentDetailHeights'
        window = '@Keep private fun incidentDetailHeights(): IntArray = detailHeights'
        rust = 'env.call_method(self.callbacks.owner.as_obj(), jni_str!("incidentDetailHeights"), jni_sig!("()[I"), &[])'
        gate.check_incident_lookup(window, rust)
        for broken in (rust.replace('.owner.', '.dialog.'), rust.replace('()[I', '()[J')):
            with self.assertRaisesRegex(ValueError, name):
                gate.check_incident_lookup(window, broken)
        self.assertIn(name, gate.lookup_literals())
        self.assertNotIn(name, gate.CURRENT_EXPORTS[gate.RENDERER])
        self.assertNotIn(name, gate.lookup_literals(gate.RENAME_CAPTURE))

    def test_range_frame_export_cannot_be_substituted_between_contracts(self):
        path = self.root / gate.RENDERER_LIB
        for contract, expected, stale in [('current', 'needsFrameAfterDraw', 'advancing'),
                                          (gate.CAPTURE, 'advancing', 'needsFrameAfterDraw')]:
            exported, _ = gate.contract_tables(contract)
            owners = gate.library_owners(path.name, contract)
            symbols = {'Java_' + owner[1:-1].replace('/', '_') + '_' + name
                       for owner in owners for name in exported[owner]}
            prefix = 'Java_' + (gate.MIGRATED[gate.RANGE] if contract == 'current' else gate.RANGE)[1:-1].replace('/', '_') + '_'
            symbols.remove(prefix + expected)
            symbols.add(prefix + stale)
            table = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols)
            for abi, (elf_class, machine) in gate.ABIS.items():
                path.write_bytes(b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little'))
                with self.subTest(contract=contract, abi=abi), patch.object(gate, 'run', return_value=table), \
                        self.assertRaisesRegex(ValueError, prefix + expected):
                    gate.check_library(path, abi, contract=contract)

    def test_dropdown_export_and_action_key_lookups_are_successor_only(self):
        current_exports, _ = gate.contract_tables('current')
        capture_exports, _ = gate.contract_tables(gate.CAPTURE)
        self.assertNotIn('bindActionKeys', current_exports[gate.RENDERER])
        self.assertEqual(current_exports[gate.MIGRATED[gate.DROPDOWN]], {'mountedRows': '(IFII)J'})
        self.assertNotIn(gate.DROPDOWN, capture_exports)
        self.assertNotIn('bindActionKeys', gate.lookup_literals(gate.CAPTURE))
        lookup = {'bindActionKeys', '(Landroid/view/View;Ljava/lang/String;)V'}
        literals = gate.lookup_literals()
        self.assertTrue(lookup <= literals)
        path = self.root / 'libreverb_ui.so'
        symbols = {'Java_' + owner[1:-1].replace('/', '_') + '_' + name
                   for owner in gate.library_owners(gate.RENDERER_LIB, 'current') for name in current_exports[owner]}
        dropdown = 'Java_app_smallthingz_nativecomponents_reverb_SettingsDropdownBridge_mountedRows'
        self.assertIn(dropdown, symbols)
        self.assertNotIn('Java_app_smallthingz_reverb_NativeReverbWindow_bindActionKeys', symbols)
        for abi, (elf_class, machine) in gate.ABIS.items():
            header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
            path.write_bytes(header + b'\0'.join(s.encode() for s in literals) + b'\0')
            table = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols - {dropdown})
            with self.subTest(abi=abi), patch.object(gate, 'run', return_value=table), self.assertRaisesRegex(ValueError, dropdown):
                gate.check_library(path, abi, True)
            table = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols)
            with patch.object(gate, 'run', return_value=table):
                for missing in lookup:
                    path.write_bytes(header + b'\0'.join(s.encode() for s in literals - {missing}) + b'\0')
                    with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, re.escape(missing)):
                        gate.check_library(path, abi, True)

    def test_material_exports_belong_to_the_named_shim_in_every_abi(self):
        path = self.root / 'libsmallthingz_ui_jni.so'
        symbols = {'Java_org_smallthingz_ui_NativeSurfaceMaterial_' + name
                   for name in ('colorNative', 'grainNative', 'pageInk')}
        self.assertNotIn(gate.SURFACE, gate.contract_tables(gate.CAPTURE)[0])
        for abi, (elf_class, machine) in gate.ABIS.items():
            path.write_bytes(b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little'))
            for missing in (None, *sorted(symbols)):
                defined = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + name for name in symbols if name != missing)
                with self.subTest(abi=abi, missing=missing), patch.object(gate, 'run', return_value=defined):
                    if missing is None:
                        gate.check_library(path, abi)
                    else:
                        with self.assertRaisesRegex(ValueError, missing):
                            gate.check_library(path, abi)
            defined = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols | {'Java_foreign_Extra_method'})
            with patch.object(gate, 'run', return_value=defined), self.assertRaisesRegex(ValueError, 'unexpected material JNI'):
                gate.check_library(path, abi)
            references = self.root / 'stripped'
            reference = references / abi / path.name
            reference.parent.mkdir(parents=True)
            reference.write_bytes(path.read_bytes())
            gate.check_reference(path, references, abi)
            reference.write_bytes(reference.read_bytes() + b'different link output')
            with self.assertRaisesRegex(ValueError, 'differs from the trusted native build'):
                gate.check_reference(path, references, abi)

    def test_apk_checks_material_bytes_against_the_paired_abi(self):
        references = self.root / 'paired'
        for abi in gate.ABIS:
            folder = references / abi
            folder.mkdir(parents=True)
            for library in (gate.RENDERER_LIB, gate.MOVE_LIB, gate.SURFACE_LIB):
                (folder / library).write_bytes(b'fixture')
        apk = self.apk()
        for abi in gate.ABIS:
            material = references / abi / gate.SURFACE_LIB
            material.write_bytes(b'other ABI or revision')
            with self.subTest(abi=abi), patch.object(gate, 'run', return_value=manifest()), \
                    patch.object(gate, 'check_library'), self.assertRaisesRegex(ValueError, abi + '/' + gate.SURFACE_LIB):
                gate.check_apk(apk, 'apkanalyzer', 'dexdump', references, variant='release')
            material.write_bytes(b'fixture')

    def test_substituted_renderer_with_matching_symbols(self):
        abi = 'arm64-v8a'
        directory = self.root / abi
        directory.mkdir()
        reference = directory / 'libreverb_ui.so'
        reference.write_bytes(b'trusted code')
        candidate = self.root / reference.name
        candidate.write_bytes(reference.read_bytes())
        gate.check_reference(candidate, self.root, abi)
        candidate.write_bytes(b'stubbed code')
        with self.assertRaisesRegex(ValueError, 'differs from the trusted native build'):
            gate.check_reference(candidate, self.root, abi)

    def test_measured_blob_selected_origins(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        inputs = {Path(p) for p in json.loads(receipt.read_text())['inputFiles']}
        window, = (p for p in inputs if p.name == 'NativeReverbWindow.kt')
        root = Path(gate.__file__).resolve().parents[1]
        gate.check_blob_sources(inputs, root, window)
        for name in ('NativeMeasuredBlob.kt', 'NativeBlobBinding.kt'):
            selected, = (p for p in inputs if p.name == name)
            for wrong in (inputs - {selected}, inputs | {window.parent / 'nativeui' / name}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                    gate.check_blob_sources(wrong, root, window)

    def test_selected_waveform_input_route(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in paths if p.name == 'NativeReverbWindow.kt')
        leaf, = (p for p in paths if p.name == 'NativeLibraryWaveformInput.kt')
        check = lambda selected: gate.check_waveform_input_sources(selected, root, window)
        check(paths)
        old = window.with_name(leaf.name)
        for wrong in (paths - {leaf}, paths - {leaf} | {old}, paths | {old}, paths - {window.with_name('NativeLibraryRangeView.kt')}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed selected'):
                check(wrong)
        read = Path.read_text
        for path, edge, diagnostic in ((window, 'wave.trimCardInsetPx =', 'placed card inset'),
                (window.with_name('NativeLibraryRangeView.kt'), 'return it.touch(event)', 'mounted waveform input'),
                (window.with_name('NativeLibraryRangeView.kt'), 'it.cancel(); return', 'mounted waveform input'),
                (window.with_name('NativeLibraryRangeView.kt'), 'waveformInput?.detachHalo()', 'mounted waveform input'),
                (leaf, 'return view.dispatchTouchEvent(local)', 'supplier input halo')):
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, '') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    check(paths)

    def test_selected_waveform_motion_origin(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        view, = (p for p in paths if p.name == 'NativeLibraryRangeView.kt')
        motion, = (p for p in paths if p.name == 'NativeLibraryWaveformMotion.kt')
        gate.check_waveform_motion_sources(paths, root, view)
        old = view.with_name(motion.name)
        for wrong in (paths - {view}, paths - {motion}, paths - {motion} | {old}, paths | {old}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed selected'):
                gate.check_waveform_motion_sources(wrong, root, view)

    def test_selected_home_input_origins(self):
        root = Path(gate.__file__).resolve().parents[1]
        self.receipts()
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in paths if p.name == 'NativeReverbWindow.kt')
        gate.check_home_input_sources(paths, root, window)
        for name in ('NativeHomeRangeInput.kt', 'NativeLibraryRangeView.kt', 'NativeHomeRangeContent.kt'):
            selected, = (p for p in paths if p.name == name)
            stale = window.with_name(name) if name == 'NativeHomeRangeInput.kt' else self.root / name
            for wrong in (paths - {selected}, paths - {selected} | {stale}, paths | {stale}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing or shadowed selected ' + name):
                    gate.check_home_input_sources(wrong, root, window)

    def receipts(self):
        owner = self.root / 'NewRunnerBasedControl.kt'
        owner.write_text('package app.smallthingz.reverb\n// smallthingz.ui.Legacy')
        jar = self.root / 'official.jar'
        with ZipFile(jar, 'w') as archive:
            archive.writestr('io/smallthingz/nativeui/RustActionListener.class', b'fixture')
        directory = Path(gate.__file__).resolve().parents[1] / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        controls = [str(directory / kt) for kt, _ in gate.CONTROL_SOURCES.values()]
        controls.extend(str(directory / kt) for kt in ('ReverbWindowBootstrap.kt', 'NativeBlobBinding.kt'))
        dial = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        controls.extend(str(dial / kt) for kt in ('LibraryTimeReadout.kt', 'NativeLibraryWaveformInput.kt', 'NativeLibraryWaveformMotion.kt', 'NativeHomeRangeInput.kt', 'ClearanceDial.kt', 'ClearanceDialResources.kt', 'NativeMeasuredBlob.kt', 'NativeLibraryRenameField.kt', 'NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt'))
        controls.extend(str(directory / n) for n in ('NativeHomeDurationBounds.kt', 'NativeHomeScreen.kt',
                                                    'NativeSettingsDurationSlots.kt', 'NativeSettingsDurationWheel.kt'))
        settings = [str(directory / name) for name in ('NativeReverbWindow.kt', 'NativeHomeRangeFooter.kt', 'NativeLibraryToolbarGlyph.kt', 'NativeCaptureControlStyle.kt', 'NativeLibraryRefreshViewport.kt',
                                                       'NativeSettingsSelectorSlots.kt', 'NativeLibraryScreen.kt',
                                                       'NativeLibraryWindow.kt', 'NativeLibraryWindowHost.kt', 'NativeLibraryTimeReadout.kt',
                                                       'NativeLibraryRangeView.kt', 'NativeLibraryRange.kt', 'NativeHomeRangeContent.kt')]
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        panel = str(java.parent / 'panel/java' / (gate.SUPPLIER[1:] + 'NativeAnchoredMenuPanel.java'))
        modal = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'NativeConfirmationWindow.kt'))
        settings.extend(str(directory / name) for name in ('NativeScreen.kt', 'NativeConfirmationSheet.kt'))
        access = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'AndroidAccessSettings.kt'))
        face = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'CompressionSliderFace.kt'))
        parcel = java.parent / 'legacy-parcel'
        readers = [str(parcel / 'java/androidx/compose/runtime' / name) for name in
                   ('ParcelableSnapshotMutableState.java', 'ParcelableSnapshotMutableIntState.java')]
        unwrap = str(parcel / 'kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt')
        for suffix, paths in [('Kotlin', [str(owner), str(directory / 'NativeAnchoredMenu.kt'), *controls, *settings, *readers, unwrap, panel, access, face, modal]),
                              ('JavaWithJavac', [str(directory / 'nativeui/ReverbAndroidTypography.java'), str(directory / 'ReverbSwitchPorts.java'),
                                                *map(str, java.rglob('*.java')), *readers, panel])]:
            task = 'compileRelease' + suffix
            (self.root / f'executed-{task}.json').write_text(json.dumps(
                {'task': ':app:' + task, 'inputFiles': paths}))
        for scope in ('CompileClasspath', 'RuntimeClasspath'):
            (self.root / f'release{scope}.json').write_text(json.dumps(
                [{'component': 'native-ui Android bridge', 'file': str(jar)}]))
        return owner

    def test_qualification_runner_cli_accepts_selected_sources_and_resolved_bridge(self):
        self.receipts()
        (self.root / 'Excluded.kt').write_text('package smallthingz.ui.legacy')
        subprocess.run([sys.executable, gate.__file__, '--source-only', '--variant', 'release', '--receipts', self.root], check=True)

    def test_current_access_settings_never_uses_the_oracle_or_retired_helpers(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        data = json.loads(receipt.read_text())
        inputs = data['inputFiles']
        access, = [p for p in inputs if Path(p).name == 'AndroidAccessSettings.kt']
        for wrong in ([p for p in inputs if p != access],
                      inputs + [str(self.root / 'AllFilesAccess.kt')],
                      inputs + [str(self.root / 'ReleasedAccessSettingsLink.kt')]):
            receipt.write_text(json.dumps(data | {'inputFiles': wrong}))
            with self.assertRaisesRegex(ValueError, 'missing or shadowed Android access settings input'):
                gate.check_sources(self.root)

    def test_current_menu_panel_requires_its_supplier_source_in_both_compilers(self):
        self.receipts()
        for suffix in ('Kotlin', 'JavaWithJavac'):
            receipt = self.root / f'executed-compileRelease{suffix}.json'
            original = receipt.read_text()
            data = json.loads(original)
            inputs = data['inputFiles']
            panel, = [p for p in inputs if Path(p).name == 'NativeAnchoredMenuPanel.java']
            for wrong in ([p for p in inputs if p != panel], inputs + [str(self.root / Path(panel).name)]):
                receipt.write_text(json.dumps(data | {'inputFiles': wrong}))
                with self.assertRaisesRegex(ValueError, 'missing or shadowed supplier menu panel'):
                    gate.check_sources(self.root)
            receipt.write_text(original)

    def test_current_parcel_task_inputs_each_required_even_with_complete_configured_receipt(self):
        self.receipts()
        gate.check_sources(self.root)  # unmodified fixture: both executed receipts, real source files
        java_names = ('ParcelableSnapshotMutableState.java', 'ParcelableSnapshotMutableIntState.java')
        for suffix, names in (('Kotlin', (*java_names, 'LegacyReleasedStateValue.kt')),
                              ('JavaWithJavac', java_names)):
            task = 'compileRelease' + suffix
            receipt = self.root / f'executed-{task}.json'
            original = receipt.read_text()
            data = json.loads(original)
            (self.root / f'configured-{task}.json').write_text(original)
            for name in names:
                selected = [p for p in data['inputFiles'] if Path(p).name == name]
                self.assertEqual(1, len(selected))
                self.assertTrue(Path(selected[0]).is_file())
                receipt.write_text(json.dumps(data | {'inputFiles': [p for p in data['inputFiles'] if p != selected[0]]}))
                with self.subTest(suffix=suffix, missing=name), self.assertRaisesRegex(ValueError, 'missing or shadowed supplier legacy parcel'):
                    gate.check_sources(self.root)
            receipt.unlink()
            with self.subTest(missing=task), self.assertRaisesRegex(ValueError, 'missing executed compiler receipt for ' + task):
                gate.check_sources(self.root)
            receipt.write_text(original)

    def test_historical_contract_keeps_configured_fallback_without_relocated_inputs(self):
        owner = self.receipts()
        for suffix in ('Kotlin', 'JavaWithJavac'):
            task = 'compileRelease' + suffix
            receipt = self.root / f'executed-{task}.json'
            data = json.loads(receipt.read_text())
            inputs = [str(owner)] if suffix == 'Kotlin' else [p for p in data['inputFiles'] if '/legacy-parcel/' not in p]
            (self.root / f'configured-{task}.json').write_text(json.dumps(data | {'inputFiles': inputs}))
            receipt.unlink()
        gate.check_sources(self.root, contract=gate.INCIDENT_CAPTURE)
        with self.assertRaisesRegex(ValueError, 'missing executed compiler receipt'):
            gate.check_sources(self.root)

    def test_current_confirmation_footer(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        inputs = {Path(path) for path in json.loads(receipt.read_text())['inputFiles']}
        window, = (p for p in inputs if p.name == 'NativeReverbWindow.kt')
        modal, = (p for p in inputs if p.name == 'NativeConfirmationWindow.kt')
        root = Path(gate.__file__).resolve().parents[1]
        gate.check_confirmation_sources(inputs, root, window)
        for wrong in (inputs - {modal}, inputs | {window.with_name(modal.name)}):
            with self.assertRaisesRegex(ValueError, 'modal inputs'):
                gate.check_confirmation_sources(wrong, root, window)
        original = modal.read_text()
        for old, new in (('DialogFeedbackJni.addAction(window, resources.actionsId', 'DialogFeedbackJni.addAction(window, resources.titleId'),
                         ('DialogFeedbackJni.layoutActions(window, resources.actionsId', 'other.layoutActions(window, resources.actionsId')):
            def read(path):
                return original.replace(old, new) if path == modal else path.read_bytes().decode()
            with self.subTest(edge=old), patch.object(Path, 'read_text', read), self.assertRaisesRegex(ValueError, 'footer'):
                gate.check_confirmation_sources(inputs, root, window)
        good = dict(fixture_blocks(listener()))
        with self.assertRaisesRegex(ValueError, 'footer invocation'):
            gate.check_dex(((owner, body) for owner, body in good.items() if owner != 'Lfixture/Footer;'))
        feedback = gate.MIGRATED[gate.ABOUT]
        stale = call(feedback, 'createConfirmationDialog', '(Landroid/content/Context;)V').replace('invoke-direct', 'invoke-static')
        with self.assertRaisesRegex(ValueError, 'obsolete createConfirmationDialog'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(dex_class('Lother/Stale;', stale)))))
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            exported, managed = gate.contract_tables(profile)
            self.assertIn('createDialog', exported[gate.APP + 'NativeConfirmationWindow;'])
            self.assertIn('cancel', managed[gate.CONFIRM_DIALOG])
        self.assertNotIn('createConfirmationDialog', gate.CURRENT_EXPORTS[feedback])

    def test_selected_compression_slider_face(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        inputs = {Path(p) for p in json.loads(receipt.read_text())['inputFiles']}
        face, = (p for p in inputs if p.name == 'CompressionSliderFace.kt')
        slider, = (p for p in inputs if p.name == 'NativeCompressionSlider.kt')
        shadow = slider.with_name(face.name)
        gate.check_control_sources(inputs)
        for changed in (inputs - {face}, (inputs - {face}) | {shadow}, inputs | {shadow}):
            with self.assertRaisesRegex(ValueError, 'wrong selected CompressionSliderFace'):
                gate.check_control_sources(changed)

    def test_missing_library_window_host_input(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        original = json.loads(receipt.read_text())
        for name, expected in (
                ('NativeLibraryWindow.kt', 'missing selected Library window model/host'),
                ('NativeLibraryWindowHost.kt', 'missing selected Library window model/host'),
                ('NativeLibraryTimeReadout.kt', 'missing or shadowed selected NativeLibraryTimeReadout.kt')):
            receipt.write_text(json.dumps(original | {'inputFiles': [p for p in original['inputFiles']
                                                                      if not p.endswith('/' + name)]}))
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, expected):
                gate.check_sources(self.root)

    def test_missing_supplier_compiler_input(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseJavaWithJavac.json'
        data = json.loads(receipt.read_text())
        for filename in ('RendererBridge.java', 'RangeViewSlots.java', 'ReverbMaterialBinding.java', 'RecordingRowSampler.java', 'LibraryWindowBridge.java'):
            selected = [p for p in data['inputFiles'] if not p.endswith('/' + filename)]
            receipt.write_text(json.dumps(data | {'inputFiles': selected}))
            with self.subTest(filename=filename), self.assertRaisesRegex(ValueError, 'missing selected supplier ' + filename):
                gate.check_sources(self.root)

    def test_missing_selector_compiler_input(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        data = json.loads(receipt.read_text())
        data['inputFiles'] = [p for p in data['inputFiles'] if Path(p).name != 'NativeSettingsSelectorSlots.kt']
        receipt.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, 'missing selected NativeSettingsSelectorSlots'):
            gate.check_sources(self.root)

    def test_configured_port_sources(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        gate.check_control_sources(inputs)
        adapter, = (p for p in inputs if p.name == 'ClearanceDialBinding.kt')
        for filename in ('ClearanceDial.kt', 'ClearanceDialResources.kt'):
            face, = (p for p in inputs if p.name == filename)
            for wrong in (inputs - {face}, inputs | {adapter.with_name(filename)}, inputs | {adapter.with_name('NativeSettingsClearanceDial.kt')}):
                with self.assertRaisesRegex(ValueError, 'wrong selected clearance'):
                    gate.check_control_sources(wrong)
        window = (root / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_configured_ports(window)
        for old, new in (('jni_str!("clearance")', 'jni_str!("typography")'),
                         ('env.call_method(self.clearance.as_obj()', 'env.call_method(self.typography.as_obj()')):
            with self.assertRaises(ValueError):
                gate.check_configured_ports(window.replace(old, new))
    def test_configured_dex_fields(self):
        good = dict(fixture_blocks(listener()))
        owner = gate.WINDOW_PORT
        block = good[owner]
        field = method('clearance', gate.CLEARANCE_PORT, 'PRIVATE FINAL')
        def check(changed):
            gate.check_dex((good | {owner: changed}).items())
        check(block.replace(field, field.replace('PRIVATE FINAL', 'PUBLIC FINAL SYNTHETIC')))
        for wrong in (field.replace("'clearance'", "'wrong'"), field.replace(gate.CLEARANCE_PORT, gate.TEXT_PORT),
                      field.replace('PRIVATE FINAL', 'PUBLIC STATIC FINAL'), field.replace('PRIVATE FINAL', 'PUBLIC')):
            with self.assertRaisesRegex(ValueError, 'immutable window field clearance'):
                check(block.replace(field, wrong))
        with self.assertRaisesRegex(ValueError, 'immutable window field clearance'):
            check(block.replace(field, '').replace('  Instance fields', '  Static fields -\n' + field + '  Instance fields'))

    def test_duration_wheel_selection(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        gate.check_duration_sources(inputs, root)
        bounds, = (p for p in inputs if p.name == 'NativeHomeDurationBounds.kt')
        for leaf in ('NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt'):
            owner, = (p for p in inputs if p.name == leaf)
            for wrong in (inputs - {owner}, inputs | {bounds.with_name(leaf)}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed supplier duration'):
                    gate.check_duration_sources(wrong, root)
        with self.assertRaisesRegex(ValueError, 'missing selected duration bounds or adapter'):
            gate.check_duration_sources(inputs - {bounds}, root)

    def test_missing_clearance_dial_compiler_input(self):
        owner = self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        data = json.loads(receipt.read_text())
        data['inputFiles'] = [str(owner)]
        receipt.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, 'selected ClearanceDialBinding'):
            gate.check_sources(self.root)
        gate.check_sources(self.root, contract=gate.INCIDENT_CAPTURE)

    def test_selected_obsolete_package(self):
        owner = self.receipts()
        owner.write_text('package smallthingz.ui.legacy')
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI source'):
            gate.check_sources(self.root)

    def test_transitive_runtime_aar_with_embedded_legacy_jar(self):
        self.receipts()
        nested = io.BytesIO()
        with ZipFile(nested, 'w') as archive:
            archive.writestr('smallthingz/ui/legacy/Control.class', b'fixture')
        path = self.root / 'other.aar'
        with ZipFile(path, 'w') as archive:
            archive.writestr('libs/helpers.jar', nested.getvalue())
        (self.root / 'releaseRuntimeClasspath.json').write_text(json.dumps(
            [{'component': 'renamed artifact', 'file': str(path)}]))
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI class'):
            gate.check_sources(self.root)


class DynamicMaterialLinkTest(unittest.TestCase):
    """Tiny, independently linked host DSOs exercise the real readelf format and DT_NEEDED graph."""
    renderer = 'libreverb_ui.so'
    shim = 'libsmallthingz_ui_jni.so'
    helper = 'libfixture_helper.so'
    move = 'libreverb_file_move.so'
    api = ('stui_v1_inspection_color', 'stui_v1_grain_strip', 'stui_v1_reader_page_ink')
    material = ('Java_org_smallthingz_ui_NativeSurfaceMaterial_colorNative',
                'Java_org_smallthingz_ui_NativeSurfaceMaterial_grainNative',
                'Java_org_smallthingz_ui_NativeSurfaceMaterial_pageInk')

    def link(self, name, source, deps=()):
        subprocess.run(['cc', '-x', 'c', '-', '-fPIC', '-shared', '-nostdlib', '-o', self.root / name,
                        '-Wl,-soname,' + name, '-L' + str(self.root), '-Wl,--no-as-needed',
                        *('-l:' + lib for lib in deps)], input=source, text=True, check=True)

    def api_source(self, names):
        return ''.join(f'int {name}(void) {{ return 42; }}\n' for name in names)

    def shim_source(self, imports):
        return (''.join(f'extern int {name}(void);\n' for name in imports)
                + ''.join(f'int {export}(void) {{ return {func}(); }}\n' if func in imports
                          else f'int {export}(void) {{ return 0; }}\n'
                          for export, func in zip(self.material, self.api)))

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.link(self.renderer, self.api_source(self.api))
        self.link(self.shim, self.shim_source(self.api), (self.renderer,))
        self.link(self.move, 'void move_fixture(void) {}')
        self.link(self.helper, 'void helper(void) {}')

    def reports(self):
        return {p.name: gate.run('readelf', '--wide', '--dynamic', '--dyn-syms', p)
                for p in self.root.glob('*.so')}

    def test_actual_linked_pair_and_missing_definitions_or_imports(self):
        gate.check_surface_linkage('fixture', self.reports())
        for name in self.api:
            others = [symbol for symbol in self.api if symbol != name]
            self.link(self.renderer, self.api_source(others))
            with self.subTest(missing_def=name), self.assertRaisesRegex(ValueError, 'missing material definitions'):
                gate.check_surface_linkage('fixture', self.reports())
            self.link(self.renderer, self.api_source(self.api))
            self.link(self.shim, self.shim_source(others), (self.renderer,))
            with self.subTest(missing_import=name), self.assertRaisesRegex(ValueError, 'missing material imports'):
                gate.check_surface_linkage('fixture', self.reports())
            self.link(self.shim, self.shim_source(self.api), (self.renderer,))

    def test_wrong_owner_duplicate_definitions_and_extra_export(self):
        for lib, symbol in [(self.helper, self.api[0]), (self.move, self.material[1]), (self.shim, self.api[2])]:
            with self.subTest(library=lib):
                reports = self.reports()
                source = self.shim_source(self.api) if lib == self.shim else ''
                self.link(lib, source + self.api_source([symbol]), (self.renderer,))
                with self.assertRaisesRegex(ValueError, 'must be defined solely'):
                    gate.check_surface_linkage('fixture', reports | {lib: self.reports()[lib]})
                if lib == self.shim:
                    self.link(lib, self.shim_source(self.api), (self.renderer,))
                else:
                    self.link(lib, '')
        self.link(self.renderer, self.api_source(self.api + ('stui_v1_extra',)))
        with self.assertRaisesRegex(ValueError, 'unexpected export stui_v1_extra'):
            gate.check_surface_linkage('fixture', self.reports())

    def test_only_definition_in_helper_does_not_supply_renderer_contract(self):
        symbol = self.api[1]
        self.link(self.helper, self.api_source([symbol]))
        self.link(self.renderer, self.api_source([name for name in self.api if name != symbol]), (self.helper,))
        self.link(self.shim, self.shim_source(self.api), (self.renderer, self.helper))
        with self.assertRaisesRegex(ValueError, 'missing material definitions|must be defined solely'):
            gate.check_surface_linkage('fixture', self.reports())

    def test_clearance_dial_export_in_wrong_dso(self):
        for name in ('Java_app_smallthingz_nativecomponents_reverb_NativeClearanceDialRust_event',
                     'Java_app_smallthingz_nativecomponents_reverb_NativeCompressionSliderRust_draw'):
            self.link(self.helper, self.api_source([name]))
            with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + name):
                gate.check_surface_linkage('fixture', self.reports())

    def test_wheel_renderer_no_longer_exports_draw(self):
        obsolete = 'Java_app_smallthingz_nativecomponents_reverb_HomeDurationBridge_draw'
        self.link(self.renderer, self.api_source(self.api + (obsolete,)))
        with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + obsolete):
            gate.check_surface_linkage('fixture', self.reports())

    def test_wrong_file_move_and_dialog_providers(self):
        for suffix in ('CaptureBatchClock_startedAtMillis', 'DialogFeedbackJni_addAction',
                       'HomeDurationBridge_project', 'AboutBrandJni_rasterize', 'AboutBrandJni_paint', 'LibraryRefreshJni_draw', 'HomeRangeMath_snapshotLength'):
            symbol = 'Java_app_smallthingz_nativecomponents_reverb_' + suffix
            self.link(self.helper, self.api_source([symbol]))
            with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + symbol):
                gate.check_surface_linkage('fixture', self.reports())

    def test_android_libraries_exclude_host_probe_symbols(self):
        for owner, method in (('NativeFineSeekProbe', 'geometry'), ('NativeFineSeekProbe', 'sampleHorizontal'),
                              ('NativeFineSeekRust', 'geometry'), ('NativeFineSeekRust', 'sampleHorizontal'),
                              ('NativeFineSeekPhaseProbe', 'fixturePhase')):
            name = f'Java_app_smallthingz_reverb_{owner}_{method}'
            self.link(self.helper, self.api_source([name]))
            reports = self.reports()
            with self.assertRaisesRegex(ValueError, name):
                gate.check_surface_linkage('x86_64', reports)
            gate.check_surface_linkage('x86_64', reports, gate.INCIDENT_CAPTURE)

    def test_weak_definition_and_weak_undefined_are_not_the_contract(self):
        symbol = self.api[0]
        self.link(self.renderer, self.api_source(self.api).replace('int ' + symbol, '__attribute__((weak)) int ' + symbol))
        with self.assertRaisesRegex(ValueError, 'invalid export ' + symbol):
            gate.check_surface_linkage('fixture', self.reports())
        self.link(self.renderer, self.api_source(self.api))
        self.link(self.shim, self.shim_source(self.api).replace('extern int ' + symbol, 'extern __attribute__((weak)) int ' + symbol),
                  (self.renderer,))
        with self.assertRaisesRegex(ValueError, 'incompatible import ' + symbol):
            gate.check_surface_linkage('fixture', self.reports())

    def test_missing_needed_direct_and_transitive_reverse_edges(self):
        self.link(self.shim, self.shim_source(self.api))
        with self.assertRaisesRegex(ValueError, 'missing DT_NEEDED'):
            gate.check_surface_linkage('fixture', self.reports())
        self.link(self.shim, self.shim_source(self.api), (self.renderer,))
        self.link(self.helper, 'void helper(void) {}', (self.shim,))
        for dependency in (self.shim, self.helper):
            self.link(self.renderer, self.api_source(self.api), (dependency,))
            with self.subTest(reverse=dependency), self.assertRaisesRegex(ValueError, 'dependency cycle'):
                gate.check_surface_linkage('fixture', self.reports())

    def test_apk_checks_auxiliary_dso_and_requires_its_paired_bytes(self):
        # Isolate APK inventory/graph handling from the independently tested Android
        # entry points. All library bytes, headers and dynamic linker data here are real.
        abi = 'x86_64'
        if self.root.joinpath(self.renderer).read_bytes()[18:20] != b'\x3e\x00':
            self.skipTest('host fixture APK uses x86_64 ELF')
        paired = self.root / 'paired'
        refs = paired / abi
        refs.mkdir(parents=True)
        apk = self.root / 'fixture.apk'

        def pack():
            with ZipFile(apk, 'w') as out:
                out.writestr('classes.dex', b'fixture')
                for path in self.root.glob('*.so'):
                    out.writestr('lib/' + abi + '/' + path.name, path.read_bytes())
                    (refs / path.name).write_bytes(path.read_bytes())

        pack()
        with (patch.dict(gate.ABIS, {abi: (2, 62)}, clear=True),
              patch.object(gate, 'check_manifest'), patch.object(gate, 'check_apk_variant'),
              patch.object(gate, 'check_library'), patch.object(gate, 'check_dex')):
            def check(ref=paired, contract='current'):
                gate.check_apk(apk, 'true', 'unused', ref, contract, variant='debug')
            check()
            import hashlib
            import json
            from contextlib import redirect_stdout
            from io import StringIO
            for profile in (gate.LINKED_SHIM_CAPTURE, gate.LINKED_SHIM_CAPTURE[:8]):
                output = StringIO()
                with redirect_stdout(output):
                    check(contract=profile)
                expected = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in refs.iterdir()}
                self.assertEqual(json.loads(output.getvalue()), dict(
                    abi=abi, contract=gate.LINKED_SHIM_CAPTURE, tree=gate.LINKED_SHIM_TREE,
                    matched_stripped_sha256=expected))
                with self.assertRaisesRegex(ValueError, 'requires --reference-libs'):
                    check(None, profile)
            with self.assertRaisesRegex(ValueError, 'requires --reference-libs'):
                check(None)
            (refs / self.helper).unlink()
            with self.assertRaisesRegex(ValueError, 'missing reference library'):
                check()
            (refs / self.helper).write_bytes(b'other output')
            with self.assertRaisesRegex(ValueError, 'differs from the trusted native build'):
                check()
            self.link(self.helper, self.api_source([self.api[1]]))
            pack()
            with self.assertRaisesRegex(ValueError, 'libfixture_helper.*must be defined solely'):
                check()
            # Captured APKs keep their historical rules, including optional references.
            check(None, gate.STATIC_SHIM_CAPTURE)
            check(None, gate.CAPTURE)


class OfficialRunnerTest(unittest.TestCase):
    @unittest.skipUnless(os.getenv('REVERB_HOME_WHEEL_DEX'), 'supply D8 output from the selected Kotlin wheel and bridge')
    def test_selected_wheel_draw(self):
        dump = subprocess.check_output([os.getenv('DEXDUMP', 'dexdump'), '-d', '-n', os.environ['REVERB_HOME_WHEEL_DEX']], text=True)
        real = dict(gate.class_blocks(io.StringIO(dump)))
        owner = gate.DURATION_WHEEL
        bridge = gate.MIGRATED[owner]
        self.assertIn(bridge, real)
        # Do not let a synthetic wheel, replay or bridge supply a missing edge in real DEX.
        gate.check_wheel_draw(real)
        good = dict(fixture_blocks(listener()))
        for key in (owner, gate.WHEEL_REPLAY, bridge):
            good.pop(key)
        gate.check_dex((good | real).items())
        with self.assertRaisesRegex(ValueError, 'wheel onDraw'):
            gate.check_wheel_draw({k: v.replace('.onDraw:', '.wrong:') for k, v in real.items()})

    @unittest.skipUnless(os.getenv('REVERB_COMPILER_RECEIPT'), 'supply a qualification runner compiler receipt')
    def test_official_executed_compiler_manifest(self):
        path = Path(os.environ['REVERB_COMPILER_RECEIPT'])
        task = path.stem.removeprefix('executed-')
        count, _ = gate.check_compile_inputs(path, task)
        self.assertGreater(count, 0)

    @unittest.skipUnless(os.getenv('REVERB_ANDROID_BRIDGE_DEX'), 'supply D8 output from the pinned Android bridge')
    def test_official_android_runner_bridge(self):
        dex = os.environ['REVERB_ANDROID_BRIDGE_DEX']
        dump = subprocess.check_output([os.getenv('DEXDUMP', 'dexdump'), '-d', '-n', dex], text=True)
        primary = dex_class(gate.ACTIVITY, call(gate.WINDOW, '<init>', '()V')) + window()
        gate.check_dex(gate.class_blocks(io.StringIO(primary + other_classes() + dump)))


class ParcelSelectionTests(unittest.TestCase):
    def test_actual_task_paths_not_basenames(self):
        root = Path('/fixture')
        base = root / 'native-components/app/reverb/android/legacy-parcel'
        for kotlin, paths in ((True, {'kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt',
                                       'java/androidx/compose/runtime/ParcelableSnapshotMutableState.java',
                                       'java/androidx/compose/runtime/ParcelableSnapshotMutableIntState.java'}),
                              (False, {'java/androidx/compose/runtime/ParcelableSnapshotMutableState.java',
                                       'java/androidx/compose/runtime/ParcelableSnapshotMutableIntState.java'})):
            good = {base / p for p in paths}
            gate.check_parcel_selection(good, root, kotlin)
            for bad in (set(), good | {root / 'app/src/reliability/java' / next(iter(paths))}):
                with self.assertRaises(ValueError):
                    gate.check_parcel_selection(bad, root, kotlin)


if __name__ == '__main__':
    unittest.main()
