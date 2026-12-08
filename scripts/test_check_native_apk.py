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
BOUNDS_LEAF = HOME_RANGE[:-1] + '$DurationBounds;'
MAX_SIG = '(DFFZD)D'
HOME_ABI = {
    'restoreRememberedRange': '(FJJ)J',
    'rangeSnapshotStartSeconds': '(DFF)D', 'rangeSnapshotEndSeconds': '(DFF)D',
    'snapshotLength': '(DFF)D', 'homeRangeEndpointsValid': '(DDD)Z',
    'limits': '(DZ[D)V', 'moved': '(DZDDD[D)V', 'resizedEndpoint': '(DFFZDD)D',
}
HOME_CALLER_JAVA = '''package fixture;
import app.smallthingz.nativecomponents.reverb.HomeRangeMath;
class HomeRangeCaller {
    static void exercise(double d, float start, float end, boolean editingEnd, double requested, double[] out) {
        HomeRangeMath.restoreRememberedRange((float)d, 1000L, 0L);
        HomeRangeMath.rangeSnapshotStartSeconds(d, start, end);
        HomeRangeMath.rangeSnapshotEndSeconds(d, start, end);
        HomeRangeMath.snapshotLength(d, start, end);
        new HomeRangeMath.DurationBounds(d, start, end, editingEnd, requested).resizedEndpoint(requested);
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
                   else 'PUBLIC ABSTRACT' if owner in (gate.BINDER, gate.TRIM_METRICS) else 'PUBLIC') for name, sig in gate.CURRENT_MANAGED.get(owner, {}).items())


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
    blocks.append(dex_class('Lfixture/LibraryPaint;', call(gate.MIGRATED[gate.RANGE], 'prepareBody', '(JII[F)I').replace('invoke-direct', 'invoke-virtual/range')
            + call(gate.MIGRATED[gate.RANGE], 'homeProgress', '(J[FI[FIZ)V').replace('invoke-direct', 'invoke-virtual/range')
            + call(gate.MIGRATED[gate.RANGE], 'homeMotion', '(JFFFF)V')
                            .replace('invoke-direct', 'invoke-virtual/range')))
    blocks.append(dex_class(gate.SUPPLIER + 'SelectionSampleFixture;', call(gate.SELECTION_COLORS, 'sample', '([I)V')
                            .replace('invoke-direct', 'invoke-static')))
    blocks.append(dex_class('Lfixture/CalibrationPaint;', call(gate.MIGRATED[gate.SWITCH], 'sampleColorPair', '(JJD)J')
                            .replace('invoke-direct', 'invoke-static/range')))
    blocks.append(dex_class('Lfixture/TileMeasureCaller;', call(gate.QUICK_LAYOUT, 'measure', gate.CURRENT_EXPORTS[gate.QUICK_LAYOUT]['measure'])
                            .replace('invoke-direct', 'invoke-static/range')))
    blocks.append(dex_class('Lfixture/GlyphCaller;', call(gate.LIBRARY_TOOLBAR, 'alignContour128', '([F[FZ)V')
                            .replace('invoke-direct', 'invoke-static')))
    blocks.append(dex_class('Lfixture/SilenceCaller;', call(gate.VIS_FFT, gate.SILENCE_FFT, gate.SILENCE_FFT_SIG)
                            .replace('invoke-direct', 'invoke-static')))
    blocks.extend((
        dex_class(HOME_RANGE, ''.join(method(n, s, 'PUBLIC STATIC NATIVE') for n, s in HOME_ABI.items())
                  + method('durationMaximum', MAX_SIG, 'STATIC NATIVE') + callback(HOME_RANGE, '<clinit>') + load_core),
        dex_class('Lapp/smallthingz/nativecomponents/reverb/FixtureBoundsCaller;',
                  call(HOME_RANGE, 'durationMaximum', MAX_SIG).replace('invoke-direct', 'invoke-static/range')),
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
    blocks.append(dex_class('Lfixture/AboutCaller;', call(feedback, gate.ABOUT_CREATE, gate.ABOUT_CREATE_SIG)
                            .replace('invoke-direct', 'invoke-static/range')))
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
                                 'STATIC NATIVE' if owner == gate.SELECTION_COLORS else
                                 'PUBLIC STATIC NATIVE' if gate.supplier_static(owner, name) else
                                 'PUBLIC NATIVE' if owner in gate.SUPPLIER_OWNERS else
                                 'PUBLIC FINAL NATIVE' if owner in gate.CONTROL_SOURCES else
                                 'STATIC NATIVE' if owner in gate.STATIC_OWNERS else 'PRIVATE NATIVE')
                          for name, sig in gate.CURRENT_EXPORTS.get(owner, {}).items())
        if owner == gate.ABOUT_ROUTE:
            natives += method('repositoryPalette', gate.ABOUT_PALETTE, 'PRIVATE')
        if owner == gate.HOME_BODY:
            natives += ''.join(call(owner, name, sig).replace('invoke-direct', 'invoke-static/range')
                               for name, sig in gate.HOME_BODY_ABI.items())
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
    for owner, caller in ((gate.FINE_SEEK, 'FixtureFineSeekCaller'), (gate.CLEARANCE_DIAL, 'FixtureClearanceCaller'),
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

    def test_current_calibration_pair_requires_direct_call_not_just_native_declaration(self):
        blocks = dict(fixture_blocks(listener()))
        caller = blocks.pop('Lfixture/CalibrationPaint;')
        # The package gate does not assume R8 retained the source caller's private name.
        gate.check_dex((blocks | {'Lrenamed/Palette;': caller}).items())
        with self.assertRaisesRegex(ValueError, 'missing Calibration color-pair invocation'):
            gate.check_dex(blocks.items())
        for old, new in (('invoke-static/range', 'invoke-virtual/range'), ('(JJD)J', '(JJJ)J')):
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'incompatible control invocation'):
                gate.check_dex((blocks | {'Lrenamed/Palette;': caller.replace(old, new)}).items())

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
        methods = gate.CURRENT_MANAGED[owner]
        gate.check_dex(good.items())
        with self.assertRaisesRegex(ValueError, 'RangeViewSlots'):
            gate.check_dex((k, v) for k, v in good.items() if k != owner)
        for name, sig in methods.items():
            others = ''.join(method(n, s, 'PUBLIC STATIC') for n, s in methods.items() if n != name)
            for wrong in ('', method(name, sig.replace('IIII', 'III'), 'PUBLIC STATIC'),
                          *(method(name, sig, flag) for flag in ('PUBLIC', 'STATIC', 'PRIVATE STATIC', 'PUBLIC STATIC NATIVE'))):
                with self.subTest(name=name, method=wrong), self.assertRaisesRegex(ValueError, name):
                    gate.check_dex((good | {owner: others + wrong}).items())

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
                         '(FDJ)J' if name == 'restoreRememberedRange' else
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

    def test_bounds_maximum_dex(self):
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        decl = method('durationMaximum', MAX_SIG, 'STATIC NATIVE')
        for flags in ('PUBLIC STATIC NATIVE', 'PRIVATE STATIC NATIVE', 'PROTECTED STATIC NATIVE', 'NATIVE', 'STATIC'):
            candidate = good | {HOME_RANGE: good[HOME_RANGE].replace(decl, method('durationMaximum', MAX_SIG, flags))}
            if flags == 'PUBLIC STATIC NATIVE':  # Optimizer access widening.
                gate.check_dex(candidate.items())
            else:
                with self.assertRaisesRegex(ValueError, 'durationMaximum'):
                    gate.check_dex(candidate.items())
        caller = 'Lapp/smallthingz/nativecomponents/reverb/FixtureBoundsCaller;'
        outside = good | {'Lother/MaximumCaller;': good[caller]}
        with self.assertRaisesRegex(ValueError, 'durationMaximum'):
            gate.check_dex(outside.items())
        gate.check_dex((outside | {HOME_RANGE: good[HOME_RANGE].replace(decl, method('durationMaximum', MAX_SIG, 'PUBLIC STATIC NATIVE'))}).items())
        for name, message in (('access$000', 'unexpected HomeRangeMath invocation'), ('', 'missing control invocation')):
            code = good[caller].replace('.durationMaximum:', '.' + name + ':') if name else ''
            with self.assertRaisesRegex(ValueError, message):
                gate.check_dex((good | {caller: code}).items())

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
            if owner == gate.SELECTION_COLORS:
                for replacement in ('private static native', 'public static native', 'protected static native', 'native'):
                    with self.assertRaises(ValueError):
                        gate.check_supplier_source(source.replace('static native', replacement), owner)
                continue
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



    def test_refresh_scale_wake_source(self):
        path = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'kotlin' / (gate.SUPPLIER[1:] + 'NativeLibraryRefreshViewport.kt')
        raw = path.read_text()
        gate.check_refresh_scale_wake_source(raw)
        for old, new in (
                ('isAttachedToWindow && isShown && windowVisibility == VISIBLE', 'isAttachedToWindow'),
                ('if (!canSampleRefresh()) return', 'if (false) return'),
                ('if (scaleWatch !== this || indicator !== mounted) return', 'if (false) return'),
                ('scaleWatch = null // A queued callback', '// A queued callback'),
                ('watchRefreshScale(mounted)', 'Unit /* watchRefreshScale(mounted) */'),
                ('Settings.Global.ANIMATOR_DURATION_SCALE', 'Settings.Global.TRANSITION_ANIMATION_SCALE'),
                ('if (visible) VISIBLE else INVISIBLE', 'VISIBLE'),
                ('super.onVisibilityChanged(changedView, visibility)\n        requestRefreshSample()', 'super.onVisibilityChanged(changedView, visibility)')):
            self.assertEqual(1, raw.count(old), old)
            with self.subTest(edge=old), self.assertRaisesRegex(ValueError, 'refresh scale wake'):
                gate.check_refresh_scale_wake_source(raw.replace(old, new))

    def test_refresh_clock_zero_resume_source(self):
        path = Path(gate.__file__).resolve().parents[1] / gate.RENDERER_SRC / 'library_refresh.rs'
        raw = path.read_text()
        gate.check_refresh_clock_source(raw)
        for old, new in (
                (' || self.play==i64::MAX', ''),
                ('!was_spinner || scale==0.', '!was_spinner || scale>0.'),
                ('/f64::from(scale)', '/1.'),
                ('self.spinner_ms+dt', 'dt'),
                ('(after.contains(&Leaf::Spinner)&&scale>0.)', '(after.contains(&Leaf::Spinner))')):
            self.assertEqual(1, raw.count(old), old)
            with self.subTest(edge=old), self.assertRaisesRegex(ValueError, 'refresh clock zero/resume'):
                gate.check_refresh_clock_source(raw.replace(old, new))

    def test_uncover_editor_restore_preserves_live_focus(self):
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1]
        supplier = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        paths = {app / name for name in ('NativeLibraryScreen.kt', 'NativeReverbWindow.kt')}
        paths |= {supplier / name for name in ('NativeLibraryEditors.kt', 'NativeLibraryViewport.kt', 'MountedEditorSnapshot.kt')}
        gate.check_library_editor_sources(paths, root)
        path = app / 'NativeReverbWindow.kt'
        read = Path.read_text
        raw = read(path)
        for old, new in (
                ('restoreEditors(preserveLiveFocus = true)', 'restoreEditors()'),
                ('private fun restoreEditors(preserveLiveFocus: Boolean = false)',
                 'private fun restoreEditors(preserveLiveFocus: Boolean = true)'),
                ('this.preserveLiveFocus == preserveLiveFocus', 'true'),
                ('deferredEditorRestore = EditorRestoreOwner(saved, publication, layer, destination, preserveLiveFocus)',
                 'deferredEditorRestore = EditorRestoreOwner(saved, publication, layer, destination, false)'),
                ('if (focused && owner.preserveLiveFocus && editor.isFocused) continue',
                 'if (focused && owner.preserveLiveFocus) continue'),
                ('if (focused && owner.preserveLiveFocus && editor.isFocused) continue', 'Unit')):
            self.assertEqual(1, raw.count(old), old)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected library editor'):
                    gate.check_library_editor_sources(paths, root)

    def test_current_bootstrap_library_independence(self):
        # Parser regression, not linked ELF or Android loader evidence.
        def report(exports=(), imports=(), needed=(), soname=None):
            lines = ["Symbol table '.dynsym'", 'Dynamic section at offset 0']
            lines += [f'(NEEDED) Shared library: [{lib}]' for lib in needed]
            if soname:
                lines += [f'(SONAME) Library soname: [{soname}]']
            for i, (section, name) in enumerate([('12', x) for x in exports] + [('UND', x) for x in imports], 1):
                lines += [f'{i}: 0 8 FUNC GLOBAL DEFAULT {section} {name}']
            return '\n'.join(lines)
        renderer = report(exports=sorted(gate.SURFACE_C_API))
        core = report()
        shim = report(exports=[gate.SURFACE_JNI_PREFIX + x for x in gate.EXPORTED[gate.SURFACE]],
                      imports=sorted(gate.SURFACE_C_API), needed=[gate.RENDERER_LIB])
        good = {gate.RENDERER_LIB: renderer, gate.MOVE_LIB: core, gate.SURFACE_LIB: shim}
        gate.check_surface_linkage('fixture', good)
        helper, alias = 'libbootstrap-helper.so', 'libbootstrap-alias.so'
        for owner, dependency, reason in (
                (gate.RENDERER_LIB, gate.MOVE_LIB, 'renderer bootstrap depends on core'),
                (gate.MOVE_LIB, gate.RENDERER_LIB, 'core bootstrap depends on renderer'),
                (gate.MOVE_LIB, gate.SURFACE_LIB, 'core bootstrap depends on renderer')):
            for through in (None, helper, alias):
                changed = dict(good)
                changed[owner] += f'\n(NEEDED) Shared library: [{through or dependency}]'
                if through:
                    changed[helper] = report(needed=[dependency], soname=alias)
                with self.subTest(owner=owner, through=through):
                    with self.assertRaisesRegex(ValueError, reason):
                        gate.check_surface_linkage('fixture', changed)
                    gate.check_surface_linkage('fixture', changed, gate.LINKED_SHIM_CAPTURE)
        for lib in (gate.RENDERER_LIB, helper):
            for binding in ('GLOBAL', 'WEAK'):
                changed = dict(good)
                changed[lib] = changed.get(lib, report()) + (
                    f'\n99: 0 0 FUNC {binding} DEFAULT UND reverb_paint_spinner_pose10_v1')
                with self.subTest(lib=lib, binding=binding), self.assertRaisesRegex(ValueError, 'private painter'):
                    gate.check_surface_linkage('fixture', changed)

    def test_refresh_painter_source_and_header_dependencies(self):
        root = Path(gate.__file__).resolve().parents[1]
        platform = root / gate.SUPPLIER_ROOT
        gate.check_refresh_painter_sources(root)
        read = Path.read_text
        cases = (
            (platform / 'cpp/spinner_pose_painter.h', 'visibility("hidden")', 'visibility("default")'),
            (platform / 'cpp/spinner_pose_painter.h', 'pose[10]', 'pose[17]'),
            (platform / 'cpp/library_refresh.cpp', 'GetFloatArrayRegion(pose,0,17,p)', 'GetFloatArrayRegion(pose,0,10,p)'),
            (platform / 'cpp/library_refresh.cpp', 'grain,p,color,p);', 'grain,p,color,nullptr);'),
            (platform / 'cpp/library_refresh.cpp', 'grain,pose,color,nullptr);', 'grain,pose,color,pose);'),
            (platform / 'cpp/library_refresh.cpp', '!p || e->ExceptionCheck()', '!p'),
            (root / 'scripts/build_native_core_host.sh', 'cpp/library_refresh.cpp', 'cpp/disconnected.cpp'),
            (platform / 'reverb-android.cmake',
             '"${reverb_app_platform}/cpp/library_refresh.cpp"\n    "${reverb_app_platform}/cpp/player_time.cpp"',
             '"${reverb_app_platform}/cpp/disconnected.cpp"\n    "${reverb_app_platform}/cpp/player_time.cpp"'),
            (root / 'scripts/native-core.gradle', "'cpp/*.h',", ''),
            # A matching glob on another task must not satisfy this task's dependency.
            (root / 'scripts/native-core.gradle', "'cpp/*.h',", "'elsewhere/*.h',"),
        )
        for path, old, new in cases:
            raw = read(path)
            self.assertEqual(1, raw.count(old), (path, old))
            changed = raw.replace(old, new)
            if path.name == 'native-core.gradle':
                changed += "\ndef decoy = fileTree(platform) { include 'cpp/*.h' }\n"
            with self.subTest(path=path.name, edge=old), patch.object(
                    Path, 'read_text', lambda p: changed if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected refresh painter'):
                    gate.check_refresh_painter_sources(root)

    def test_selected_refresh_mount_not_legacy_draw(self):
        path = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'kotlin' / (gate.SUPPLIER[1:] + 'NativeLibraryRefreshViewport.kt')
        source = path.read_text()
        gate.check_refresh_source(source)
        for old, new in (('package app.smallthingz.nativecomponents.reverb', 'package app.smallthingz.reverb'),
                         ('LibraryRefreshMount(this,', '/* LibraryRefreshMount(this, */ Decoy(this,'),
                         ('fun bindRefresh(', 'fun unused('),
                         ('sample(SystemClock.uptimeMillis())', 'Unit /* sample(SystemClock.uptimeMillis()) */'),
                         ('        sample(now)', '        Unit /* sample(now) */'),
                         ('viewTreeObserver.addOnPreDrawListener(sampleFrame)', 'Unit /* addOnPreDrawListener(sampleFrame) */'),
                         ('mounted.sample(', '/* mounted.sample( */ mounted.unused(')):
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
                (gate.RENDERER, 'nativePresent', gate.WINDOW_METHODS['nativePresent'], 'virtual'),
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


def check_unshrunk_switch_edges(classes):
    # Only the pre-R8 fixture has stable private method names. Check the actual producer
    # methods so a call in SupplierCaller or an unrelated helper cannot qualify the leaf.
    port, mark, native = gate.SWITCH_PORT, gate.SUPPLIER + 'ReverbSwitchMark;', gate.MIGRATED[gate.SWITCH]
    bind = gate.CURRENT_MANAGED[port]['bind']
    leaf_bind = '(' + port + bind[1:]
    update = '(Landroid/widget/CheckedTextView;FZIIII)V'
    for owner, method, sig, opcode, target, name, desc in (
            (gate.SUPPLIER + 'CalibrationColors;', 'sampleAt', '(D)J', 'static', native, 'sampleColorPair', '(JJD)J'),
            (port, 'bind', bind, 'static', mark, 'bind', leaf_bind),
            (mark, 'bind', leaf_bind, 'direct', mark, 'update', update),
            (mark, 'update', update, 'static', native, 'bindActive', '([JDIIIZ)V'),
            (mark, 'doFrame', '(J)V', 'direct', mark, 'sample', '(JF)V'),
            (mark, 'sample', '(JF)V', 'static', native, 'advance', '([JJF)V')):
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
                public static final NativeSurfaceMaterial INSTANCE = new NativeSurfaceMaterial();
                public int defaultError(boolean dark) {return dark ? 0xfff2b8b5 : 0xffb3261e;}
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
        src = src.replace('class NativeFineSeekPuck {', 'class FixtureFineSeekCaller {')  # Current ABI fixture only.
        src = src.replace('class NativeSettingsClearanceDial {', 'class FixtureClearanceCaller {')
        sources['ClearanceDialResources.java'] = ('package ' + pkg.rstrip('.') + '; '
            + 'public final class ClearanceDialResources { public int maximumLabelHeight(android.widget.FrameLayout host,int width,boolean rtl){return width;} public long measureCalibrationRow(android.widget.FrameLayout host,int width,int actionWidth,boolean rtl,boolean onboarding){return 0L;} }')
        src = re.sub(r'^class NativeConfirmation(?:Dialog|Window)\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class ReverbSwitchMark\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class ReverbMaterialBinding\b.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class NativeLibraryRangeSlots .*$', '', src, flags=re.M)  # historical fixture only
        src = re.sub(r'(?:(?:public|private|static|final)\s+)*native\s+[^{;]+;', '', src)
        # This Java-only caller exercises real supplier constructors and JNI. It is not the Kotlin bootstrap.
        text = 'new ' + pkg + 'TextViewTypography(1,2,8,9)'
        switch = 'new ' + pkg + 'SwitchBinding(5,6,7)'
        src = src.replace('w.nativeOpen(f,f,f,getClassLoader())', pkg + 'RendererBridge.openConfigured(w,f,f,f,getClassLoader(),new '
                          + pkg + 'ReverbWindowBindings(' + text + ',' + switch + ',new ' + pkg + 'ClearanceDialResources(),new '
                          + pkg + 'ButtonPresentation(' + text + ',' + ','.join(['1'] * 22) + '),1))')
        src = src.replace('private int[] incidentDetailHeights() {return new int[0];} ', '')
        src = src.replace('w.nativeClose(h);', pkg + 'RendererBridge.refitIncidentDetails(h,1,2,1f,false,true,1f,12,4,60,new int[]{1}); '+ pkg + 'RendererBridge.refitSettingsTiles(h,1,2,1f,false,true,1f,12,4,60,new int[10]); '+ pkg + 'RendererBridge.attachSettingsTileSection(h,f,f); ' + pkg + 'RendererBridge.compressionTextSurface(h,new int[0],0); ' + pkg + 'RendererBridge.readRecordingSection(h,new int[0],new int[7]); ' + pkg + 'RendererBridge.recordingSectionRoots(h,new int[0]); ' + pkg + 'RendererBridge.attachSettingsRecordingSection(h,f,f,f); ' + pkg + 'RendererBridge.recordingSectionPalette(h,f,new int[0],0,0L,1f,false,0,0,new int[2]); w.nativeClose(h);')
        src = src.replace('private int[] captureControlInputs() {return new int[11];} ', '')
        src = src.replace('1f,false,true,1f,12,4,60);', '1f,false,true,1f,12,4,60,null);')
        src = src.replace('w.nativePresent', pkg + 'RendererBridge.presentWithCapture').replace('w.nativeClose', pkg + 'RendererBridge.nativeClose')
        src = src.replace('slider.draw(id, pixels, 1, 2, 3, 4, 51);',
                          'slider.draw(id, new float[57]); slider.colors(id,0,1L,1f,1f,true,1,2,3,4,5,new int[5]);')
        for var, cls in [('puck', 'NativeFineSeekRust'), ('dial', 'NativeClearanceDialRust'), ('slider', 'NativeCompressionSliderRust')]:
            src = src.replace(var + '.', pkg + cls + '.')
        src = src.replace('class NativeReverbWindow {', 'class NativeReverbWindow { '
            + pkg + 'NativeHomeBufferProjection projection = new ' + pkg + 'NativeHomeBufferProjection(); '
            + 'void place(FrameLayout v) { projection.bind(v,"",0f,0f); projection.pose(false,0f,1f); projection.unbind(); }')
        # The Java-only D8 fixture checks the static ABI; executed Kotlin inputs prove placement.
        src = re.sub(r'^class NativeLibraryRenameField \{.*?^}', '', src, flags=re.M | re.S)
        src = re.sub(r'^class NativeSettingsSelectorSlots \{.*?^}', '', src, flags=re.M | re.S)
        sources['NativeSettingsSelectorSlots.java'] = ('package ' + pkg.rstrip('.') + '; public final class NativeSettingsSelectorSlots {'
            'public static int[] measure(android.widget.FrameLayout layer,String id,int width,boolean rtl,int tag){return new int[]{width};}}')
        sources['NativeLibraryTrimButtons.java'] = ('package ' + pkg.rstrip('.') + '; public final class NativeLibraryTrimButtons {'
            'public static long measureParts(android.widget.FrameLayout layer,int width){return width;}}')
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
        sources.pop('ReverbAndroidTypography.java', None)  # Historical fixture only.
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
        sources['NativeLibraryRefreshViewport.java'] = '''package app.smallthingz.nativecomponents.reverb;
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
            if owner == gate.SELECTION_COLORS:
                sources['SelectionSampleFixture.java'] = ('package app.smallthingz.nativecomponents.reverb; '
                    'final class SelectionSampleFixture { static void run(int[] p) { RecordingSelectionColors.sample(p); } }')
                continue
            if owner == gate.HOME_BODY or owner in REFRESH_RENDERER or owner in gate.PROJECTION_EXPORTS:
                continue  # Private entries are exercised by the production Java wrappers.
            if owner == gate.MIGRATED[gate.TYPOGRAPHY]:
                calls.append(f'{target}.convert(1f,1f,1f,false);')  # Retained ABI; resolve uses the real port.
                continue
            if owner == gate.VIS_FFT:
                calls.append(target + '.transform256(new float[256],new float[256],new float[128],new float[128]);')
                calls.append(target + '.silencePowersBitReversed(new double[514],new double[512],new double[256],new double[256],1.0);')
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
                calls.append(f'new {target}().sample(.5f, true, false); {target}.alignContour128(new float[256],new float[256],false);')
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
                if owner == gate.MIGRATED[gate.SWITCH] and name in ('advance', 'bindActive', 'sampleColorPair'):
                    continue  # Only the actual Java producers may supply these calls.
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
    if compiler_cp:
        stdlib = os.environ['REVERB_KOTLIN_STDLIB']
        d8_classpath += ['--classpath', stdlib]
        # ABI scaffolding for the current compiled viewport fixture, not a source-origin witness.
        catalog = directory / 'CatalogDependencies.kt'
        catalog.write_text('''package app.smallthingz.nativecomponents.reverb
            internal open class NativeCatalogScrollView(c: android.content.Context): android.widget.ScrollView(c) {
                var pinnedHeaderHeight = 0
                var darkThumb = false
                fun canStartThumbDrag(x: Float, y: Float) = false
                fun cancelCatalogMotion() {}
            }
        ''')
        product = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        subprocess.run(['java', '-Xmx384m', '-cp', compiler_cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-jvm-target', '1.8', '-classpath',
                        os.pathsep.join((android, str(directory), stdlib)), '-d', directory, catalog,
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
        self.assertEqual(real.keys(), {HOME_RANGE, HOME_LOADER, HOME_CALLER, BOUNDS_LEAF})
        # Unshrunk production class, not a release name or optimization constraint.
        ctor = gate.method_code(real[BOUNDS_LEAF], BOUNDS_LEAF, '<init>', '(DFFZD)V')
        resize = gate.method_code(real[BOUNDS_LEAF], BOUNDS_LEAF, 'resizedEndpoint', '(D)Ljava/lang/Double;')
        pattern = r'\|[0-9a-f]+: invoke-static(?:/range)? [^\n]+, ' + re.escape(HOME_RANGE) + r'\.([^:]+):(\S+)'
        self.assertEqual(re.findall(pattern, ctor), [('snapshotLength', '(DFF)D'), ('durationMaximum', MAX_SIG)])
        self.assertEqual(re.findall(pattern, resize), [('resizedEndpoint', '(DFFZDD)D')])
        self.assertRegex(real[HOME_RANGE], r"name\s*: 'durationMaximum'\s+type\s*: '\(DFFZD\)D'\s+"
                         r"access\s*: 0x[0-9a-fA-F]+ \(STATIC NATIVE\)")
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
                gate.check_dex({owner: body for owner, body in good.items() if owner != gate.SELECTOR_SLOTS}.items())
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
            self.assertNotRegex(body, r"name\s*: 'incidentDetailHeights'")
            caller_owner = gate.APP + 'FixtureFineSeekCaller;'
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
                with self.assertRaisesRegex(ValueError, 'obsolete app selector owner'):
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
                (gate.CLEARANCE_PORT, 'measureCalibrationRow', '(Landroid/widget/FrameLayout;IIZZ)J'),
                (gate.SELECTOR_SLOTS, 'measure', '(Landroid/widget/FrameLayout;Ljava/lang/String;IZI)[I'),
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
        self.assertEqual(exports[HOME_RANGE], HOME_ABI | {'durationMaximum': MAX_SIG})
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
        maximum = 'Java_app_smallthingz_nativecomponents_reverb_HomeRangeMath_durationMaximum'
        misplaced = {gate.RENDERER_LIB: "Symbol table '.dynsym'\nDynamic section at offset 0\n"
                      + '1: 0 8 FUNC GLOBAL DEFAULT 12 ' + maximum}
        with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + maximum):
            gate.check_surface_linkage('fixture', misplaced)
        for name in exports[HOME_RANGE]:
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
                              ('inset args', rust.replace('&args)?;', '&args[..6])?;')),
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
                            'measureCalibrationRow', '(Landroid/widget/FrameLayout;IIZZ)J',
                            gate.SELECTOR_SLOTS[1:-1],
                            '(Landroid/widget/FrameLayout;Ljava/lang/String;IZI)[I'):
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

    def test_quick_tile_measure_refit_abi(self):
        kernel, renderer = gate.QUICK_LAYOUT, gate.RENDERER
        self.assertEqual('(IFZZLapp/smallthingz/nativecomponents/reverb/ReverbQuickTileLayout$Receiver;[I)V',
                         gate.CURRENT_EXPORTS[kernel]['measure'])
        self.assertEqual('(JIIFZZFIII[I)[I', gate.CURRENT_METHODS['refitSettingsTiles'])
        blocks = dict(fixture_blocks(listener()))
        gate.check_dex(blocks.items())
        for owner, old, new in ((kernel, "'measure'", "'probe'"), (renderer, "'refitSettingsTiles'", "'oldOnly'"),
                                (renderer, "'attachSettingsTileSection'", "'oldOnly'"),
                                ('Lfixture/TileMeasureCaller;', 'invoke-static/range', 'invoke-virtual/range'),
                                (gate.WINDOW, '.refitSettingsTiles:', '.refitIncidentDetails:')):
            self.assertIn(old, blocks[owner])
            with self.assertRaises(ValueError):
                gate.check_dex((k,v.replace(old,new) if k == owner else v) for k,v in blocks.items())
        lib = self.root / gate.RENDERER_LIB
        lib.write_bytes(b'\x7fELF\x02\x01'+bytes(10)+b'\x03\x00\x3e\x00')
        symbols = {'Java_' + cls[1:-1].replace('/', '_') + '_' + name
                   for cls in gate.library_owners(lib.name, 'current') for name in gate.CURRENT_EXPORTS[cls]}
        for owner, name in ((kernel,'measure'),(renderer,'refitSettingsTiles'),(renderer,'attachSettingsTileSection')):
            short = 'Java_' + owner[1:-1].replace('/', '_') + '_' + name
            with self.assertRaisesRegex(ValueError, 'missing JNI export '+short):
                gate.check_library(lib, 'x86_64', report='\n'.join('FUNC GLOBAL DEFAULT 1 '+n for n in symbols - {short}))
            with self.assertRaisesRegex(ValueError, 'unexpected JNI definition'):
                gate.check_surface_linkage('fixture', {gate.MOVE_LIB:"Symbol table '.dynsym'\nDynamic section at offset 0\n1: 0 8 FUNC GLOBAL DEFAULT 12 "+short})

    def test_physical_action_selected_owners(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, names in ((True, 'JavaWithJavac', ('TileActionId.java', 'ReverbQuickTileLayout.java')), (False, 'Kotlin',
                ('PhysicalActionItem.kt', 'NativeLibraryTrimButtons.kt', 'NativeSettingsTileRows.kt', 'NativeSettingsSectionSurface.kt', 'NativeOnboardingFooter.kt', 'ReverbPageWire.kt', 'NativeFormEntries.kt'))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            by_name = {p.name: p for p in paths}
            check = lambda inputs: gate.check_physical_action_sources(inputs, root, java=java)
            check(paths)
            for name in names:
                for wrong in (paths - {by_name[name]}, paths | {self.root / name}):
                    with self.assertRaisesRegex(ValueError, 'physical action source'):
                        check(wrong)
            if java:
                kernel = root / gate.RENDERER_SRC / 'quick_tile_layout.rs'
                for old, wrong in (('mode(w), w.size()', 'mode(h), h.size()'),
                                   ('get_object_class(&receiver)', 'get_object_class(&out)'),
                                   ('failed = Some(err);', 'let _ = err;'),
                                   ('measured.slot_bounds(size, direction)', 'measured.slot_bounds(size, LayoutDirection::LeftToRight)')):
                    raw = read(kernel)
                    self.assertIn(old, raw)
                    with patch.object(Path,'read_text',lambda p: raw.replace(old,wrong) if p == kernel else read(p)):
                        with self.assertRaisesRegex(ValueError, 'physical action'):
                            check(paths)
                fit = root / gate.RENDERER_SRC / 'settings.rs'
                for old, wrong in (('i64::from(top) + i64::from(w[1])', 'i64::from(top) + 48'),
                                   ('item.id.strip_prefix(prefix) == Some(key)', 'true')):
                    raw = read(fit)
                    self.assertIn(old, raw)
                    with patch.object(Path,'read_text',lambda p: raw.replace(old,wrong) if p == fit else read(p)):
                        with self.assertRaisesRegex(ValueError, 'physical action'):
                            check(paths)
                window = root / gate.RENDERER_SRC / 'window.rs'
                for old, wrong in (('child_at(env, &controls, witness.slot)', 'child_at(env, &controls, 0)'),
                                   ('natural_heading = Some((w, h))', 'natural_heading = Some((w, 48))')):
                    raw = read(window)
                    self.assertIn(old, raw)
                    with patch.object(Path, 'read_text', lambda p: raw.replace(old, wrong) if p == window else read(p)):
                        with self.assertRaisesRegex(ValueError, 'physical action'):
                            check(paths)
                for path, old, wrong in (
                        (window, 'Some(action.0) != create_token || !env.is_same_object(parent, tile_controls)',
                         'Some(action.0) != create_token || !env.is_same_object(parent, &controls)'),
                        (window, 'witness.width, witness.height)?', 'witness.width, 48)?'),
                        (fit, 'width, height, MeasuredTile::Create)', 'width, height, MeasuredTile::Loading)'),
                        (fit, 'MeasuredTile::Loading => ("tile.loading", "text"', 'MeasuredTile::Loading => ("tile.loading", "button"'),
                        (root / gate.RENDERER_SRC / 'catalog.rs', 'rows.is_prefix_button(slot) &&', ''),
                        (window, 'action.0 == self.tokens[index] && *bound_enabled == enabled', '*bound_enabled == enabled'),
                        (window, 'jni_str!("libraryRetry")', 'jni_str!("tileCreate")'),
                        (window, 'jni_str!("tileRetry")', 'jni_str!("tileCreate")'),
                        (by_name['ButtonPresentation.java'], 'return tileAction(button, maxWidth, dark, rtl, TextAction.SETTINGS_RETRY);',
                         'return tileAction(button, maxWidth, dark, rtl, TextAction.SETTINGS_CREATE);'),
                        (by_name['ButtonPresentation.java'], 'TextViewTypography.TILE_CREATE', 'TextViewTypography.BODY_SMALL')):
                    raw = read(path)
                    self.assertIn(old, raw)
                    with patch.object(Path, 'read_text', lambda p: raw.replace(old, wrong) if p == path else read(p)):
                        with self.assertRaisesRegex(ValueError, 'physical action'):
                            check(paths)
                for retired in ('ReverbAndroidTypography.java', 'ReverbSwitchPorts.java'):
                    with self.assertRaisesRegex(ValueError, 'obsolete physical action facade bind'):
                        check(paths | {self.root / retired})
                continue
            for path, edge in (
                    (by_name['NativeLibraryTrimButtons.kt'], 'if (stacked) -first else first'),
                    (by_name['NativeSettingsTileRows.kt'], "val slot = id[start] - '0'"),
                    (by_name['NativeSettingsTileRows.kt'], 'row.bounds.copyInto(packet, dst + 2, 13, 21)'),
                    (by_name['NativeSettingsTileRows.kt'], 'dispatch.invoke(button.tag as String, ""') ,
                    (by_name['ReverbPageWire.kt'], 'NativeSettingsTileRows.kind(item) ?: item.kind'),
                    (by_name['NativeReverbWindow.kt'], 'encodeReverbPage(route, title, items, live = true)'),
                    (by_name['NativeFormEntries.kt'], 'tileRow = row'),
                    (root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeScreen.kt', 'validationError = validationError, tileRow = tileRow'),
                    (by_name['ReverbWindowBootstrap.kt'], 'R.drawable.reverb_icon_add,'),
                    (by_name['NativeSettingsScreen.kt'], 'duration = formatDurationInput(option.seconds)'),
                    (by_name['NativeReverbWindow.kt'], 'refitSettingsTiles(temporary, width, height'),
                    (by_name['NativeReverbWindow.kt'], 'tileRows.prepare(tileSection.fieldPane, placedItems, packet'),
                    (by_name['NativeReverbWindow.kt'], '?: headingOnlyTileRefit(visual.items, geometry)'),
                    (by_name['NativeReverbWindow.kt'], 'geometry[at] == heading'),
                    (by_name['NativeSettingsTileSection.kt'], 'count == geometry.size - suffix - 6'),
                    (by_name['NativeSettingsTileSection.kt'], 'NativeSettingsSectionSurface(context, 20f)'),
                    (by_name['NativeSettingsSectionSurface.kt'], 'content.addView(fieldPane, LayoutParams(-1, -1))'),
                    (by_name['NativeSettingsSectionSurface.kt'], 'if (save >= 0) canvas.clipPath(softwareClip)'),
                    (by_name['NativeSettingsSectionSurface.kt'], 'drawStandaloneRim(canvas, border, width, height, radius, density)'),
                    (by_name['NativeSettingsSectionSurface.kt'], 'words[offset + i] - top'),
                    (by_name['NativeReverbWindow.kt'], 'previewTileSection.placeFromGeometry(visual.items, geometry, dark)'),
                    (by_name['NativeReverbWindow.kt'], 'tileSection.placeFromGeometry(placedItems, geometry, dark)'),
                    (by_name['NativeReverbWindow.kt'], 'attachSettingsTileSection(temporary, previewTileSection, previewTileSection.nativePane)'),
                    (root / gate.RENDERER_SRC / 'window.rs', 'children: &tile_children'),
                    (by_name['NativeReverbWindow.kt'], 'previewTrim?.place(visual.items, geometry)'),
                    (by_name['NativeOnboardingPagerHost.kt'], 'footer.bind(next.footer,'),
                    (root / gate.RENDERER_SRC / 'window.rs', gate.TRIM_BUTTONS[1:-1]),
                    (root / gate.RENDERER_SRC / 'window.rs', '(parts >> 32) as i32')):
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'physical action'):
                        check(paths)

            path = by_name['NativeSettingsSectionSurface.kt']
            raw = read(path)
            order = 'content.addView(nativePane, LayoutParams(-1, -1))\n        content.addView(fieldPane, LayoutParams(-1, -1))'
            swapped = 'content.addView(fieldPane, LayoutParams(-1, -1))\n        content.addView(nativePane, LayoutParams(-1, -1))'
            self.assertEqual(raw.count(order), 1)
            with patch.object(Path, 'read_text', lambda p: raw.replace(order, swapped) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'physical action'):
                    check(paths)

    def test_incident_refit_current_abi(self):
        owner, name = gate.RENDERER, 'refitIncidentDetails'
        sig = '(JIIFZZFIII[I)[I'
        self.assertEqual(gate.CURRENT_METHODS[name], sig)
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        body = good[owner]
        for bad, diagnostic in (
                (good | {owner: body.replace(sig, '(J[BIIFZZFIII[I)[I')}, name),
                (good | {owner: body + method(name, sig, 'PUBLIC STATIC NATIVE')}, 'overloaded refitIncidentDetails'),
                (good | {gate.WINDOW: good[gate.WINDOW] + method('incidentDetailHeights', '()[I', 'PRIVATE')}, 'retired window incidentDetailHeights'),
                (good | {gate.WINDOW: good[gate.WINDOW].replace(name + ':', 'orphan:')}, 'missing invocation'),
                (good | {gate.WINDOW: good[gate.WINDOW] + call(gate.WINDOW, 'incidentDetailHeights', '()[I')}, 'retired window incidentDetailHeights invocation')):
            with self.subTest(diagnostic=diagnostic), self.assertRaisesRegex(ValueError, diagnostic):
                gate.check_dex(bad.items())
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = {'Java_' + o[1:-1].replace('/', '_') + '_' + n for o in gate.library_owners(gate.RENDERER_LIB, 'current')
                   for n in gate.CURRENT_EXPORTS[o]}
        prefix = 'Java_' + owner[1:-1].replace('/', '_') + '_'
        literals = gate.lookup_literals()
        path = self.root / gate.RENDERER_LIB
        for names, strings, error in ((symbols, literals, None),
                (symbols - {prefix + name}, literals, 'missing JNI export'),
                (symbols, literals | {'incidentDetailHeights'}, 'retired incidentDetailHeights lookup')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in strings) + b'\0')
            report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in names)
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)

    def test_capture_present_current_abi(self):
        owner = gate.RENDERER
        old = gate.WINDOW_METHODS['nativePresent']
        sig = old.replace(')', '[I)')
        self.assertEqual(gate.CURRENT_EXPORTS[owner]['presentWithCapture'], sig)
        self.assertNotIn('nativePresent', gate.CURRENT_EXPORTS[owner])
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        caller = 'Lapp/smallthingz/reverb/NativeReverbWindow;'
        for bad, diagnostic in ((good | {owner: good[owner] + method('nativePresent', old, 'PUBLIC STATIC NATIVE')}, 'retired RendererBridge'),
                (good | {owner: good[owner] + method('presentWithCapture', old, 'PUBLIC STATIC NATIVE')}, 'overloaded presentWithCapture'),
                (good | {owner: good[owner].replace(sig, old)}, 'presentWithCapture'),
                (good | {gate.WINDOW: good[gate.WINDOW] + method('captureControlInputs', '()[I', 'PRIVATE')}, 'retired window capture callback'),
                (good | {caller: good[caller] + call(owner, 'nativePresent', old)}, 'retired nativePresent')):
            with self.subTest(diagnostic=diagnostic), self.assertRaisesRegex(ValueError, diagnostic):
                gate.check_dex(bad.items())
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = {'Java_' + o[1:-1].replace('/', '_') + '_' + n for o in gate.library_owners(gate.RENDERER_LIB, 'current')
                   for n in gate.CURRENT_EXPORTS[o]}
        prefix = 'Java_' + owner[1:-1].replace('/', '_') + '_'
        literals = gate.lookup_literals()
        path = self.root / gate.RENDERER_LIB
        for names, strings, error in ((symbols, literals, None),
                (symbols | {prefix + 'nativePresent'}, literals, 'retired renderer capture presentation export'),
                (symbols - {prefix + 'presentWithCapture'} | {prefix + 'nativePresent'}, literals, 'missing JNI export'),
                (symbols, literals | {'captureControlInputs'}, 'retired window capture callback lookup')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in strings) + b'\0')
            report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in names)
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)

    def test_trim_heading_probe_and_release_abi(self):
        owner = gate.LIBRARY_WINDOW
        old = '(J[BIIFZZFIIIII)[I'
        sig = old.replace(')', gate.TRIM_METRICS + ')')
        self.assertEqual(gate.CURRENT_EXPORTS[owner]['presentWithTrim'], sig)
        self.assertNotIn('present', gate.CURRENT_EXPORTS[owner])
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        caller = 'Lfixture/CatalogCaller;'
        for bad, diagnostic in ((good | {owner: good[owner] + method('present', old, 'PUBLIC STATIC NATIVE')}, 'retired LibraryWindowBridge'),
                (good | {owner: good[owner] + method('presentWithTrim', old, 'PUBLIC STATIC NATIVE')}, 'overloaded presentWithTrim'),
                (good | {owner: good[owner].replace(sig, old)}, 'presentWithTrim'),
                (good | {gate.TRIM_METRICS: good[gate.TRIM_METRICS].replace('PUBLIC ABSTRACT', 'PUBLIC STATIC')}, 'metrics'),
                (good | {caller: good[caller] + call(owner, 'present', old)}, 'retired LibraryWindowBridge')):
            with self.subTest(diagnostic=diagnostic), self.assertRaisesRegex(ValueError, diagnostic):
                gate.check_dex(bad.items())
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = {'Java_' + o[1:-1].replace('/', '_') + '_' + n for o in gate.library_owners(gate.RENDERER_LIB, 'current')
                   for n in gate.CURRENT_EXPORTS[o]}
        prefix = 'Java_' + owner[1:-1].replace('/', '_') + '_'
        literals = gate.lookup_literals()
        path = self.root / gate.RENDERER_LIB
        for names, strings, error in ((symbols, literals, None),
                (symbols | {prefix + 'present'}, literals, 'obsolete library presentation export'),
                (symbols - {prefix + 'presentWithTrim'} | {prefix + 'present'}, literals, 'missing JNI export'),
                (symbols, literals | {'libraryTrimMetrics'}, 'obsolete trim callback lookup'),
                (symbols, literals - {'metrics'}, 'missing JNI lookup')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in strings) + b'\0')
            report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in names)
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)

    def test_trim_heading_live_and_preview_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task in ((False, 'Kotlin'), (True, 'JavaWithJavac')):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            check = lambda inputs: gate.check_trim_heading_sources(inputs, root, java=java)
            selected = {p.name: p for p in paths}
            check(paths)
            leaf = selected['LibraryWindowBridge.java' if java else 'NativeLibraryTrimAppearance.kt']
            for wrong in (paths - {leaf}, paths | {self.root / leaf.name}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed trim heading'):
                    check(wrong)
            changes = ((selected['RecordingRowRipple.java'], 'super(tint, null, new ColorDrawable(Color.WHITE))', 'super(tint, null, null)'),
                       (root / gate.RENDERER_SRC / 'recording_row.rs', 'jni_str!("' + gate.ROW_RIPPLE[1:-1] + '")',
                        'jni_str!("android/graphics/drawable/RippleDrawable")'),
                       (root / gate.RENDERER_SRC / 'lib.rs', 'prior,&trim_metrics', 'prior,&window'),
                       (root / gate.RENDERER_SRC / 'window.rs', 'let metrics = library_sample', 'let metrics = cached'),
                       (root / gate.RENDERER_SRC / 'window.rs', 'control_gap, heading_height, heading_gap] = values',
                        'heading_height, control_gap, heading_gap] = values')) if java else (
                       (leaf, 'style.metrics(measuredHeight)', 'style.metrics(-1)'),
                       (selected['RecordingSummaryPlane.kt'], 'inert != interactiveMount', 'true'),
                       (selected['RecordingSummaryPlane.kt'], 'actionLabelsDirty = false\n        recipient.notifySubtreeAccessibilityStateChanged', 'recipient.notifySubtreeAccessibilityStateChanged'),
                       (selected['RecordingSummaryPlane.kt'], 'publishActionLabelChanges()\n    return geometry', 'return geometry'),
                       (selected['RecordingSummaryPlane.kt'], 'closePreservingPrimaryFailure(null, closeScene)', 'null'),
                       (selected['NativeReverbWindow.kt'], 'fields.closeRecordingSummaryScene', 'fields.close'),
                       (selected['NativeLibraryScreen.kt'], 'recordingSummary = summary, recordingSelectionActive = recordingSelectionActive',
                        'recordingSummary = summary, recordingSelectionActive = item.key in marked'),
                       (selected['RecordingSummaryPlane.kt'], 'else if (!row.recordingSelectionActive) 0', 'else if (!selected) 0'),
                       (selected['RecordingSummaryPlane.kt'], 'current === previous && current.installed', 'current.installed'),
                       (selected['RecordingSummaryPlane.kt'], 'lease.sample.face.stopSelectionMotion()', 'Unit'),
                       (selected['NativeRecordingSummary.kt'], 'RecordingSelectionColors.sample(packet)', 'Unit'),
                       (root / gate.RENDERER_SRC / 'catalog.rs', 'slot.checked_sub(1).is_some_and(|s| rows.is_finished_recording(s))', 'slot > 0'),
                       (root / gate.RENDERER_SRC / 'window.rs', 'i32::from(edges).into()', '0.into()'),
                       (root / gate.RENDERER_SRC / 'window.rs', 'interactive_mount.into()', 'false.into()'),
                       (root / gate.RENDERER_SRC / 'recording_row.rs', 'drawn.get_element(e,0)', 'drawn.get_element(e,1)'),
                       (leaf, 'headingHeightPx, (headingBottomGapDp', '-1, (headingBottomGapDp'),
                       (selected['NativeReverbWindow.kt'], '0, height, previewHeading)', '0, height, trimHeading)'),
                       (selected['NativeReverbWindow.kt'], 'viewport.height, trimHeading)', 'viewport.height, null)'),
                       (selected['NativeReverbWindow.kt'], 'previewCatalog.model?.itemRows) { presentPreview(null)', 'null) { presentScene(null)'))
            for path, old, new in changes:
                self.assertIn(old, read(path))
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'trim heading'):
                        check(paths)

    def test_selector_slots_current_abi(self):
        owner, old = gate.SELECTOR_SLOTS, gate.SETTINGS_SELECTORS
        sig = '(Landroid/widget/FrameLayout;Ljava/lang/String;IZI)[I'
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for flags in ('PUBLIC', 'PRIVATE STATIC', 'PUBLIC STATIC NATIVE'):
            with self.assertRaisesRegex(ValueError, 'measure|obsolete native DEX provider'):
                gate.check_dex((good | {owner: good[owner].replace('PUBLIC STATIC', flags)}).items())
        with self.assertRaisesRegex(ValueError, 'duplicate DEX class'):
            gate.check_dex((*good.items(), (owner, good[owner])))
        with self.assertRaisesRegex(ValueError, 'measure'):
            gate.check_dex((good | {owner: good[owner].replace(sig, '(I)J')}).items())
        with self.assertRaisesRegex(ValueError, 'obsolete app selector owner'):
            gate.check_dex((good | {old: ''}).items())
        stale = dex_class('Lother/SelectorCaller;', call(old, 'measure', gate.MANAGED[old]['measure']))
        with self.assertRaisesRegex(ValueError, 'obsolete app selector invocation'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(stale))))
        with self.assertRaisesRegex(ValueError, 'missing DEX definition'):
            gate.check_dex(((k, v) for k, v in good.items() if k != owner))
        self.assertNotIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
        literals = gate.lookup_literals()
        self.assertTrue({owner[1:-1], 'measure', sig} <= literals)
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = ('Java_' + o[1:-1].replace('/', '_') + '_' + n
                   for o in gate.library_owners(gate.RENDERER_LIB, 'current') for n in gate.CURRENT_EXPORTS[o])
        report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols)
        path = self.root / gate.RENDERER_LIB
        for lookup, error in ((literals, None), (literals - {owner[1:-1]}, 'missing JNI lookup'),
                              (literals | {old[1:-1]}, 'obsolete app selector')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in lookup) + b'\0')
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)


    def test_selected_selector_sections(self):
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        port = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeSettingsSelectorSlots.kt'
        roster = {port, *(app / (name + '.kt') for name in ('NativeScreen', 'NativeSettingsScreen', 'ReverbWindowBootstrap', 'NativeReverbWindow'))}
        gate.check_selector_sources(roster, root)
        for wrong in (roster - {port}, roster | {app / port.name}):
            with self.assertRaisesRegex(ValueError, 'missing selected NativeSettingsSelectorSlots'):
                gate.check_selector_sources(wrong, root)
        original = Path.read_text
        aggregate = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'ReverbWindowBindings.java'
        gate.check_selector_aggregate({aggregate}, aggregate)
        with patch.object(Path, 'read_text', return_value=original(aggregate).replace('this.selectorTag = selectorTag;', 'this.selectorTag = 0;')), self.assertRaisesRegex(ValueError, 'wrong configured selector tag'):
            gate.check_selector_aggregate({aggregate}, aggregate)
        for path, old, new in ((port, 'getTag(selectorTag)', 'getTag(width)'), (port, 'if (pair)', 'if (!pair)'),
                               (port, 'sections.getOrPut(key)', 'sections.getOrPut("theme")'),
                               (app / 'ReverbWindowBootstrap.kt', 'buttons,\n        R.id.native_settings_selectors', 'buttons,\n        1'),
                               (root / gate.RENDERER_SRC / 'window.rs', 'self.selector_tag.into()', 'width.into()'),
                               (root / gate.RENDERER_SRC / 'settings_selectors.rs', 'measure("tile.buffer.ONE_SHOT"', 'measure("theme"')):
            raw = original(path)
            self.assertIn(old, raw)
            with patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else original(p)), self.assertRaisesRegex(ValueError, 'disconnected selector'):
                gate.check_selector_sources(roster, root)

    def test_physical_trim_successor_abi(self):
        owner, old = gate.TRIM_BUTTONS, gate.OLD_TRIM_BUTTONS
        sig = '(Landroid/widget/FrameLayout;I)J'
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for flags in ('PUBLIC', 'PRIVATE STATIC', 'PUBLIC STATIC NATIVE'):
            with self.assertRaisesRegex(ValueError, 'measureParts|obsolete native DEX provider'):
                gate.check_dex((good | {owner: good[owner].replace('PUBLIC STATIC', flags)}).items())
        with self.assertRaisesRegex(ValueError, 'duplicate DEX class'):
            gate.check_dex((*good.items(), (owner, good[owner])))
        with self.assertRaisesRegex(ValueError, 'measureParts'):
            gate.check_dex((good | {owner: good[owner].replace(sig, '(I)J')}).items())
        with self.assertRaisesRegex(ValueError, 'obsolete trim footer owner'):
            gate.check_dex((good | {old: ''}).items())
        stale = dex_class('Lother/TrimCaller;', call(old, 'measureParts', sig))
        with self.assertRaisesRegex(ValueError, 'obsolete trim footer invocation'):
            gate.check_dex((*good.items(), *gate.class_blocks(io.StringIO(stale))))
        with self.assertRaisesRegex(ValueError, 'missing DEX definition'):
            gate.check_dex(((k, v) for k, v in good.items() if k != owner))
        self.assertNotIn(owner, gate.library_owners(gate.RENDERER_LIB, 'current'))
        literals = gate.lookup_literals()
        self.assertTrue({owner[1:-1], 'measureParts', sig} <= literals)
        abi, (elf_class, machine) = next(iter(gate.ABIS.items()))
        header = b'\x7fELF' + bytes([elf_class, 1]) + bytes(10) + b'\x03\x00' + machine.to_bytes(2, 'little')
        symbols = ('Java_' + o[1:-1].replace('/', '_') + '_' + n
                   for o in gate.library_owners(gate.RENDERER_LIB, 'current') for n in gate.CURRENT_EXPORTS[o])
        report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols)
        path = self.root / gate.RENDERER_LIB
        for lookup, error in ((literals, None), (literals - {owner[1:-1]}, 'missing JNI lookup'),
                              (literals | {old[1:-1]}, 'obsolete trim footer')):
            path.write_bytes(header + b'\0'.join(s.encode() for s in lookup) + b'\0')
            if error:
                with self.assertRaisesRegex(ValueError, error):
                    gate.check_library(path, abi, report=report)
            else:
                gate.check_library(path, abi, report=report)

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
        read = Path.read_text
        for path, old, wrong, error in (
            (window, 'previewCatalog.model != null, dark, null, reverbTypography',
             'previewCatalog.model != null, dark, null, otherTypography', 'missing rename window edge'),
            (window, 'dark, ::dispatch, reverbTypography, liveMount = renameLiveMount, submit = renameEditorSubmit)',
             'dark, ::dispatch, otherTypography, liveMount = renameLiveMount, submit = renameEditorSubmit)', 'missing rename window edge'),
            (window, 'liveMount = renameLiveMount, submit = renameEditorSubmit)', 'liveMount = null, submit = renameEditorSubmit)', 'missing rename window edge'),
            (window, 'submit = renameEditorSubmit)', 'submit = null)', 'missing rename window edge'),
            (field, 'typography.bindRole(support, TextViewTypography.BODY_SMALL)',
             'typography.bindRole(editor, TextViewTypography.BODY_SMALL)', 'missing rename support typography'),
        ):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: source.replace(old, wrong) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, error):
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
            (gate.MIGRATED[gate.COMPRESSION_SLIDER], 'compression_slider.rs', [('JClass', 'JObject'), ('JFloatArray', 'JIntArray')]),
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
        factory = (root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ReverbWindowBootstrap.kt').read_text()
        gate.check_switch_factory(factory)
        for wrong in (factory.replace('R.string.state_on', 'R.string.state_off'),
                      factory.replace('get() = SwitchPort.value', 'get() = reverbSwitchBinding')):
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
        view = gate.range_view_source(root).read_text()
        library, home = [(src / (name + '.kt')).read_text() for name in ('NativeLibraryRange', 'NativeHomeRangeContent')]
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
        facade = window.with_name('ReverbWindowBootstrap.kt').read_text()
        gate.check_readout_factory(facade)
        for wrong in (facade.replace('R.dimen.native_editor_cursor_width', 'R.integer.native_editor_selection_alpha'),
                      facade + 'public static void refreshPlayerTimestamp(TextView v) {}'):
            with self.assertRaises(ValueError):
                gate.check_readout_factory(wrong)
        gate.check_readout_sources(paths, root, window)
        with self.assertRaisesRegex(ValueError, 'retired selected'):
            gate.check_readout_sources(paths | {window.with_name('NativeLibraryTimeReadout.kt')}, root, window)
        for wrong in (paths - {owner}, paths | {window.with_name(owner.name)}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                gate.check_readout_sources(wrong, root, window)
        read = Path.read_text
        commit = ('            val trimMount = stagedTrimReadout\n'
                  '            val trimAttempt = trimKeyAttempt\n'
                  '            if (trimMount != null && trimAttempt != null && trimKeyHost != null &&\n'
                  '                trimMount.content === trimKeyHost && trimMount.matchesScene() &&\n'
                  '                trimKeyHost.isTrimKeyAttemptCurrent(trimAttempt)) {\n'
                  '                committedTrimReadout = trimMount\n'
                  '                trimKeysCompleted = bindCommittedTrimReadout(trimAttempt)\n'
                  '            }\n')
        cleanup = '        } finally {\n            if (layoutUpdating && updatingPass == pass) updating = false\n'
        raw = read(window)
        self.assertEqual(raw.count(commit), 1)
        self.assertEqual(raw.count(cleanup), 1)
        failed = raw.replace(commit, '').replace(cleanup, cleanup + commit)
        with patch.object(Path, 'read_text', lambda p: failed if p == window else read(p)):
            with self.assertRaisesRegex(ValueError, 'trim boundary commit'):
                gate.check_readout_sources(paths, root, window)
        indexed = 'captureTrimReadoutMount(it, readoutIndex)'
        self.assertEqual(read(window).count(indexed), 1)
        with patch.object(Path, 'read_text', lambda p: read(p).replace(indexed, 'captureTrimReadoutMount(it, 0)') if p == window else read(p)):
            with self.assertRaisesRegex(ValueError, 'trim boundary commit'):
                gate.check_readout_sources(paths, root, window)
        direct = 'host.parent === controls'
        self.assertEqual(read(owner).count(direct), 1)
        with patch.object(Path, 'read_text', lambda p: read(p).replace(direct, 'host.parent === outer') if p == owner else read(p)):
            with self.assertRaisesRegex(ValueError, 'timestamp controls lease'):
                gate.check_readout_sources(paths, root, window)
        for path, edge, diagnostic in (
                (window.with_name('NativeLibraryRange.kt'), 'reverbTypography', 'mounted readout'),
                (window.with_name('NativeLibraryRange.kt'), 'R.string.trim_end_accessibility', 'linked resources'),
                (window, 'trimKeyHost.isTrimKeyAttemptCurrent(trimAttempt)', 'trim boundary commit'),
                (window, 'return publishCommittedTrimKeys(mount, readout, expectedAttempt)', 'trim boundary commit'),
                (window, 'content.publishTrimKeys(readout, mount.range, boundaries, mount, expectedAttempt)', 'trim boundary commit'),
                (owner, 'it.bind(contentHost', 'bind/update'),
                (owner, 'rangePlane.parent !== contentHost.parent', 'bind/update'),
                (window.with_name('NativeLibraryRange.kt'), 'detail.firstReadoutMillis, detail.lastReadoutMillis', 'bind/update'),
                (window, 'readoutOwner = bindTimeReadout', 'mounted readout'),
                (owner, 'first.write(this, trim, preparing)', 'label owner'),
                (owner, '!TextUtils.equals(target.text, text)', 'Label.write'),
                (owner, 'target.text = text', 'Label.write'),
                (owner, 'target.text = text\n                if (view !== target || target.tag != id) return', 'Label.write'),
                (owner, 'refreshPlayerTimestamp(target)\n                if (view !== target || target.tag != id) return', 'Label.write'),
                (owner, 'refreshPlayerTimestamp(target)', 'Label.write')):
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    gate.check_readout_sources(paths, root, window)

    def test_recording_detached_preview_uses_final_partition(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        check = lambda paths=inputs: gate.check_recording_preview_sources(paths, root)
        check()
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        window = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeReverbWindow.kt'
        face = kt / 'NativeSettingsPreviewFaces.kt'
        wheel = kt / 'NativeSettingsDurationSlots.kt'
        section = kt / 'NativeSettingsRecordingSection.kt'
        read = Path.read_text
        for path, old, new in (
            (window, 'previewRecordingSection.attachToWindow(temporary)', 'Unit'),
            (window, 'validationPass == ownerPass && items === ownerItems', 'true'),
            (window, 'NativeSettingsRecordingReceipt.read(temporary, visual.items, geometry, IntArray(7))', 'NativeSettingsRecordingReceipt.read(handle, visual.items, geometry, IntArray(7))'),
            (window, 'previewRecordingDuration?.close()', 'Unit'),
            (window, 'drawingPreview = wasDrawingPreview', 'drawingPreview = false'),
            (window, 'if (updatingPass == previewUpdatingPass) updating = restoreUpdating', 'updating = restoreUpdating'),
            (window, 'restoreUpdating = wasUpdating && ownsPreviewScene()', 'restoreUpdating = wasUpdating'),
            (face, 'val target = if (inRecording) checkNotNull(section).fieldPane else layer', 'val target = layer'),
            (face, 'Math.subtractExact(geometry[at + 1], originX)', 'geometry[at + 1]'),
            (wheel, 'recording.output === geometry && recording.publication === items', 'true'),
            (wheel, 'if ((skipTile && item.id == "tile.seconds") || recording?.containsOffset(at) == true) continue', 'if (skipTile && item.id == "tile.seconds") continue'),
            (section, 'if (!ownsPreviewRows(outer, receipt)) return false\n        if (!preparePreviewAutoStartDivider(receipt)) return false\n        paintReceipt = receipt', 'paintReceipt = receipt'),
            (kt / 'NativeSettingsRecordingReceipt.kt', 'nativeParent.getChildAt(child) !== view', 'false'),
            (kt / 'NativeSettingsRecordingReceipt.kt', 'view.parent !== fieldPane', 'false')):
            source = read(path)
            # The duration tuple appears in both mount and post-tree-draw admission; remove both.
            self.assertGreaterEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Recording preview'): check()
        with self.assertRaisesRegex(ValueError, 'Recording preview'):
            check(inputs - {section})

    def test_settings_section_draw_cleanup_preserves_primary_source(self):
        root = Path(gate.__file__).resolve().parents[1]
        path = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeSettingsSectionSurface.kt'
        raw = path.read_text()
        gate.check_settings_section_draw_source(raw)
        for old, new in (
            ('drawFailure = failure', 'drawFailure = null'),
            ('throw failure', 'Unit'),
            ('closePreservingPrimaryFailure(drawFailure)', 'closePreservingPrimaryFailure(null)'),
            ('if (save >= 0) canvas.restoreToCount(save)', 'canvas.restoreToCount(save)'),
            ('if (drawFailure == null && terminalFailure != null) throw terminalFailure',
             'if (terminalFailure != null) throw terminalFailure'),
            ('if (drawFailure == null && terminalFailure != null) throw terminalFailure', 'Unit'),
        ):
            self.assertEqual(raw.count(old), 1)
            with self.subTest(edge=old):
                with self.assertRaisesRegex(ValueError, 'Settings section draw cleanup'):
                    gate.check_settings_section_draw_source(raw.replace(old, new))

    def test_recording_section_paint_uses_applied_owner(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        java = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1]
        window = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeReverbWindow.kt'
        section = kt / 'NativeSettingsRecordingSection.kt'
        surface = kt / 'NativeSettingsSectionSurface.kt'
        face = kt / 'NativeSettingsPreviewFaces.kt'
        material = java / 'ReverbMaterialBinding.java'
        check = lambda paths=inputs: gate.check_recording_section_text_paint(paths, root)
        check()
        read = Path.read_text
        for path, old, new in (
            (material, 'paint < 0 || (paint >>> 40) != 0', 'false'),
            (material, 'owner.sample(endpoint, face, clip) != paint', 'false'),
            (material, 'last != owner || lastFill != fill || lastAlpha != alpha || lastInk != preferred', 'false'),
            (material, 'last = null; section = null;', 'last = null;'),
            (surface, 'grain.shader !== grainShader', 'false'),
            (surface, 'val color = fill.color', 'val color = 0xff000000.toInt()'),
            (surface, 'grain.alpha.toLong() shl 32', '51L shl 32'),
            (section, 'paintReceipt === receipt && !isAttachedToWindow', 'true'),
            (section, 'face.parent === clip && clip.parent === fieldPane', 'true'),
            (section, 'endpoint.parent === face && current()', 'true'),
            (section, 'retirePreviewTextSurface() // An attached/re-detached view is never the old detached preview.', 'Unit'),
            (face, 'face.bindTextSurface(surface)', 'Unit'),
            (window, 'previewRecordingSection?.retirePreviewTextSurface()', 'Unit')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Recording paint'): check()
        with self.assertRaisesRegex(ValueError, 'Recording paint'): check(inputs - {surface})

    def test_duration_preview_retirement_preserves_draw_failure_and_borrowed_wheel_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        duration = kt / 'NativeSettingsDurationSlots.kt'
        ownership = kt / 'CloseableOwnership.kt'
        helper = kt / 'ClosePreservingPrimaryFailure.kt'
        check = lambda paths=inputs: gate.check_duration_preview_retirement_sources(paths, root)
        check(); read = Path.read_text
        for path, old, new in (
            (duration, 'if (!released) {', 'if (true) {'),
            (duration, 'released = true // Claim once', 'released = false // Claim once'),
            (duration, 'if (face.parent === layer) layer.removeView(face)', 'layer.removeView(face)'),
            (duration, 'release = { if (live == null) it.release() }', 'release = { it.release() }'),
            (duration, 'if (live == null) {', 'if (true) {'),
            (duration, 'drawFailure = failure', 'drawFailure = null'),
            (duration, 'closePreservingPrimaryFailure(drawFailure) { canvas.restoreToCount(save) }', 'null'),
            (duration, 'if (drawFailure == null && terminalFailure != null) throw terminalFailure', 'Unit'),
            (ownership, 'primaryFailure = error', 'primaryFailure = null'),
            (helper, 'closeError !== primary', 'true')):
            source = read(path); self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Duration preview retirement'): check()
        for path in (duration, ownership, helper):
            with self.subTest(missing=path.name), self.assertRaisesRegex(ValueError, 'Duration preview retirement'): check(inputs - {path})
            with self.subTest(shadow=path.name), self.assertRaisesRegex(ValueError, 'Duration preview retirement'): check(inputs | {self.root / path.name})

    def test_preview_leaf_retirement_keeps_nested_cleanup_independent_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        preview = kt / 'NativeSettingsPreviewFaces.kt'
        calibration = kt / 'NativeSettingsCalibrationSlots.kt'
        compression = kt / 'CompressionSliderFace.kt'
        check = lambda paths=inputs: gate.check_preview_leaf_retirement_sources(paths, root)
        check(); read = Path.read_text
        for path, old, new in (
            (preview, 'if (closed) return false', 'if (closed) return true'),
            (preview, 'check(!closed) { "Closed Settings preview faces" }', 'Unit'),
            (preview, 'closed = true', 'closed = false'),
            (preview, 'val oldCompression = compression', 'val oldCompression: NativeCompressionSlider? = null'),
            (preview, 'failure = closePreservingPrimaryFailure(failure) { oldCompression?.close() }', 'oldCompression?.close()'),
            (preview, 'failure = closePreservingPrimaryFailure(failure) { oldDial?.close() }', 'Unit'),
            (calibration, 'val old = dial ?: return\n        dial = null', 'val old = dial ?: return'),
            (calibration, 'if (old.parent === parent)', 'if (true)'),
            (calibration, 'val oldButton = button', 'val oldButton: NativeCalibrationPressButton? = null'),
            (calibration, 'if (oldCurve?.parent === curveParent)', 'if (true)'),
            (calibration, 'oldButton?.retire()', 'Unit'),
            (compression, 'closePreservingPrimaryFailure(null) { oldSurface?.retire() }', 'null'),
            (compression, 'failure = closePreservingPrimaryFailure(failure) { leaf.close() }', 'Unit')):
            source = read(path); self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Preview leaf retirement'): check()
        for path in (preview, calibration, compression):
            with self.subTest(missing=path.name), self.assertRaisesRegex(ValueError, 'Preview leaf retirement'): check(inputs - {path})
            with self.subTest(shadow=path.name), self.assertRaisesRegex(ValueError, 'Preview leaf retirement'): check(inputs | {self.root / path.name})

    def test_preview_cleanup_retains_primary_and_attempts_all_original_owners_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeReverbWindow.kt'
        helper = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'ClosePreservingPrimaryFailure.kt'
        check = lambda paths=inputs: gate.check_preview_cleanup_sources(paths, root)
        check(); read = Path.read_text
        for path, old, new in (
            (app, 'NativeLibraryWindowHost().also { ownedPreviewCatalog = it }', 'NativeLibraryWindowHost()'),
            (app, 'previewFailure = failure', 'previewFailure = null'),
            (app, 'failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.stopPalette() }', 'previewRecordingSection?.stopPalette()'),
            (app, 'fields.closeRecordingSummaryScene { RendererBridge.nativeClose(temporary) }', 'Unit'),
            (app, 'if (updatingPass == previewUpdatingPass) updating = restoreUpdating', 'updating = restoreUpdating'),
            (app, 'failure = closePreservingPrimaryFailure(failure) { previewSelectors?.clear() }', 'previewSelectors?.clear()'),
            (app, 'failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.releasePreviewAutoStartDivider() }', 'previewRecordingSection?.releasePreviewAutoStartDivider()'),
            (app, 'if (previewFailure == null && terminalFailure != null) throw terminalFailure', 'Unit'),
            (helper, 'closeError !== primary', 'true')):
            source=read(path); self.assertEqual(source.count(old),1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p:source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'Preview cleanup'): check()
        with self.assertRaisesRegex(ValueError,'Preview cleanup'): check(inputs-{helper})

    def test_recording_auto_start_foreground_exact_single_row_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        base = root / gate.SUPPLIER_ROOT
        java = base / 'java' / gate.SUPPLIER[1:-1] / 'RecordingRowForeground.java'
        section = base / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeSettingsRecordingSection.kt'
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeReverbWindow.kt'
        check = lambda paths=inputs: gate.check_recording_auto_start_foreground_sources(paths, root)
        check(); read = Path.read_text
        for path, old, new in (
            (java, 'if (current()) canvas.drawLine', 'if (true) canvas.drawLine'),
            (java, 'if (row.getForeground() != this) return;', 'if (false) return;'),
            (java, 'paint.setStrokeWidth(1f);', 'paint.setStrokeWidth(row.getResources().getDisplayMetrics().density);'),
            (section, 'receipt.rowEndOffset(last) != at + 5', 'false'),
            (section, 'item.id != "restart.auto"', 'item.id != "flac"'),
            (section, 'row.bottom.toLong() == words[at + 4].toLong() - receipt.top', 'true'),
            (section, 'autoStartDivider?.color(appliedSectionBorderColor())', 'autoStartDivider?.color(0)'),
            (app, 'previewRecordingSection?.stopPreviewAutoStartDivider()', 'Unit'),
            (app, 'failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.releasePreviewAutoStartDivider() }', 'previewRecordingSection?.releasePreviewAutoStartDivider()')):
            source=read(path); self.assertEqual(source.count(old),1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p:source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'Recording row foreground'): check()
        with self.assertRaisesRegex(ValueError,'Recording row foreground'): check(inputs-{java})

    def test_recording_warning_managed_port_signature_and_keep(self):
        root = Path(gate.__file__).resolve().parents[1]
        appearance = root / gate.RENDERER_SRC / 'appearance.rs'
        keep = root / 'native-components/platform/android/consumer-rules.pro'
        check = lambda: gate.check_recording_warning_port_sources(root)
        check(); read = Path.read_text
        for path, old, new in (
            (appearance, 'jni_str!("bindRecordingWarning"), jni_sig!("(Landroid/widget/TextView;ZZ)V")',
             'jni_str!("bindRecordingWarning"), jni_sig!("(Landroid/widget/TextView;Z)V")'),
            (keep, 'public void bindRecordingWarning(android.widget.TextView, boolean, boolean);', '')):
            source = read(path); self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p:source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'bindRecordingWarning|Recording warning'): check()

    def test_recording_warning_actual_wrapper_and_measured_child_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeSettingsScreen.kt'
        win = root / gate.RENDERER_SRC / 'window.rs'
        fit = root / gate.RENDERER_SRC / 'settings.rs'
        typo = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'TextViewTypography.java'
        check = lambda paths=inputs: gate.check_recording_warning_sources(paths, root)
        check(); read = Path.read_text
        for path, old, new in (
            (app, 'flac && value.sampleFormat != PcmSampleFormat.PCM_16', 'flac'),
            (win, 'theme, "settings-recording-warning", false, enabled', 'theme, "text", false, enabled'),
            (win, 'row: env.new_global_ref(&child)?,', 'row: env.new_global_ref(parent)?,'),
            (win, 'natural_warning = Some((index, witness.cap, w, h));', 'natural_warning = Some((index, witness.cap, witness.cap, h));'),
            (fit, 'let left = if scene.rtl { width.checked_sub(side)', 'let left = if false { width.checked_sub(side)'),
            (fit, 'width.checked_sub(side.checked_mul(2).ok_or_else(bad)?).ok_or_else(bad)?.max(0)', 'width'),
            (typo, 'NativeSurfaceMaterial.INSTANCE.defaultError(dark)', 'NativeSurfaceMaterial.INSTANCE.defaultError(false)')):
            source=read(path); self.assertEqual(source.count(old),1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p:source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'Recording warning'): check()
        with self.assertRaisesRegex(ValueError,'Recording warning'): check(inputs-{app})

    def test_recording_composite_receipt_uses_final_publication(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        receipt = kt / 'NativeSettingsRecordingReceipt.kt'
        section = kt / 'NativeSettingsRecordingSection.kt'
        producer = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / 'NativeSettingsScreen.kt'
        expansion = kt / 'NativeCompressionExpansion.kt'
        check = lambda: gate.check_recording_composite_sources(inputs, root)
        check()
        read = Path.read_text
        for path, old, new in (
            (producer, 'publishCompression(this, o, ready)', 'Unit'),
            (producer, 'if (items.size < 2) return', 'if (items.isEmpty()) return'),
            (expansion, 'add(index + 1, item)', 'add(index, item)'),
            (receipt, 'ReverbRecordingSectionSpan.rowStep(step, item.id, item.kind)', '1'),
            (receipt, 'if (nextGroup != group)', 'if (true)'),
            (receipt, 'rows[rowCount * 2] = at', 'rows[rowCount * 2] = first'),
            (receipt, 'if (!ReverbRecordingSectionSpan.rowsComplete(step)) return null', 'Unit'),
            (receipt, 'rows[rowCount * 2] = end', 'rows[rowCount * 2] = first'),
            (section, 'receipt.bottom, noDividers, 0, dark', 'receipt.bottom, intArrayOf(receipt.top), 0, dark')):
            source=read(path)
            self.assertEqual(source.count(old),1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p:source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'Recording composite'): check()

    def test_recording_palette_source_owner_and_abi(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        driver = kt / 'NativeSettingsRecordingPalette.kt'
        section = kt / 'NativeSettingsRecordingSection.kt'
        surface = kt / 'NativeSettingsSectionSurface.kt'
        renderer = root / gate.RENDERER_SRC
        java = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'RendererBridge.java'
        check = lambda paths=inputs: gate.check_recording_palette_sources(paths, root)
        check()
        read = Path.read_text
        for path, old, new in (
            (driver, '!preview && attempted', 'attempted'),
            (driver, '!running || closed || preview', '!running || closed'),
            (driver, '!closed && sequence == call && receipt === captured && owns.current(captured)', '!closed'),
            (driver, 'if (sequence == call && receipt === captured && !closed)', 'if (!closed)'),
            (driver, 'running || needsSync', 'running'),
            (driver, 'if (frame !== this || closed) return', 'if (closed) return'),
            (section, 'NativeSurfaceMaterial.DIVIDER), preview = true', 'NativeSurfaceMaterial.DIVIDER), preview = false'),
            (section, 'previewInkOwner?.invalidateSurfaceInk()', 'invalidate()'),
            (surface, 'if (fillChanged) onSectionFillChanged()', 'Unit'),
            (renderer / 'window.rs', 'host.palette_serial.checked_add(1)', 'Some(0)'),
            (renderer / 'window.rs', 'serial.is_some_and(|s| s != host.palette_serial)', 'false'),
            (renderer / 'lib.rs', 'window.recording_palette_current(env, &shell, &scene, Some(serial))?;', ''),
            (java, 'int operation, long nowNanos, float scale', 'int operation, int nowNanos, float scale')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaises(ValueError): check()
        with self.assertRaisesRegex(ValueError, 'Recording palette'): check(inputs - {driver})

    def test_recording_roots_exact_java_array(self):
        # Source parser only: no modeled compile receipt or emitted descriptor claim.
        root = Path(gate.__file__).resolve().parents[1]
        bridge = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'RendererBridge.java'
        raw = bridge.read_text()
        gate.check_supplier_source(raw, gate.RENDERER)
        result = 'android.view.View[] recordingSectionRoots'
        self.assertEqual(raw.count(result), 1)
        for wrong in ('android.view.View', 'android.widget.TextView[]', 'Object[]', 'android.view.View[][]'):
            with self.subTest(result=wrong), self.assertRaisesRegex(ValueError, 'Java native declarations'):
                gate.check_supplier_source(raw.replace(result, wrong + ' recordingSectionRoots'), gate.RENDERER)
        imported = raw.replace('import android.widget.FrameLayout;', 'import android.widget.FrameLayout;\nimport android.view.View;')
        gate.check_supplier_source(imported.replace(result, 'View[] recordingSectionRoots'), gate.RENDERER)

    def test_recording_native_row_snapshot(self):
        root = Path(gate.__file__).resolve().parents[1]
        source = (root / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_recording_section_roots(source)
        for old, new in [
                ('prepared_recording_root = Some(env.new_global_ref(root)?);', 'prepared_recording_root = None;'),
                ('RecordingRowSource::Control(recording_children.len())', 'RecordingRowSource::Control(0)'),
                ('!env.is_same_object(&view, saved.as_obj())? || !env.is_same_object(&actual, parent)?', 'false'),
                ('if let Some(receipt) = &prepared_recording_section { receipt.check_rows(env, self, host)?; }', ''),
                ('views.set_element(env, i + 1, view.as_obj())?;', 'views.set_element(env, i, view.as_obj())?;'),
                ('views.set_element(env, 0, receipt.root.as_obj())?;', '')]:
            self.assertEqual(source.count(old), 1)
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'Recording'):
                gate.check_recording_section_roots(source.replace(old, new))

    def test_settings_editor_mount_and_profile(self):
        root = Path(gate.__file__).resolve().parents[1]
        renderer = (root / gate.RENDERER_SRC / 'window.rs').read_text()
        gate.check_editor_mount(renderer)
        for old, new in [('jni_str!("bindSettingsEditor")', 'jni_str!("bindEditor")'),
                         ('(Landroid/widget/EditText;I)V', '(Landroid/widget/TextView;I)V'),
                         ('if self.page.route == "settings"', 'if true')]:
            with self.subTest(change=new), self.assertRaisesRegex(ValueError, 'settings editor binding'):
                gate.check_editor_mount(renderer.replace(old, new))
        for old, new in [
                ('if in_recording { section.field_pane.as_obj() } else { self.fields_host.as_obj() }', 'self.fields_host.as_obj()'),
                ('bind_child_bounds(env, field_parent, field.view(), bounds)?;', 'bind_child_bounds(env, self.fields_host.as_obj(), field.view(), bounds)?;'),
                ('self.bridge.mount(env, field_parent, &node, move |edit| {', 'self.bridge.mount(env, self.fields_host.as_obj(), &node, move |edit| {')]:
            self.assertEqual(renderer.count(old), 1)
            with self.subTest(parent=new), self.assertRaisesRegex(ValueError, 'Recording editor parent'):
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

    def test_calibration_row_keeps_the_exact_virtual_measurement_entry(self):
        root = Path(gate.__file__).resolve().parents[1]
        rules = (root / 'app/proguard.cfg').read_text()
        gate.check_calibration_row_retention_source(rules)
        for old, new in (
            ('public long measureCalibrationRow', 'public int measureCalibrationRow'),
            ('public long measureCalibrationRow', 'public static long measureCalibrationRow'),
            ('int, int, boolean, boolean);', 'int, boolean, boolean);'),
            ('nativecomponents.reverb.ClearanceDialResources', 'nativecomponents.reverb.OtherResources'),
            ('-keepclassmembers class app.smallthingz.nativecomponents.reverb.ClearanceDialResources', ''),
        ):
            self.assertEqual(rules.count(old), 1)
            with self.subTest(edge=old), self.assertRaisesRegex(ValueError, 'calibration row JNI retention'):
                gate.check_calibration_row_retention_source(rules.replace(old, new))

    def test_calibration_row_uses_stable_localized_measurements_and_real_reservation(self):
        root = Path(gate.__file__).resolve().parents[1]
        shared = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        paths = [root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ClearanceDialBinding.kt',
                 shared / 'ClearanceDialResources.kt', shared / 'NativeCalibrationPressButton.kt',
                 root / gate.RENDERER_SRC / 'window.rs', root / gate.RENDERER_SRC / 'clearance_dial.rs']
        raw = [p.read_text() for p in paths]
        gate.check_calibration_row_measurement_sources(*raw)
        for i, old, new in (
            (0, 'R.string.common_cancel, R.string.cancel,', 'R.string.common_cancel, R.string.common_cancel,'),
            (1, 'typography, 0, 0, 0, 0)', 'typography, 1, 1, 1, 1)'),
            (1, 'cached.config == config', 'true'),
            (1, 'cached.width == actionWidth', 'true'),
            (1, 'cached.onboarding == onboarding', 'true'),
            (1, 'val icon = (20 * density).roundToInt()', 'val icon = 0'),
            (1, 'val padding = 2 * (12 * density).roundToInt()', 'val padding = 12'),
            (1, '(actionWidth - padding - icon - gap)', '(actionWidth - padding)'),
            (1, 'actionLabelHeight(label, releaseLabel, textWidth, icon, vertical)', '0'),
            (1, 'if (onboarding) onboardingCancelLabel else cancelLabel', 'cancelLabel'),
            (1, 'label.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))', 'label.measure(widthSpec, widthSpec)'),
            (1, 'action.toLong() and 0xffff_ffffL', 'action.toLong()'),
            (2, 'isSingleLine = false', 'isSingleLine = true'),
            (2, 'Gravity.CENTER_VERTICAL or Gravity.START', 'Gravity.TOP or Gravity.START'),
            (2, 'else TEXT_DIRECTION_LTR', 'else TEXT_DIRECTION_RTL'),
            (3, 'measureCalibrationRow', 'maximumLabelHeight'),
            (3, '(Landroid/widget/FrameLayout;IIZZ)J', '(Landroid/widget/FrameLayout;IZ)I'),
            (3, '(self.page.route == "onboarding").into()', 'false.into()'),
            (4, 'if width < 0', 'if width <= 0'),
            (4, 'fit_height.max(action_height)', 'fit_height'),
            (4, '(height - action_height) / 2', '0'),
            (4, 'if typed_pair.is_some() { fit_height } else { height }', 'height'),
            (4, 'if typed_pair.is_none() && extra == 0', 'if extra <= 0'),
            (4, '*bottom += extra;', '*bottom += 0;'),
        ):
            self.assertEqual(raw[i].count(old), 1)
            changed = raw.copy(); changed[i] = changed[i].replace(old, new)
            with self.subTest(source=paths[i], edge=old), self.assertRaisesRegex(ValueError, 'calibration row'):
                gate.check_calibration_row_measurement_sources(*changed)

    def test_calibration_label_typography_uses_shared_font_without_moving_content(self):
        root = Path(gate.__file__).resolve().parents[1]
        paths = [root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ClearanceDialBinding.kt',
                 root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeCalibrationPressButton.kt',
                 root / gate.SUPPLIER_ROOT / 'java' / (gate.TEXT_PORT[1:-1] + '.java'),
                 root / gate.RENDERER_SRC / 'typography.rs']
        raw = [p.read_text() for p in paths]
        gate.check_calibration_label_typography_sources(*raw)
        for i, old, new in (
            (0, 'R.string.silence_calibration_hint,\n        reverbTypography,', 'R.string.silence_calibration_hint,'),
            (1, 'private val typography: TextViewTypography?', 'private var typography: TextViewTypography?'),
            (1, 'this(closeGlyph, sampling, hint, null)', 'this(closeGlyph, sampling, hint, typography)'),
            (1, 'typography?.bindRole(button, TextViewTypography.LABEL)', 'typography?.bindClearanceLabel(button, false)'),
            (1, 'TextViewTypography.LABEL', 'TextViewTypography.BODY_SMALL'),
            (1, '!TextUtils.equals(text, item.label)', 'text != item.label'),
            (1, '        ids.bindLabel(this)\n        if (!current(pass)) return false\n        bindCancelGlyph()', '        bindCancelGlyph()'),
            (1, '        ids.bindLabel(this)\n        if (!current(pass)) return false', '        ids.bindLabel(this)'),
            (1, '        if (!retired) ids.bindLabel(this)\n', ''),
            (2, 'int paragraphDirection = token == LIBRARY_DATE_HEADER', 'int paragraphDirection = token == LABEL'),
            (3, 'Self::Label => Recipe::new(14., 20., 600, 0.1, Default, false)',
                 'Self::Label => Recipe::new(14., 20., 500, 0.1, Default, false)'),
        ):
            self.assertEqual(raw[i].count(old), 1)
            changed = raw.copy()
            changed[i] = changed[i].replace(old, new)
            with self.subTest(source=paths[i], edge=old), self.assertRaisesRegex(ValueError, 'calibration label typography'):
                gate.check_calibration_label_typography_sources(*changed)

    def test_clearance_label_typography_uses_real_port_and_both_probes(self):
        root = Path(gate.__file__).resolve().parents[1]
        shared = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        paths = [root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ClearanceDialBinding.kt',
                 shared / 'ClearanceDialResources.kt', shared / 'ClearanceDial.kt',
                 root / gate.SUPPLIER_ROOT / 'java' / (gate.TEXT_PORT[1:-1] + '.java'),
                 root / gate.RENDERER_SRC / 'typography.rs']
        raw = [p.read_text() for p in paths]
        gate.check_clearance_label_typography_sources(*raw)
        for i, old, new in (
            (0, 'SILENCE_DEFAULT_CLEARANCE_DB,\n    reverbTypography,', 'SILENCE_DEFAULT_CLEARANCE_DB,'),
            (1, 'private val typography: TextViewTypography?', 'private var typography: TextViewTypography?'),
            (1, 'maximum, defaultValue, null)', 'maximum, defaultValue, typography)'),
            (1, 'label.layoutDirection == View.LAYOUT_DIRECTION_RTL', 'false'),
            (1, '            bindValueLabel(this)\n', ''),
            (2, '        if (generation != expected) return\n        spec.bindValueLabel(label)\n',
                 '        if (generation != expected) return\n'),
            (2, '        label.layoutDirection = layoutDirection\n        spec.bindValueLabel(label)\n', ''),
            (2, '        if (generation != expected || closed) return\n', ''),
            (2, '        spec.bindValueLabel(maximumLabel)\n', ''),
            (2, '        spec.bindValueLabel(maximumLabel)\n        maximumLabel.measure(atMost, unspecified)',
                 '        maximumLabel.measure(atMost, unspecified)\n        spec.bindValueLabel(maximumLabel)'),
            (3, 'bind(view, LABEL, null, rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);',
                 'bind(view, BODY_SMALL, null, rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);'),
            (3, 'bind(view, LABEL, null, rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);',
                 'bind(view, LABEL, null, rtl ? View.TEXT_DIRECTION_LTR : View.TEXT_DIRECTION_RTL);'),
            (4, 'Self::Label => Recipe::new(14., 20., 600, 0.1, Default, false)',
                 'Self::Label => Recipe::new(14., 20., 500, 0.1, Default, false)'),
        ):
            self.assertEqual(raw[i].count(old), 1)
            changed = raw.copy()
            changed[i] = changed[i].replace(old, new)
            with self.subTest(source=paths[i], edge=old), self.assertRaisesRegex(ValueError, 'clearance label typography'):
                gate.check_clearance_label_typography_sources(*changed)

    def test_typography_terminal_line_boundary_source(self):
        root = Path(gate.__file__).resolve().parents[1]
        path = root / gate.SUPPLIER_ROOT / 'java' / (gate.TEXT_PORT[1:-1] + '.java')
        raw = path.read_text()
        gate.check_typography_terminal_line_source(raw)
        for old, new in [(' || end == 0', ''), (" || text.charAt(end - 1) == '\\n'", ''), ("text.charAt(end - 1) == '\\n'", "text.charAt(end - 1) != '\\n'")]:
            self.assertEqual(raw.count(old), 1)
            with self.subTest(edge=old), self.assertRaisesRegex(ValueError, 'typography terminal-line'):
                gate.check_typography_terminal_line_source(raw.replace(old, new))

    def test_library_header_direction_uses_existing_directed_paragraph_source(self):
        root = Path(gate.__file__).resolve().parents[1]
        path = root / gate.SUPPLIER_ROOT / 'java' / (gate.TEXT_PORT[1:-1] + '.java')
        raw = path.read_text()
        gate.check_library_header_direction_source(raw)
        for old, new in (
            ('int paragraphDirection = token == LIBRARY_DATE_HEADER', 'int paragraphDirection = true'),
            ('view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL', 'false'),
            ('? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR) : 0;',
             '? View.TEXT_DIRECTION_LTR : View.TEXT_DIRECTION_RTL) : 0;'),
            ('bind(view, token, null, paragraphDirection);', 'bind(view, token, null, 0);'),
            ('boolean recording = token == RECORDING_TITLE || paragraphDirection != 0;',
             'boolean recording = token == RECORDING_TITLE;'),
        ):
            self.assertEqual(raw.count(old), 1)
            with self.subTest(edge=old), self.assertRaisesRegex(ValueError, 'Library header'):
                gate.check_library_header_direction_source(raw.replace(old, new))

    def test_library_date_header_port(self):
        root = Path(gate.__file__).resolve().parents[1]
        paths = [root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeLibraryScreen.kt',
                 root / gate.RENDERER_SRC / 'catalog.rs', root / gate.RENDERER_SRC / 'window.rs',
                 root / gate.SUPPLIER_ROOT / 'java' / (gate.TEXT_PORT[1:-1] + '.java'),
                 root / 'native-components/platform/android/consumer-rules.pro']
        sources = [p.read_text() for p in paths]
        gate.check_library_date_header(*sources)
        name = 'measureLibraryDateHeader'
        for i, old, new in ((1, 'MeasuredParts::LibraryHeader(children[0], class)', 'MeasuredParts::Timestamp(children[0])'),
                            (1, 'rows.is_prefix_text(slot) &&', ''),
                            (2, '=> "library-recovery-header"', '=> "library-date-header"'),
                            (2, name, 'measureTimestamp'), (3, 'timestampTag, dateHeaderBinder);', 'timestampTag, timestampBinder);'),
                            (4, name, 'measureTimestamp')):
            altered = sources.copy()
            self.assertIn(old, altered[i])
            altered[i] = altered[i].replace(old, new)
            with self.subTest(source=paths[i]), self.assertRaises(ValueError):
                gate.check_library_date_header(*altered)
        blocks = dict(fixture_blocks(listener()))
        owner = gate.TEXT_PORT
        with self.assertRaisesRegex(ValueError, name):
            gate.check_dex((blocks | {owner: blocks[owner].replace(name, 'unusedDate')}).items())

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
        for owner, other in ((gate.SELECTOR_SLOTS, gate.SETTINGS_STORAGE),):
            for name, sig in gate.CURRENT_MANAGED[owner].items():
                self.assertTrue({owner[1:-1], name, sig} <= gate.lookup_literals())
                for old, new in ((owner[1:-1], other[1:-1]), ('call_static_method', 'call_method'), (sig, '()I')):
                    with self.subTest(owner=owner, method=name, change=new), self.assertRaisesRegex(ValueError, 'missing Rust static lookup'):
                        gate.check_static_lookups(renderer.replace(old, new))
            self.assertNotIn(owner, gate.EXPORTED)
            for contract in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
                self.assertNotIn(owner, gate.contract_tables(contract)[1])
                self.assertNotIn(owner[1:-1], gate.lookup_literals(contract))

    def test_capture_control_packet_order_and_bound(self):
        root = Path(gate.__file__).resolve().parents[1]
        window = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt'
        style = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeCaptureControlStyle.kt'
        rust = root / gate.RENDERER_SRC
        roster = {style, window}
        gate.check_current_capture(roster, root, window)
        java = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'RendererBridge.java'
        gate.check_supplier_source(java.read_text(), gate.RENDERER)
        gate.check_rust_signatures((rust / 'lib.rs').read_text(), gate.RENDERER, gate.CURRENT_METHODS)
        for wrong in (roster - {style}, roster | {window.with_name(style.name)}):
            with self.assertRaisesRegex(ValueError, 'selected capture control packet'):
                gate.check_current_capture(wrong, root, window)
        original = Path.read_text
        for path, old, new, count in (
                (window, 'previewCaptureMeasure.presentMeasuredCapture(content', 'captureMeasure.presentMeasuredCapture(content', 1),
                (window, 'presentScene(bytes, words, sceneHandle, sceneDark)', 'presentScene(bytes, words)', 1),
                (window, 'captureWords: IntArray? = presentMeasurementRequest(route)', 'captureWords: IntArray? = null', 2),
                (style, 'finishPresent(initialRequest)', 'finishPresent(null)', 1),
                (style, 'if (accessory == null || !accessoryFitReady(request, ticket, fit)) return null',
                 'if (accessory == null) return null', 1),
                (style, 'val admitted = accessory.admitsTerminal(first)', 'val admitted = true', 1),
                (style, '!accessory.acceptsResult(first, result)', 'false', 1),
                (style, 'present(null, fit)', 'present(null, request)', 1),
                (style, 'choices != 3', 'choices == 0', 1),
                (rust / 'window/home_readout.rs', 'r.shape == shape', 'true', 1),
                (rust / 'window/home_readout.rs', 'geometry[20] = ticket', 'geometry[20] = 0', 1),
                (window, '"home" -> captureMeasure.borrowForPresent()', '"home" -> null', 1),
                (window, 'tileGutterDp, 0, null)', 'tileGutterDp, 0, captureMeasure.borrowForPresent())', 1),
                (style, 'discardIconReceipt()\n        return words', 'discardIconReceipt()\n        return words.copyOf()', 1),
                (style, ' || phase != (if (finalized) 4 else 3)', '', 1),
                (style, 'words[ONE_HEIGHT] = one.measuredHeight', 'words[ONE_HEIGHT] = loop.measuredHeight', 1),
                (style, 'words[LOOP_HEIGHT] = -1', 'words[LOOP_HEIGHT] = 0', 1),
                (rust / 'window.rs', 'i.id.starts_with("home.capture.")', 'true', 1),
                (rust / 'window.rs', 'density, dialog, role,', 'density, dialog, None,', 1),
                (rust / 'window.rs', 'LibraryLabel::OrdinaryDuration) => Some(theme.muted)', 'LibraryLabel::OrdinaryDuration) => None', 1),
                (rust / 'window.rs', 'LibraryLabel::TrimSelected) => Some(theme.accent)', 'LibraryLabel::TrimSelected) => Some(theme.ink)', 1),
                (rust / 'window.rs', 'rename.map(|_| if enabled', 'None.map(|_| if enabled', 1),
                (rust / 'window.rs', 'self.callbacks.actions.borrow_mut().revoke_offer();', '()', 1),
                (rust / 'window.rs', '[0; 11]', '[0; 10]', 1),
                (rust / 'lib.rs', 'Some((&capture_words, capture_words.len(env)?))', 'None', 1)):
            raw = original(path)
            self.assertIn(old, raw)
            with self.subTest(file=path.name, old=old, count=count), patch.object(
                    Path, 'read_text', lambda p: (new.join(raw.rsplit(old, 1)) if count == 2 else raw.replace(old, new, 1)) if p == path else original(p)):
                with self.assertRaisesRegex(ValueError, 'capture'):
                    gate.check_current_capture(roster, root, window)

    def test_mounted_incident_detail_refit_sources(self):
        root = Path(gate.__file__).resolve().parents[1]
        window = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt'
        owner = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeIncidentDetailMeasure.kt'
        roster = {owner, window}
        rust = root / gate.RENDERER_SRC
        gate.check_current_incident_details(roster, root, window)
        java = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'RendererBridge.java'
        gate.check_supplier_source(java.read_text(), gate.RENDERER)
        gate.check_rust_signatures((rust / 'lib.rs').read_text(), gate.RENDERER, gate.CURRENT_METHODS)
        for wrong in (roster - {owner}, roster | {window.with_name(owner.name)}):
            with self.assertRaisesRegex(ValueError, 'incident measure input'):
                gate.check_current_incident_details(wrong, root, window)
        original = Path.read_text
        for path, old, new in (
                (window, 'changedHeights(visual.items, content, geometry)', 'changedHeights(items, content, geometry)'),
                (window, 'changedHeights(items, checkNotNull(contentHost), geometry)', 'changedHeights(items, content, geometry)'),
                (window, 'if (heights != null) geometry = RendererBridge.refitIncidentDetails(', 'if (heights != null) RendererBridge.refitIncidentDetails('),
                (window, 'refitIncidentDetails(\n                    temporary', 'refitIncidentDetails(\n                    handle'),
                (owner, 'getChildAt(first + index)', 'getChildAt(first + slot)'),
                (owner, 'geometry[offset + 3].toLong() - geometry[offset + 1]', 'geometry[offset + 4].toLong() - geometry[offset + 2]'),
                (owner, 'heights[slot] = height', 'heights[0] = height'),
                (rust / 'lib.rs', 'None, capture, None, None, request', 'None, None, capture, None, request'),
                (rust / 'lib.rs', 'prior,&trim_metrics)),None,None', 'prior,&trim_metrics)),None,Some(&heights)'),
                (rust / 'lib.rs', 'None, None, Some(&heights)', 'None, Some(&heights), None'),
                (owner, 'tag == GROUP_FIT || tag == DAY_FIT', 'tag == DAY_FIT'),
                (owner, 'tag == DAY_FIT && day(item)', 'tag != 0 && day(item)'),
                (window, 'intArrayOf(INCIDENT_DAY_HEADING_FIT)', 'intArrayOf(INCIDENT_HEADING_FIT)'),
                (owner, 'maxOf(headingFloor, text.measuredHeight)', 'text.measuredHeight'),
                (owner, 'if (tagged) heights[priorSlot++] = tag', 'if (tagged) heights[priorSlot++] = 0'),
                (window, 'offset == geometry.lastIndex', 'true'),
                (rust / 'window.rs', 'prior_incident.filter(|(_, old)| *old == metrics)', 'prior_incident'),
                (rust / 'window.rs', 'if !counts.accepts_len(len, offered)', 'if len == 0'),
                (rust / 'window.rs', 'tag == crate::incidents::DAY_FIT && crate::incidents::day_heading(item)', 'crate::incidents::day_heading(item)'),
                (rust / 'incidents.rs', 'packet.first().copied() != offered', 'false'),
                (rust / 'incidents.rs', 'i32::try_from(bottom)', 'i32::try_from(top)'),
                (rust / 'incidents.rs', 'previous >= *index', 'previous > *index'),
                (rust / 'incidents.rs', 'filter(|h| *h >= 0)', 'filter(|_| true)')):
            raw = original(path)
            self.assertIn(old, raw)
            with self.subTest(path=path.name, old=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new, 1) if p == path else original(p)):
                with self.assertRaisesRegex(ValueError, 'incident'):
                    gate.check_current_incident_details(roster, root, window)

    def test_incident_heights_use_managed_window_receiver(self):
        name = 'incidentDetailHeights'
        window = '@Keep private fun incidentDetailHeights(): IntArray = detailHeights'
        rust = 'env.call_method(self.callbacks.owner.as_obj(), jni_str!("incidentDetailHeights"), jni_sig!("()[I"), &[])'
        gate.check_incident_lookup(window, rust)
        for broken in (rust.replace('.owner.', '.dialog.'), rust.replace('()[I', '()[J')):
            with self.assertRaisesRegex(ValueError, name):
                gate.check_incident_lookup(window, broken)
        self.assertIn(name, gate.lookup_literals(gate.INCIDENT_CAPTURE))
        self.assertNotIn(name, gate.lookup_literals())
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

    def test_home_body_renderer_sources(self):
        root = Path(gate.__file__).resolve().parents[1]
        self.receipts()
        java = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        gate.check_home_body_renderer(java, root)
        owner, = (p for p in java if p.name == 'HomeRangeBackBody.java')
        pose, = (p for p in java if p.name == 'HomeRangePose.java')
        painter, = (p for p in java if p.name == 'HomeRangeBodyPainter.java')
        with self.assertRaisesRegex(ValueError, 'missing or shadowed HomeRangeBodyPainter'):
            gate.check_home_body_renderer(java - {painter}, root)
        with self.assertRaisesRegex(ValueError, 'missing or shadowed HomeRangePose'):
            gate.check_home_body_renderer(java - {pose}, root)
        with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
            gate.check_home_body_renderer(java - {owner}, root)
        read = Path.read_text
        for path, old, new, diagnostic in ((owner, 'float start, float end', 'double start, float end', 'Java native declarations'),
                (owner, 'if (id != 0) drop(id);', 'id = 0;', 'disconnected Home body lease'),
                (owner, 'emphasisColor, coarseBuilt, detailBuilt, detailAvailable, coarseFront, detailFront, phase);', 'emphasisColor, coarseBuilt, detail.length, detailAvailable, coarseFront, detailFront, phase);', 'disconnected Home body lease'),
                (root / gate.RENDERER_SRC / 'range/home_back_body.rs', 'b, detail_built, detail_available', 'b, m as i32, true', 'accepted progressive frame'),
                (root / gate.RENDERER_SRC / 'range/home_back_body.rs', '|| coarse_built as usize > n || detail_built as usize > m', '', 'accepted progressive frame'),
                (root / gate.RENDERER_SRC / 'range/home_back_body.rs', 'id: i64, morph: f32', 'id: i32, morph: f32', 'incompatible Rust signatures')):
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    gate.check_home_body_renderer(java, root)
        native = root / gate.RENDERER_SRC / 'range/home_back_body.rs'
        for path, old, new, diagnostic in (
                (owner, 'lastMorph = Float.NaN;\n        long id = handle;', 'long id = handle;', 'Home body lease'),
                (native, 'PreparedWaveform::Empty => 1', 'PreparedWaveform::Empty => 0', 'Home contour copy-out'),
                (native, 'Rc::ptr_eq(v, &owner)', 'true', 'Home contour copy-out'),
                (native, 'output.len(env)? != 512', 'output.len(env)? < 1', 'Home contour copy-out'),
                (painter, ' | Paint.DITHER_FLAG', '', 'Home Android contour painter'),
                (painter, 'if (kind == 1) return;', 'if (kind == 0) return;', 'Home Android contour painter'),
                (painter, 'path.lineTo(width * i / denominator, center + amplitudes[offset + i]);', 'path.lineTo(width, center);', 'Home Android contour painter'),
                (painter, '.24f), alpha(body, .32f)', '.24f), alpha(body, .30f)', 'Home Android material'),
                (painter, 'Math.min(detailFront, coarseFront)', 'detailFront', 'Home Android material'),
                (painter, 'Math.rint(fraction * 255f)', 'Math.round(fraction * 255f)', 'Home Android material'),
                (painter, 'restore(canvas, selectedSave, selectedFailure);', 'restore(canvas, selectedSave, null);', 'Home Canvas failure restoration')):
            self.assertIn(old, read(path))
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    gate.check_home_body_renderer(java, root)
        self.assertEqual(gate.CURRENT_EXPORTS[gate.HOME_BODY], {'open': '([F[FFFIIFIIIIIZFFF)J', 'paint': '(JF[F)I', 'drop': '(J)V'})
        self.assertIn(gate.HOME_BODY, gate.library_owners(gate.RENDERER_LIB, 'current'))
        self.assertNotIn(gate.HOME_BODY, gate.library_owners(gate.MOVE_LIB, 'current'))
        prefix = 'Java_' + gate.HOME_BODY[1:-1].replace('/', '_') + '_'
        for name in gate.HOME_BODY_ABI:
            wrong_dso = {gate.MOVE_LIB: "Symbol table '.dynsym'\nDynamic section at offset 0\n"
                         + '1: 0 8 FUNC GLOBAL DEFAULT 12 ' + prefix + name}
            with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + prefix + name):
                gate.check_surface_linkage('fixture', wrong_dso)
        for profile in (gate.CAPTURE, gate.STATIC_SHIM_CAPTURE, *gate.CAPTURE_IDENTITIES):
            self.assertNotIn(gate.HOME_BODY, gate.contract_tables(profile)[0])

    def test_onboarding_back_preview_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        read = Path.read_text
        for java, task, owners in ((False, 'Kotlin', ('NativeOnboardingBack.kt',)),
                                   (True, 'JavaWithJavac', ('NativeOnboardingPreviewText.java', 'NativeOnboardingPreviewLayers.java'))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            selected = {p.name: p for p in paths}
            check = lambda inputs: gate.check_onboarding_back_sources(inputs, root, java=java)
            check(paths)
            for name in owners:
                for wrong in (paths - {selected[name]}, paths | {(app / name).with_suffix('.kt')}):
                    with self.assertRaisesRegex(ValueError, 'back-preview'):
                        check(wrong)
            mutations = ((owners[0], 'child.setAccessibilityDelegate(this)'), (owners[0], 'layers = projection.current()'),
                         (owners[1], 'requireNonNull(foreground, "foreground")')) if java else (
                ('MainActivity.kt', 'NativeOnboardingBack(screen, renderer::mountedOnboardingPager)'),
                ('NativeReverbWindow.kt', 'it.hasWindowFocus() && it.pager.width > 0'),
                ('NativeOnboardingPagerHost.kt', 'previewText.bind(content)'),
                ('NativeOnboardingPagerHost.kt', 'it.preview === viewport'),
                ('NativeOnboardingScreen.kt', 'commit && ownsBackPhase(phase)'))
            for name, edge in mutations:
                path = selected[name]
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected back-preview edge'):
                        check(paths)

    def test_wav_header_selected_producers(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, names in ((True, 'JavaWithJavac', ('WavEncoding.java', 'WavPayloadWriter.java')),
                (False, 'Kotlin', ('RecorderPreferences.kt', 'WavAudioFileWriter.kt', 'DurableSaveCoordinator.kt'))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            selected = {p.name: p for p in paths}
            check = lambda inputs: gate.check_wav_header_sources(inputs, root, java=java)
            check(paths)
            for name in names:
                for wrong in (paths - {selected[name]}, paths | {self.root / name}):
                    with self.assertRaisesRegex(ValueError, 'WAV'):
                        check(wrong)
            if java:
                writer = selected['WavPayloadWriter.java']
                mutations = (
                    (writer, 'output.write(buffer) <= 0', 'output.write(buffer) < 0'),
                    (writer, 'payloadWriteFailure = primary;', 'payloadWriteFailure = null;'),
                    (writer, 'writeHeader(totalSampleBytesWritten);', 'writeHeader(0);'),
                    (writer, 'finalizedDigest = digest.digest();', 'finalizedDigest = new byte[0];'),
                    (writer, 'protected final void finishWav()', 'protected final synchronized void finishWav()'))
            else:
                coordinator = selected['DurableSaveCoordinator.kt']
                mutations = (
                    (coordinator, 'request.sampleFormat.wavEncoding.validatedHeaderSize(request.sampleRate, request.channelCount, 0L)', 'request.sampleFormat.wavEncoding.headerSize'),
                    (coordinator, 'val headerSize = format.wavEncoding.validatedHeaderSize(request.sampleRate, request.channelCount, 0L)', 'val headerSize = format.wavEncoding.headerSize'),
                    (selected['WavAudioFileWriter.kt'], '@Synchronized\n    override fun write(', 'override fun write('),
                    (selected['WavAudioFileWriter.kt'], '= finishWav()', '= worker.finishWav()'),
                    (coordinator, 'readFully(header)', 'readFully(ByteArray(header.size))'),
                    (coordinator, '!header.contentEquals(', 'false && !header.contentEquals('))
            for path, old, new in mutations:
                original = read(path)
                self.assertEqual(original.count(old), 1, old)
                with self.subTest(edge=old), patch.object(Path, 'read_text',
                        lambda p: original.replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'WAV header edge'):
                        check(paths)

    def test_library_row_intent_selected_and_live(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        for java, task, name in ((False, 'Kotlin', 'NativeLibraryScreen.kt'), (True, 'JavaWithJavac', 'LibraryRowGesture.java')):
            inputs = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            check = lambda paths: gate.check_library_row_intent(paths, root, java=java)
            check(inputs)
            path, = (p for p in inputs if p.name == name)
            for wrong in (inputs - {path}, inputs | {app / 'NativeLibraryRowGesture.kt'}, inputs | {app / 'LibraryRowGesture.java'}):
                with self.assertRaisesRegex(ValueError, 'row intent'):
                    check(wrong)
            if not java:
                read = Path.read_text
                text = read(path)
                edge = 'LibraryRowGesture.resolve(gesture, marked.isNotEmpty())'
                self.assertIn(edge, text)
                # The supplier symbol still appears, but its answer cannot reach live dispatch.
                dead = text.replace(edge, 'null.also { ' + edge + ' }')
                with patch.object(Path, 'read_text', lambda p: dead if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected live row intent'):
                        check(inputs)

    def test_home_timeline_actual_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in paths}
        check = lambda inputs: gate.check_home_timeline_sources(inputs, root)
        check(paths)
        leaf = selected['NativeHomeTimelineControls.kt']
        old = selected['NativeReverbWindow.kt'].with_name(leaf.name)
        for wrong in (paths - {leaf}, paths - {leaf} | {old}, paths | {old}, paths - {selected['NativeHomeRangeContent.kt']}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed Home timeline'):
                check(wrong)
        read = Path.read_text
        for name, edge in (
                ('NativeHomeRangeContent.kt', 'NativeHomeTimelineControls(view, durationSeconds,'),
                ('NativeHomeRangeContent.kt', 'edit = input::editEndpoint'),
                ('NativeHomeRangeContent.kt', 'laterLabelId = R.string.range_endpoint_later'),
                ('NativeHomeTimelineControls.kt', 'place(view, wave.left'),
                ('NativeReverbWindow.kt', 'controls?.mount(parent, timeline)'),
                ('NativeReverbWindow.kt', '.waveformBounds(slot, view.resources.displayMetrics.density)'),
                ('NativeReverbWindow.kt', 'controls?.unmount()')):
            path = selected[name]
            self.assertIn(edge, read(path))
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'missing Home timeline edge'):
                    check(paths)

    def test_onboarding_pager_real_frame_route(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        read = Path.read_text
        for java, task, owners in ((False, 'Kotlin', ('NativeOnboardingPagerViewport.kt', 'NativeOnboardingPagerReveal.kt')),
                                   (True, 'JavaWithJavac', ('NativeOnboardingPagerMotion.java', 'ReverbDurationScale.java', 'OnboardingPagerEdges.java',
                                                           'OnboardingPagerPointer.java', 'OnboardingPagerTouchInput.java', 'OnboardingPagerVelocity.java'))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            check = lambda selected: gate.check_onboarding_pager_sources(selected, root, java=java)
            check(paths)
            if not java:
                gate.check_onboarding_accessibility_sources(paths, root)  # same actual supplier viewport marker
            selected = {p.name: p for p in paths}
            for name in owners:
                old = (app / name).with_suffix('.kt')
                for wrong in (paths - {selected[name]}, paths | {old}, paths - {selected[name]} | {old}):
                    with self.assertRaisesRegex(ValueError, 'pager'):
                        check(wrong)
            if not java:
                with self.assertRaisesRegex(ValueError, 'pager motion'):
                    check(paths | {app / 'NativeOnboardingPagerMotion.kt'})
            mutations = ((owners[0], 'consumeLogicalDelta.consume(delta)'),
                         (owners[1], 'Build.VERSION.SDK_INT >= 33'), (owners[1], 'Settings.Global.ANIMATOR_DURATION_SCALE, 1f'),
                         (owners[2], 'canvas.drawRenderNode(node)'), (owners[3], 'liftedId != id'),
                         (owners[4], 'event.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE'), (owners[4], 'event.getHistoricalX(index, h)'), (owners[5], 'fit.slope(used)')) if java else (
                ('NativeOnboardingScreen.kt', 'collectActions = index == publicationStep'),
                ('NativeOnboardingScreen.kt', 'motionTarget = target'),
                ('NativeOnboardingScreen.kt', 'NativeFormEntries(title, NativePage, collectActions)'),
                (owners[0], 'ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()'),
                (owners[0], 'super.dispatchTouchEvent(event) else dispatchPagerTouch(event)'),
                (owners[0], 'return super.onInterceptTouchEvent(event)'), (owners[0], 'return super.onTouchEvent(event)'),
                (owners[0], 'abs(dx) < slop'), (owners[0], 'else if (pointer.moved())'),
                (owners[0], '!pointer.canFlingAt(event.eventTime)'), (owners[0], 'touch.sample(event, index, true)'), (owners[0], 'if (next >= 0) pointer.handOff('),
                (owners[0], 'edges.scroll(direction * deltaPx, true)'), (owners[0], 'current.onPosition(nextPage'),
                ('NativeOnboardingPagerHost.kt', 'next.onPosition(page, offset, moving, visible, target)'), (owners[0], 'model = null'))
            for name, edge in mutations:
                path = selected[name]
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'missing pager edge'):
                        check(paths)
            if not java:
                gate.check_onboarding_accessibility_sources(paths, root)  # same actual supplier viewport marker

    def test_onboarding_accessibility_origin(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        read = Path.read_text
        for java, task, names in (
                (False, 'Kotlin', ('NativeReverbWindow.kt', 'NativeOnboardingPagerHost.kt', 'NativeOnboardingPagerViewport.kt')),
                (True, 'JavaWithJavac', ('NativeOnboardingRowAccessibility.java',))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            selected = {p.name: p for p in paths}
            check = lambda inputs: gate.check_onboarding_accessibility_sources(inputs, root, java=java)
            check(paths)
            for name in names:
                for wrong in (paths - {selected[name]}, paths | {app / 'shadow' / name}):
                    with self.subTest(task=task, name=name), self.assertRaisesRegex(ValueError, 'onboarding accessibility'):
                        check(wrong)
            with self.assertRaisesRegex(ValueError, 'onboarding accessibility'):
                check(paths | {app / 'NativeOnboardingRowAccessibility.kt'})
            mutations = (('NativeOnboardingRowAccessibility.java', 'super.onInitializeAccessibilityNodeInfo'),) if java else (
                ('NativeReverbWindow.kt', 'onboardingKeys?.let'), ('NativeReverbWindow.kt', 'NativeOnboardingRowAccessibility.INSTANCE'),
                ('NativeOnboardingPagerHost.kt', 'NativeOnboardingRowAccessibility.PagerHost'),
                ('NativeOnboardingPagerViewport.kt', 'NativeOnboardingRowAccessibility.PagerViewport'))
            for name, old in mutations:
                path = selected[name]
                self.assertIn(old, read(path))
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, 'wrong') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'onboarding accessibility'):
                        check(paths)

    def test_incident_gesture_mounted_source(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        check = lambda selected: gate.check_incident_gesture_sources(selected, root)
        check(paths)
        selected = {p.name: p for p in paths}
        window = selected['NativeReverbWindow.kt']
        leaf = selected['NativeIncidentGestures.kt']
        for wrong in (paths - {leaf}, paths | {window.with_name(leaf.name)}, paths - {leaf} | {window.with_name(leaf.name)},
                      paths - {window}, paths - {selected['NativeScreen.kt']}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed incident'):
                check(wrong)
        read = Path.read_text
        for path, old, occurrence in (
                (selected['NativeScreen.kt'], ', IncidentGestureItem', 0),
                (window, 'bindIncidentGestures(controls)', 0),
                (leaf, 'selecting || !item.id.startsWith("row.")', 0),
                (window, 'currentPublication() && incidentOccurrenceMenuAllowed()', 0),
                (window, 'value != "context.open" || incidentOccurrenceMenuAllowed()', 0),
                (window, 'items === published', 0),
                (window, 'incidentFrame?.let(NativeIncidentGestures::clear)', 0),
                (window, 'incidentFrame?.let(NativeIncidentGestures::clear)', 1)):
            parts = read(path).split(old)
            self.assertGreater(len(parts), occurrence + 1)
            changed = old.join(parts[:occurrence + 1]) + 'wrong' + old.join(parts[occurrence + 1:])
            with self.subTest(edge=old, occurrence=occurrence), patch.object(Path, 'read_text', lambda p: changed if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'physical incident gesture|item port|window route'):
                    check(paths)

    def test_action_focus_origin_and_window(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, name, edge in (
                (False, 'Kotlin', 'NativeReverbWindow.kt', 'updating && !drawingPreview && view is android.widget.Button'),
                (True, 'JavaWithJavac', 'NativeWindowActionFocus.java', 'button.setOnKeyListener(next)')):
            inputs = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            path, = (p for p in inputs if p.name == name)
            check = lambda paths: gate.check_action_focus_sources(paths, root, java=java)
            check(inputs)
            old = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeWindowActionFocus.kt'
            for wrong in (inputs - {path}, inputs | {old}, inputs - {path} | {old.with_suffix('.java')}):
                with self.assertRaisesRegex(ValueError, 'missing.*action-focus'):
                    check(wrong)
            self.assertIn(edge, read(path))
            with patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'missing action-focus edge'):
                    check(inputs)

    def test_catalog_mounted_source_selection(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, names, mutations in (
                (False, 'Kotlin', ('NativeCatalogScrollView.kt', 'NativeLibraryReveal.kt', 'NativeLibraryPanelViewport.kt'),
                 (('NativeLibraryReveal.kt', 'if (!canPlace())', 'if (false)'),
                  ('NativeReverbWindow.kt', 'bind(viewport, items, geometry, editor)', 'bind(viewport, emptyList(), geometry, editor)'),
                  ('NativeReverbWindow.kt', 'host.addView(viewport, 0,', 'host.addView(dummy, 0,'),
                  ('NativeLibraryPanelViewport.kt', ': NativeCatalogScrollView(context)', ': ShadowScrollView(context)'))),
                (True, 'JavaWithJavac', ('NativeCatalogScrollMotion.java', 'CatalogScrollMotionJni.java', 'DetailRevealGeometry.java'),
                 (('NativeCatalogScrollMotion.java', 'CatalogScrollMotionJni.sample(', 'dummy('),))):
            paths = {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
            selected = {p.name: p for p in paths}
            def check(inputs):
                gate.check_catalog_sources(inputs, root, java=java)
            check(paths)
            for name in names:
                other = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/shadow' / name
                for wrong in (paths - {selected[name]}, paths | {other}, paths - {selected[name]} | {other}):
                    with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing or shadowed Catalog'):
                        check(wrong)
            for name, old, new in mutations:
                path = selected[name]
                self.assertIn(old, read(path))
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'missing Catalog edge'):
                        check(paths)

    def test_home_root_geometry_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in inputs}
        check = lambda: gate.check_home_transition_sources(inputs, root, selected['NativeReverbWindow.kt'])
        check()
        read = Path.read_text
        for name, old, new in (
                ('MainActivity.kt', 'rangeGeometryRoot = outer', 'rangeGeometryRoot = root'),
                ('NativeBlobBinding.kt', 'HomeRangeRootGeometry.Capture.from(blob, it) }', 'HomeRangeRootGeometry.Capture.from(blob, it) ?: return null }'),
                ('HomeRangeRootGeometry.kt', 'node.matrix.mapRect(bounds)', 'Unit'),
                ('HomeRangeRootGeometry.kt', '!toRoot(view, host, localToHost)', '!toRoot(view, root, localToHost)'),
                ('HomeRangeRootGeometry.kt', 'localToHost.postTranslate(host.scrollX.toFloat(), host.scrollY.toFloat())', 'Unit'),
                ('HomeRangeRootGeometry.kt', 'localBounds.width() * .5f, localBounds.height() * .5f', 'target.width() * .5f, target.height() * .5f'),
                ('NativeHomeRangeBackMotion.kt', 'if (!available()) { bodyFailed(this, epoch); return }', 'if (!available()) return'),
                ('NativeHomeRangeBackMotion.kt', 'canvas.restoreToCount(saved)', 'Unit')):
            path = selected[name]
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path,'read_text',lambda p: source.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError,'transition edge|Home body'):
                    check()
        with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
            gate.check_home_transition_sources(inputs - {selected['HomeRangeRootGeometry.kt']}, root, selected['NativeReverbWindow.kt'])

    def test_home_transition_physical_body(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in paths}
        window = selected['NativeReverbWindow.kt']
        check = lambda: gate.check_home_transition_sources(paths, root, window)
        check()
        read = Path.read_text
        for name, old, new in (
                ('MainActivity.kt', ', home::acquireRangeBackBody', ''),
                ('NativeHomeRangeBack.kt', 'if (view is NativeLibraryRangeView)', 'if (false)'),
                ('NativeLibraryRangeView.kt', 'HomeRangeBackBody.acquireFrame(drawn.coarse, drawn.detail', 'HomeRangeBackBody.acquireFrame(null, null'),
                ('NativeLibraryRangeView.kt', 'drawn.primary = libraryPrimary\n        drawn.track = libraryTrack\n        drawn.emphasis = libraryEmphasis', 'drawn.primary = libraryPrimary\n        drawn.track = libraryTrack\n        drawn.emphasis = libraryMarker'),
                ('NativeHomeRangeContent.kt', 'body.draw(canvas, bounds, morph)', 'true'),
                ('NativeHomeRangeContent.kt', 'homeRangeBackMorph(1f - raw)) ?: return null', 'homeRangeBackMorph(1f - raw)) ?: return dummyLease'),
                ('NativeHomeRangeOpening.kt', 'PathInterpolator(.4f, 0f, .2f, 1f)', 'android.view.animation.LinearInterpolator()'),
                ('NativeHomeRangeOpening.kt', 'captured.root as? ViewGroup', 'target.rootView as? ViewGroup'),
                ('NativeHomeRangeOpening.kt', 'visual >= .96f', 'visual >= .90f'),
                ('NativeHomeRangeOpening.kt', 'view.drawHomeOpeningBody(canvas, this, a, morph, w, h, density)', '0L'),
                ('NativeHomeRangeOpening.kt', 'if (stamp < 0) decline(this)', 'Unit'),
                ('NativeHomeRangeOpening.kt', 'val previous = animation\n        val shape = body ?: return', 'val previous = animation\n        val shape = checkNotNull(body)'),
                ('NativeHomeRangeOpening.kt', 'if (handBack) requestSamples()', 'Unit'),
                ('NativeLibraryRangeView.kt', 'if (drawn != null && drawn.opening === owner) drawn.valid = false', 'Unit'),
                ('NativeLibraryRangeView.kt', '!closed && drawn.valid && homeDrawn === drawn', '!closed && homeDrawn === drawn'),
                ('NativeLibraryRangeView.kt', '}, morph, rootPose = true)', '}, morph)'),
                ('NativeHomeRangeBackMotion.kt', 'heldVisual = old.visual', 'heldVisual = homeRangeBackMorph(old.visual)'),
                ('NativeHomeRangeBackMotion.kt', 'acquire(nextAnchor) ?: return false', 'acquire(nextAnchor) ?: return start(view, source, raw)'),
                ('NativeHomeRangeBackMotion.kt', 'if (bodyEpoch == epoch && frame == null) complete()', 'complete()'),
                ('NativeHomeRangeBackMotion.kt', 'if (!body.layer.draw(canvas, rect, morph, cx, cy, w, height, liveAlpha)) {',
                 'canvas.drawPicture(checkNotNull(picture), rect)')):
            path = selected[name]
            self.assertEqual(read(path).count(old), 1)
            with self.subTest(change=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Home body|transition edge'):
                    check()

    def test_selected_home_transition_path(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in inputs}
        window = selected['NativeReverbWindow.kt']
        check = lambda paths: gate.check_home_transition_sources(paths, root, window)
        check(inputs)
        for name in ('NativeHomeRangeOpening.kt', 'NativeHomeRangeBackMotion.kt', 'NativeHomeRangeBack.kt'):
            for wrong in (inputs - {selected[name]}, inputs | {window.with_name(name)}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed selected'):
                    check(wrong)
        read = Path.read_text
        for name, edge in (('NativeHomeScreen.kt', 'content.openFrom(d.openingSource)'),
                           ('NativeHomeRangeBack.kt', 'if (active != null) motion.progress(raw)'),
                           ('MainActivity.kt', 'release { homeRangeBack?.clear() }'),
                           ('NativeHomeRangeBackMotion.kt', 'current.body.layer.close()')):
            with self.subTest(name=name), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == selected[name] else read(p)):
                with self.assertRaisesRegex(ValueError, 'missing transition edge'):
                    check(inputs)

    def test_selected_waveform_input_route(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in paths if p.name == 'NativeReverbWindow.kt')
        leaf, = (p for p in paths if p.name == 'NativeLibraryWaveformInput.kt')
        check = lambda selected: gate.check_waveform_input_sources(selected, root, window)
        check(paths)
        old = window.with_name(leaf.name)
        for wrong in (paths - {leaf}, paths - {leaf} | {old}, paths | {old}, paths - {gate.range_view_source(root)}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed selected'):
                check(wrong)
        read = Path.read_text
        for path, edge, diagnostic in ((gate.range_view_source(root), 'trimCardInsetPx = pixels', 'placed card inset'),
                (gate.range_view_source(root), 'return it.touch(event)', 'mounted waveform input'),
                (gate.range_view_source(root), 'it.cancel(); return', 'mounted waveform input'),
                (gate.range_view_source(root), 'waveformInput?.detachHalo()', 'mounted waveform input'),
                (leaf, 'return view.dispatchTouchEvent(local)', 'supplier input halo')):
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, '') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    check(paths)

    def test_library_waveform_current_abi(self):
        owner = gate.MIGRATED[gate.RANGE]
        self.assertEqual('(JII[F)I', gate.CURRENT_EXPORTS[owner]['prepareBody'])
        self.assertEqual('(JIIFIII)Ljava/nio/ByteBuffer;', gate.CURRENT_EXPORTS[owner]['libraryBody'])
        self.assertEqual('(JIIFII)Ljava/nio/ByteBuffer;', gate.CURRENT_EXPORTS[owner]['body'])
        blocks = dict(fixture_blocks(listener()))
        gate.check_dex(blocks.items())
        for cls, old, new in ((owner, "'prepareBody'", "'unusedBody'"),
                              ('Lfixture/LibraryPaint;', '.prepareBody:', '.body:'),
                              ('Lfixture/LibraryPaint;', 'invoke-virtual/range', 'invoke-static/range')):
            self.assertIn(old, blocks[cls])
            with self.assertRaises(ValueError):
                gate.check_dex((k, v.replace(old, new) if k == cls else v) for k, v in blocks.items())
        lib = self.root / gate.RENDERER_LIB
        lib.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        symbols = {'Java_' + cls[1:-1].replace('/', '_') + '_' + name
                   for cls in gate.library_owners(lib.name, 'current') for name in gate.CURRENT_EXPORTS[cls]}
        new = 'Java_app_smallthingz_nativecomponents_reverb_RangeLayers_prepareBody'
        with self.assertRaisesRegex(ValueError, 'missing JNI export ' + new):
            gate.check_library(lib, 'x86_64', report='\n'.join('FUNC GLOBAL DEFAULT 1 ' + n for n in symbols - {new}))

        misplaced = "Symbol table '.dynsym'\nDynamic section at offset 0\n1: 0 8 FUNC GLOBAL DEFAULT 12 " + new
        with self.assertRaisesRegex(ValueError, 'unexpected JNI definition'):
            gate.check_surface_linkage('fixture', {gate.MOVE_LIB: misplaced})

    def test_range_waveform_owned_samples(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, name, changes in (
                (False, 'Kotlin', 'NativeLibraryRangeView', (
                    ('NativeHomeRangeContent', 'R.string.range_export_duration', 'R.string.close'),
                    ('NativeLibraryRange', 'R.id.native_home_timeline_controls', '0'),
                    ('NativeLibraryRangeView', 'ReverbNativeLibraries.loadRenderer()', ''),
                    ('NativeLibraryRangeView', 'retain(lastDetail, detail)', 'retain(lastCoarse, coarse)'),
                    ('NativeLibraryRangeView', 'detailBuiltCount != detailBuilt', 'false'),
                    ('NativeLibraryRangeView', 'checkNotNull(lastDetail)', 'checkNotNull(lastCoarse)'),
                    ('NativeReverbWindow', 'wave.setLibraryPalette(dark)', 'wave.setLibraryPalette(!dark)'),
                    ('NativeLibraryRangeView', 'val paletteChanged = !libraryPaletteValid', 'val paletteChanged = libraryPaletteValid'),
                    ('NativeLibraryRangeView', 'libraryPrimary, libraryTrack, libraryEmphasis', 'libraryPrimary, libraryEmphasis, libraryTrack'),
                    ('NativeLibraryRangeView', 'sampledAt, libraryMarker)', 'sampledAt, libraryTrack)'),
                    ('NativeLibraryRangeView', 'layers.prepareBody(handle, w, h, words)', '0'))),
                (True, 'JavaWithJavac', 'WaveformSampleCopies', (
                    ('WaveformSampleCopies', 'floatToRawIntBits', 'floatToIntBits'),
                    ('WaveformSampleCopies', 'return incoming.clone();', 'return incoming;')))):
            inputs = {Path(p) for p in json.loads(read(self.root / ('executed-compileRelease' + suffix + '.json')))['inputFiles']}
            check = lambda selected: gate.check_range_waveform_sources(selected, root, java=java)
            check(inputs)
            owner, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {owner}, inputs | {self.root / owner.name}):
                with self.assertRaisesRegex(ValueError, 'wrong selected range waveform'):
                    check(wrong)
            for stem, edge, mutation in changes:
                path, = (p for p in inputs if p.stem == stem)
                raw = read(path)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(edge, mutation) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected range waveform'):
                        check(inputs)

    def test_live_waveform_geometry_publication_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        java = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseJavaWithJavac.json'))['inputFiles']}
        view, = (p for p in inputs if p.name == 'NativeLibraryRangeView.kt')
        native = root / gate.RENDERER_SRC / 'range.rs'
        painter, = (p for p in java if p.name == 'HomeRangeBodyPainter.java')
        checks = lambda: (gate.check_range_waveform_sources(inputs, root), gate.check_range_waveform_sources(java, root, java=True), gate.check_home_body_renderer(java, root))
        checks()
        for path, old, new in (
                (view, 'if (value && bodyRevision < Long.MAX_VALUE) bodyRevision++', 'if (value) bodyRevision = 0'),
                (view, 'closed || drawingBody || width', 'closed || width'),
                (view, 'if (painter.canRecord()) painter.recordLive() else null', 'painter.recordLive()'),
                (view, 'if (bodyDirty || painter !== retained)', 'if (bodyDirty || painter !== retained || picture == null)'),
                (view, 'bodyPicture = recorded', 'bodyPicture = picture'),
                (view, 'if (!currentBody(pass, w, h, density)) return', 'if (closed) return'),
                (native, 'self.body_revision.checked_add(1)?', 'self.body_revision.wrapping_add(1)'),
                (native, 'self.detail_available = detail_available;', 'self.detail_available = self.has_waveform;'),
                (native, 'model.body_revision == revision', 'true'),
                (native, 'let _ = self.advance_body_revision(); // Legacy raster also updates the shared prepared geometry.', ''),
                (native, 'frame.wobble_phase_seconds.to_bits() == phase.to_bits()', 'true'),
                (painter, 'if (!validLive(next, words)) return false;', ''),
                (painter, 'preparePath(next, words, 7);', 'preparePath(next, words, 0);'),
                (painter, 'else shader(canvas, unresolved, 1f);', 'else solid(body);'),
                (painter, 'picture.endRecording();', 'picture.getWidth();')):
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaises(ValueError): checks()

    def test_home_progressive_publication_and_frozen_frame_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in inputs}
        check = lambda: gate.check_range_waveform_sources(inputs, root)
        check()
        read = Path.read_text
        producer = root / 'native-components/app/reverb/android-coroutines/kotlin' / gate.SUPPLIER[1:-1] / 'ProgressiveWaveform.kt'
        for path, old, new in (
                (producer, 'worker.await()', ''),
                (producer, 'currentCoroutineContext().ensureActive()\n            onPassFinished(pass)', 'onPassFinished(pass)'),
                (selected['NativeHomeWaveformReader.kt'], 'onPassFinished = { pass ->', 'onPassStarted = { pass ->'),
                (selected['NativeHomeWaveformReader.kt'], 'owner.ensureActive()\n                onSnapshot', 'onSnapshot'),
                (selected['NativeHomeRangeContent.kt'], 'reading === attempt', 'true'),
                (selected['NativeHomeRangeContent.kt'], 'CoroutineStart.LAZY', 'CoroutineStart.DEFAULT'),
                (selected['NativeLibraryRangeView.kt'], 'layers.homeMotion(handle, homeMorph, revealCoarse, revealDetail, revealPhase)', 'layers.motion(handle, homeMorph, revealCoarse, revealDetail, revealPhase)'),
                (selected['NativeLibraryRangeView.kt'], 'drawn.phase = if (homeProgress) revealPhase else 0f', 'drawn.phase = 0f'),
                (selected['NativeLibraryRangeView.kt'], '(!homeProgress || homePresentationActive)', 'true')):
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old,new) if p==path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected range waveform'): check()

    def test_home_waveform_completed_pass_provenance(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        selected = {p.name: p for p in inputs}
        check = lambda: gate.check_range_waveform_sources(inputs, root)
        check()
        read = Path.read_text
        for name, old, new in (
                ('NativeHomeWaveformReader.kt', 'onSamples(pass, checkNotNull(coarse), samples)', 'onSamples(coarsePass, checkNotNull(coarse), samples)'),
                ('NativeHomeRangeContent.kt', 'detailAvailable = true // Pass start, not first nonzero detail bucket.', 'detailAvailable = false'),
                ('NativeLibraryRangeView.kt', ' && detailBuiltCount == detailBuilt', ''),
                ('NativeLibraryRangeView.kt', 'detailBuiltCount = detailBuilt\n        if (!sameCoarse)', 'detailBuiltCount = detail.size\n        if (!sameCoarse)'),
                ('NativeLibraryRangeView.kt', 'drawn.detailBuilt = detailBuiltCount', 'drawn.detailBuilt = lastDetail!!.size'),
                ('NativeLibraryRangeView.kt', 'layers.progress(handle, coarse, coarseBuiltCount, detail, detailBuiltCount)', 'raster.waveform(handle, coarse, detail)')):
            path = selected[name]
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected range waveform'):
                    check()
        reader = selected['NativeHomeWaveformReader.kt']
        with self.assertRaisesRegex(ValueError, 'wrong selected range waveform source'):
            gate.check_range_waveform_sources(inputs - {reader}, root)

    def test_home_waveform_palette_current_and_frozen(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        check = lambda: gate.check_range_waveform_sources(inputs, root)
        check()
        view, = (p for p in inputs if p.stem == 'NativeLibraryRangeView')
        read = Path.read_text
        source = read(view)
        for old, new in (
                ('libraryPaint = mode != 0\n            libraryPaletteValid = false', 'libraryPaint = mode != 0'),
                ('if (!libraryPaint || libraryDark != dark)', 'if (libraryDark != dark)'),
                ('if (libraryPaint) refreshLibraryPalette() else refreshPalette()', 'refreshLibraryPalette()'),
                ('refreshPalette(NativeSurfaceMaterial.isDark(context))', 'refreshPalette(false)'),
                ('refreshPalette(libraryDark ?: NativeSurfaceMaterial.isDark(context))', 'refreshPalette(false)'),
                ('drawn.primary = libraryPrimary\n        drawn.track = libraryTrack\n        drawn.emphasis = libraryEmphasis', 'drawn.primary = libraryPrimary\n        drawn.track = libraryTrack\n        drawn.emphasis = libraryMarker'),
                ('HomeRangeBodyPainter(w, h, density, 0f, 1f,\n                libraryPrimary, libraryTrack, libraryEmphasis, false)',
                 'HomeRangeBodyPainter(w, h, density, 0f, 1f, libraryMarker, libraryTrack, libraryEmphasis, false)')):
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == view else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected range waveform'):
                    check()

    def test_selected_waveform_motion_origin(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        view, = (p for p in paths if p.name == 'NativeLibraryRangeView.kt')
        motion, = (p for p in paths if p.name == 'NativeLibraryWaveformMotion.kt')
        gate.check_waveform_motion_sources(paths, root, view)
        read = Path.read_text
        source = read(view)
        origin = 'ReverbDurationScale.read(this@NativeLibraryRangeView.context)'
        self.assertEqual(source.count(origin), 1)
        with patch.object(Path, 'read_text', lambda p: source.replace(origin, '1f') if p == view else read(p)):
            with self.assertRaisesRegex(ValueError, 'missing mounted waveform motion sink'):
                gate.check_waveform_motion_sources(paths, root, view)
        old = next(p for p in paths if p.name == 'NativeReverbWindow.kt').with_name(motion.name)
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

    def test_selected_fine_seek_owner(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        paths = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        window, = (p for p in paths if p.name == 'NativeReverbWindow.kt')
        check = lambda selected: gate.check_fine_seek_sources(selected, root, window)
        check(paths)
        for name in ('NativeFineSeekPuck', 'NativeFineSeekModel', 'NativeFineSeekGesture', 'ClosePreservingPrimaryFailure',
                     'NativeWindowFineSeek', 'NativeHomeFineSeek', 'NativeFineSeekPosition'):
            selected, = (p for p in paths if p.stem == name)
            old = window.with_name(selected.name)
            for wrong in (paths - {selected}, paths | {old}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing or shadowed selected'):
                    check(wrong)
        puck, = (p for p in paths if p.name == 'NativeFineSeekPuck.kt')
        read = Path.read_text
        for path, edge, diagnostic in ((window, 'fineSeek.bind(checkNotNull(fieldsHost)', 'mounted fine seek'),
                (window, 'R.string.player_play', 'play/pause resources'),
                (window, 'fineSeek.preview(item.id, item.fineSeek)', 'mounted fine seek'),
                (puck.with_name('NativeWindowFineSeek.kt'), 'current?.interactionKey == model.interactionKey', 'mounted fine seek'),
                (puck.with_name('NativeHomeFineSeek.kt'), 'if (gesture.current()) pauseCurrent()', 'Home fine seek'),
                (window.with_name('NativeHomeScreen.kt'), 'pauseCurrent = { RecordingPlayback.pauseCurrent() }', 'Home fine seek'),
                (window.with_name('NativeLibraryRange.kt'), 'RecordingPlayback.isScrubCurrent(row, authority)', 'precision owner'),
                (window.with_name('NativeLibraryRange.kt'), 'position.project(seconds, pendingSeconds', 'precision owner'),
                (puck, 'ReverbNativeLibraries.loadRenderer()', 'lazy physical'), (puck, 'NativeFineSeekRust.step(handle', 'lazy physical')):
            self.assertIn(edge, read(path))
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    check(paths)

    def receipts(self):
        owner = self.root / 'NewRunnerBasedControl.kt'
        owner.write_text('package app.smallthingz.reverb\n// smallthingz.ui.Legacy')
        jar = self.root / 'official.jar'
        with ZipFile(jar, 'w') as archive:
            archive.writestr('io/smallthingz/nativeui/RustActionListener.class', b'fixture')
        directory = Path(gate.__file__).resolve().parents[1] / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        controls = [str(directory / kt) for owner, (kt, _) in gate.CONTROL_SOURCES.items() if owner != gate.COMPRESSION_SLIDER]
        controls.extend(str(directory / kt) for kt in ('ReverbWindowBootstrap.kt', 'NativeBlobBinding.kt'))
        dial = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        controls.extend(str(dial / kt) for kt in ('NativeCompressionSlider.kt', 'NativeSettingsCompressionSlot.kt', 'CompressionActionItem.kt',
                                                  'NativeLibraryPinnedToolbar.kt', 'NativeLibrarySelectionToolbar.kt', 'NativeLibraryDetailBack.kt',
                                                  'NativeLibraryDetailBackVisuals.kt',
                                                  'NativeLibraryToolbarGlyph.kt', 'NativeBackIncidentPath.kt', 'NativeHomeRangeFooter.kt', 'NativeFeedbackOverlay.kt'))
        controls.extend((str(directory / 'NativeRecorderApplication.kt'), str(directory / 'BootCaptureResumeHost.kt'),
                         str(Path(gate.__file__).resolve().parents[1] / 'native-components/platform/android-coroutines/DisplayAreaNightObserver.kt')))
        controls.extend((str(dial / 'NativeLibraryViewport.kt'), str(dial / 'NativeLibraryEditors.kt'), str(dial / 'MountedEditorSnapshot.kt'), str(dial / 'RecordingPlaybackPresentation.kt'),
                         str(directory / 'PlaybackMediaSource.kt')))
        controls.extend(str(dial / name) for name in ('NativeCompressionExpansion.kt', 'NativeScreenRequests.kt', 'NativeScreenResultHost.kt'))
        controls.extend(str(dial / n) for n in ('NativeLibraryWindow.kt', 'NativeLibraryWindowHost.kt', 'NativeMainScreenSavedState.kt', 'SavedNavigationModels.kt', 'NativeLibrarySavedScrollPosition.kt'))
        controls.append(str(Path(gate.__file__).resolve().parents[1] / 'native-components/platform/android/NativeListViewportPosition.kt'))
        controls.extend((str(dial / 'NativeAboutScreen.kt'), str(dial / 'NativeAboutBackdrop.kt'),
                         str(dial / 'NativeScreenLifecycle.kt'), str(directory / 'ReverbAboutBindings.kt'), str(directory / 'NativeSavedStateMigration.kt'), str(dial / 'NativeOnboardingBodySlots.kt'), str(dial / 'NativeOnboardingLoading.kt'), str(dial / 'NativeOnboardingCalibrationBodySlots.kt'),
                         str(dial / 'NativeCalibrationPressButton.kt'), str(dial / 'NativeSettingsCalibrationSlots.kt'), str(dial / 'NativeSettingsPreviewFaces.kt'),
                         str(dial / 'NativeSettingsCurve.kt'), str(dial / 'SilenceCurveGesture.kt'),
                         str(dial / 'SilenceCurvePoints.kt'), str(dial / 'NativeFrequencyCurveSurface.kt')))
        controls.extend(str(dial / kt) for kt in ('NativeFineSeekPuck.kt', 'NativeFineSeekModel.kt',
                                                  'NativeFineSeekGesture.kt', 'ClosePreservingPrimaryFailure.kt', 'CloseableOwnership.kt'))
        controls.extend(str(dial / kt) for kt in ('NativeIncidentDetailMeasure.kt', 'NativeCaptureControlStyle.kt', 'NativeSettingsSelectorSlots.kt', 'LibraryTimeReadout.kt', 'TrimTimestampContent.kt', 'NativeLibraryWaveformInput.kt', 'NativeLibraryWaveformMotion.kt', 'NativeHomeRangeInput.kt', 'ClearanceDial.kt', 'ClearanceDialResources.kt', 'NativeMeasuredBlob.kt', 'NativeLibraryRenameField.kt', 'NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt'))
        controls.extend(str(directory / n) for n in ('NativeHomeScreen.kt', 'CaptureExportDelivery.kt', 'RememberedExportRange.kt'))
        controls.extend(str(dial / n) for n in ('NativeSettingsCreationReveal.kt', 'NativeSettingsPinnedToolbar.kt',
                                                'NativeSettingsDropdownSlots.kt', 'NativeSettingsDropdownWindow.kt', 'MountedSceneBounds.kt',
                                                'NativeSettingsDurationSlots.kt', 'NativeSettingsDurationWheel.kt',
                                                'NativeSettingsRecordingSection.kt', 'NativeSettingsRecordingReceipt.kt', 'NativeSettingsRecordingPalette.kt',
                                                'AndroidNotificationSaveSettings.kt'))
        settings = [str(directory / name) for name in ('NativeReverbWindow.kt',
                                                       'NativeSettingsScreen.kt', 'NativeLibraryScreen.kt',
                                                       'NativeLibraryRange.kt', 'NativeHomeRangeContent.kt')]
        live = Path(gate.__file__).resolve().parents[1] / 'native-components/app/reverb/android-coroutines/kotlin' / gate.SUPPLIER[1:-1]
        settings.extend(str(live / name) for name in ('NativeLibraryInfoPresentation.kt', 'RecordingFeedback.kt', 'NativeHomeWaveformReader.kt', 'ProgressiveWaveform.kt'))
        settings.append(str(dial / 'NativeLibraryRangeView.kt'))
        settings.append(str(Path(gate.__file__).resolve().parents[1] / 'native-components/platform/android/NativeSurfaceMaterial.kt'))
        for name in ('ChoiceStyle.kt', 'ChoiceRow.kt'):
            settings.append(str(Path(gate.__file__).resolve().parents[1] / 'native-components/platform/android' / name))
        java = Path(gate.__file__).resolve().parents[1] / gate.SUPPLIER_ROOT / 'java'
        panel = str(java.parent / 'panel/java' / (gate.SUPPLIER[1:] + 'NativeAnchoredMenuPanel.java'))
        modal = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'NativeConfirmationWindow.kt'))
        settings.extend(str(dial / name) for name in ('NativeScreenMotion.kt', 'NativePanelDrag.kt', 'MainPanelPolicy.kt', 'NativeWindowInsetsFrame.kt',
                                                     'NativeWindowFineSeek.kt', 'NativeHomeFineSeek.kt', 'NativeFineSeekPosition.kt'))
        settings.extend(str(directory / name) for name in ('NativeScreen.kt', 'NativeConfirmationSheet.kt'))
        settings.extend(str(dial / n) for n in ('SettingsTileRowItem.kt','NativeSettingsTileSection.kt','NativeSettingsSectionSurface.kt','ReverbPageWire.kt'))
        access = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'AndroidAccessSettings.kt'))
        face = str(java.parent / 'kotlin' / (gate.SUPPLIER[1:] + 'CompressionSliderFace.kt'))
        main = Path(gate.__file__).resolve().parents[1] / 'app/src/main/java/app/smallthingz/reverb'
        controls.extend((str(main / 'RecordingPlayback.kt'), str(main / 'RecordingPlaybackService.kt'), str(dial / 'PlaybackTransportClock.kt'),
                         str(directory / 'NativeHomeRangePreview.kt')))
        controls.extend(str(dial / n) for n in ('LegacyReverbSavedState.kt', 'LegacyReverbSavedStateRegistry.kt'))
        controls.extend((str(main / 'SettingsDraftRestoration.kt'), str(directory / 'AndroidQuickSettingsTilesControls.kt')))
        settings.extend(str(main / (name + '.kt')) for name in ('DocumentNativeIdentity', 'OptionalRecordingProbeCleanup', 'BufferedExportWork'))
        controls.extend(str(dial / (name + '.kt')) for name in ('CloseableOwnership', 'RecordingReadCleanup'))
        settings.extend(str(main / (name + '.kt')) for name in ('ReverbService', 'CaptureReadIdentity', 'RecordingRenameConsent', 'RecordingFiles', 'RecordingRepository', 'DeletionClaimCopyRecovery',
                                                               'PcmRateConverter', 'PcmConversionAdmission', 'RangeExportAudio', 'ShuttlePhaseAlignment',
                                                               'SilenceGate', 'RecorderPreferences', 'WavAudioFileWriter', 'DurableSaveCoordinator',
                                                               'NativeSettingsOwner', 'NativeQuickSettingsTilesOwner'))
        settings.extend(str(dial / (name + '.kt')) for name in ('NativeLibraryTrimAppearance', 'RecordingSummaryPlane', 'NativeRecordingSummary', 'PhysicalActionItem', 'NativeLibraryTrimButtons', 'NativeOnboardingFooter', 'NativeSettingsTileRows'))
        settings.extend((str(dial / 'NativeOnboardingBack.kt'), str(dial / 'NativeHomeTimelineControls.kt'), str(dial / 'NativeOnboardingPagerHost.kt'), str(dial / 'NativeOnboardingPagerViewport.kt'),
                         str(dial / 'NativeOnboardingPagerReveal.kt'), str(dial / 'NativeOnboardingPagerModel.kt'),
                         str(directory / 'NativeOnboardingScreen.kt'),
                         str(dial / 'NativeFormEntries.kt'), str(dial / 'NativeIncidentGestures.kt'), str(dial / 'NativeCatalogScrollView.kt'), str(dial / 'NativeLibraryReveal.kt'),
                         str(dial / 'NativeLibraryPanelViewport.kt'), str(dial / 'NativeLibraryRefreshViewport.kt'),
                         str(dial / 'NativeLibraryInfoPanel.kt')))
        settings.extend((str(dial / 'HomeRangeRootGeometry.kt'), str(dial / 'NativeHomeRangeOpening.kt'), str(dial / 'NativeHomeRangeBackMotion.kt'),
                         str(dial / 'NativeHomeRangeBack.kt'),
                         str(Path(gate.__file__).resolve().parents[1] / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt')))
        parcel = java.parent / 'legacy-parcel'
        readers = [str(parcel / 'java/androidx/compose/runtime' / name) for name in
                   ('ParcelableSnapshotMutableState.java', 'ParcelableSnapshotMutableIntState.java')]
        unwrap = str(parcel / 'kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt')
        for suffix, paths in [('Kotlin', [str(owner), str(dial / 'NativeAnchoredMenu.kt'), str(dial / 'NativeWindowAnchoredMenu.kt'),
                                       str(directory / 'NativeIncidentsScreen.kt'), *controls, *settings, *readers, unwrap, panel, access, face, modal]),
                              ('JavaWithJavac', [*map(str, java.rglob('*.java')), *readers, panel])]:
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

    def test_anchored_menu_selected_publication(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, edges in (
                (False, 'Kotlin', {'NativeAnchoredMenu': 'current === this && anchorVisible()',
                                   'NativeWindowAnchoredMenu': 'if (permit != id) return false',
                                   'NativeScreen': 'val anchoredMenu: NativeAnchoredMenuModel<NativeItem>',
                                   'NativeLibraryScreen': 'NativeAnchoredMenuModel(id, options, dismiss)',
                                   'NativeIncidentsScreen': 'anchoredMenu = publishedMenu',
                                   'NativeReverbWindow': 'frame.getChildAt(frame.childCount - items.size + index) === view',
                                   'MainActivity': 'renderer.consumeAnchoredMenuAction(id)'}),
                (True, 'JavaWithJavac', {'NativeAnchoredMenuPanel': 'row.setOnClickListener(null)',
                                         'DialogFeedbackJni': 'Button mountAction(LinearLayout column'})):
            paths = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            check = lambda inputs: gate.check_anchored_menu_sources(inputs, root, java=java)
            check(paths)
            mutations = []
            for name, edge in edges.items():
                path, = (p for p in paths if p.stem == name)
                for wrong in (paths - {path}, paths | {self.root / path.name}):
                    with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'wrong selected anchored-menu'):
                        check(wrong)
                mutations.append((path, edge))
            if java:
                mutations.extend(((root / gate.RENDERER_SRC / 'anchored_menu.rs', '(id == action).then_some(&listener)'),
                                  (root / 'native-ui/crates/native-ui/src/android/semantics.rs', 'button.set_on_click_listener(env, listener)')))
            else:
                mutations.extend((next(p for p in paths if p.stem == name), edge) for name, edge in (
                    ('NativeReverbWindow', 'activity, ::menuRouteLive, ::ownsMenuRow, onAction'),
                    ('MainActivity', '(owners["incidents"] as? NativeIncidentsScreen)?.admitsOccurrenceMenu == true'),
                    ('NativeReverbWindow', '!incidentSelecting && admitsIncidentOccurrenceMenu()'),
                    ('NativeWindowAnchoredMenu', 'dispatch(id, action?.value.orEmpty())'),
                    ('NativeAnchoredMenu', 'surface.addAction(button, item.id, item.checked)')))
            for path, edge in mutations:
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected anchored-menu'):
                        check(paths)

    def test_panel_motion_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_panel_motion_sources(paths, root)
        check(inputs)
        for name in ('NativeScreenMotion', 'NativePanelDrag', 'MainPanelPolicy'):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'wrong selected panel motion'):
                    check(wrong)
        for name, edge in (('MainActivity', 'admitsNativeHomePull(routes.current, presented)'),
                           ('NativeScreen', 'it.kind == "edit"'), ('NativeScreenMotion', 'navigate(target)'),
                           ('NativePanelDrag', 'shouldCommitPanelReveal(progress)')):
            path, = (p for p in inputs if p.stem == name and
                     (name != 'NativeScreen' or 'src/nativeAndroid/' in p.as_posix()))
            self.assertIn(edge, read(path))
            with patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'disconnected') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected panel motion'):
                    check(inputs)

        motion, = (p for p in inputs if p.stem == 'NativeScreenMotion')
        raw = read(motion)
        draw = raw.index('override fun dispatchDraw(canvas: Canvas)')
        for edge, wrong in (
                ('canvas.clipRect(0, libraryScrimTop, width, height)', 'canvas.clipRect(0, 0, width, height)'),
                ('canvas.drawColor((alpha shl 24) or libraryScrimRgb)', 'resolveLibraryScrim(); canvas.drawColor(libraryScrimRgb)'),
                ('draw(false, dy = height * (1f - pose))', 'draw(false)'),
        ):
            self.assertIn(edge, raw[draw:])
            changed = raw[:draw] + raw[draw:].replace(edge, wrong, 1)
            with patch.object(Path, 'read_text', lambda p: changed if p == motion else read(p)):
                with self.assertRaisesRegex(ValueError, 'stationary scrim'):
                    check(inputs)
        terminal = raw.index('MotionEvent.ACTION_UP -> {', raw.index('override fun dispatchTouchEvent'))
        at = raw.index('pose = drag.progress', terminal)
        stale = raw[:at] + 'drag.move(event.y)\n                    ' + raw[at:]
        with patch.object(Path, 'read_text', lambda p: stale if p == motion else read(p)):
            with self.assertRaisesRegex(ValueError, 'terminal sample'):
                check(inputs)

    def test_library_glyph_selected_scene(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for task, names in (('Kotlin', ('NativeLibraryToolbarGlyph', 'NativeBackIncidentPath', 'NativeScreenMotion',
                                         'NativeReverbWindow', 'ReverbWindowBootstrap', 'MainActivity')),
                            ('JavaWithJavac', ('ButtonPresentation', 'LibraryToolbarMotion'))):
            paths = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            java = task != 'Kotlin'
            check = lambda inputs: gate.check_library_glyph(inputs, root, java=java)
            check(paths)
            for name in names:
                path, = (p for p in paths if p.stem == name)
                for wrong in (paths - {path}, paths | {self.root / path.name}):
                    with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'wrong selected Library glyph'):
                        check(wrong)
            if java:
                continue
            for name, edge, substitute in (
                    ('MainActivity', 'R.drawable.reverb_icon_arrow_back', 'R.drawable.reverb_icon_warning'),
                    ('NativeScreenMotion', 'arrowBackId, warningId, buttons', 'warningId, arrowBackId, buttons'),
                    ('NativeScreenMotion', 'libraryGlyph.separate(content, opening)', 'libraryGlyph.separate(content, !opening)'),
                    ('NativeScreenMotion', 'detached = true', 'detached = false'),
                    ('NativeReverbWindow', 'prepareLibraryGlyphPreview(route, layers)', 'prepareLibraryGlyphPreview(route, host)'),
                    ('NativeBackIncidentPath', 'if (progress <= 0f) back else incident', 'if (progress <= 0f) incident else back'),
                    ('NativeBackIncidentPath', 'return original', 'return target'),
                    ('NativeLibraryToolbarGlyph', 'heldArt?.alpha = heldAlpha', 'heldArt?.alpha = 255'),
                    ('NativeLibraryToolbarGlyph', 'heldArt = drawable', 'heldArt = null'),
                    ('library_toolbar_motion', 'cost < bestCost', 'cost <= bestCost'),
                    ('library_toolbar_motion', '++offset', 'offset += 2'),
                    ('library_toolbar_motion', 'SetFloatArrayRegion(sampled', 'SetFloatArrayRegion(target')):
                path = (root / gate.SUPPLIER_ROOT / 'cpp/library_toolbar_motion.cpp' if name == 'library_toolbar_motion' else
                        next(p for p in paths if p.stem == name))
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, substitute) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected Library glyph'):
                        check(paths)

    def test_library_glyph_current_abi(self):
        good = dict(fixture_blocks(listener()))
        owner, caller, sig = gate.LIBRARY_TOOLBAR, 'Lfixture/GlyphCaller;', '([F[FZ)V'
        gate.check_dex(good.items())
        for bad, why in (({k:v for k,v in good.items() if k != caller}, 'missing external Library glyph'),
                         (good | {owner:good[owner].replace(sig, '([F[F)V')}, 'alignContour128'),
                         (good | {caller:good[caller].replace(sig, '([F[F)V')}, 'incompatible control invocation')):
            with self.assertRaisesRegex(ValueError, why):
                gate.check_dex(bad.items())
        short = 'Java_' + owner[1:-1].replace('/', '_') + '_alignContour128'
        symbols = {'Java_' + o[1:-1].replace('/', '_') + '_' + n for o in gate.library_owners(gate.MOVE_LIB, 'current')
                   for n in gate.CURRENT_EXPORTS[o]}
        self.assertIn(short, symbols)
        core = self.root / gate.MOVE_LIB
        core.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        with self.assertRaisesRegex(ValueError, 'missing JNI export ' + short):
            gate.check_library(core, 'x86_64', report='\n'.join('FUNC GLOBAL DEFAULT 12 ' + n for n in symbols - {short}))
        table = "Symbol table '.dynsym'\nDynamic section at offset 0\n1: 0 8 FUNC GLOBAL DEFAULT 12 " + short
        with self.assertRaisesRegex(ValueError, 'unexpected JNI definition'):
            gate.check_surface_linkage('fixture', {gate.RENDERER_LIB: table})

    def test_detail_back_selected_mount(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        check = lambda paths: gate.check_library_detail_back_sources(paths, root)
        check(inputs)
        read = Path.read_text
        for name, edges in (
                ('MainActivity', ('renderer::libraryDetailBackFrame', 'renderer::librarySelectionBackFrame')),
                ('NativeLibraryScreen', ('current.detail === detail', 'target.detail.leaveTrim()')),
                ('NativeReverbWindow', ('Mount(fields, controls, groups, model.itemRows, slot)', 'detailBackVisuals.beforeLayout()')),
                ('NativeLibraryDetailBackVisuals', ('mounted.itemRows[id] == mounted.slot', 'if (!matched) return', 'view.clipBounds = clip')),
                ('NativeLibraryDetailBack', ('if (commitCurrent) commit(old) else cancelOwner(old)', 'if (owner === token) complete()'))):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'wrong selected detail Back'):
                    check(wrong)
            for edge in edges:
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected detail Back'):
                        check(inputs)

    def test_library_viewport_planes_selected(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        check = lambda paths: gate.check_library_viewport_planes(paths, root)
        check(inputs)
        read = Path.read_text
        for name, edge in (('NativeLibraryPanelViewport', 'toolbarId = -1\n                        dismiss()'),
                           ('NativeLibraryRefreshViewport', '!nativeLibraryDismissEdge(e.x, width)'),
                           ('NativeLibraryInfoPanel', 'locationView?.let(model::mount)'),
                           ('NativeReverbWindow', 'window.itemRows[id]'),
                           ('NativeLibraryInfoPresentation', 'describeLocation(context.applicationContext, row)'),
                           ('NativeLibraryInfoPresentation', 'fallbackId(row)'),
                           ('NativeLibraryScreen', 'sameRevision = ::sameLibraryInfoRevision')):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.subTest(origin=name), self.assertRaisesRegex(ValueError, 'wrong selected viewport plane'):
                    check(wrong)
            self.assertIn(edge, read(path))
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected viewport'):
                    check(inputs)
        # Only mounted leaf callbacks are positive DEX evidence. The viewport itself may be renamed.
        blocks = dict(fixture_blocks(listener()))
        de_named = {k:v for k,v in blocks.items() if k != gate.REFRESH_VIEWPORT}
        gate.check_refresh_draw(de_named)
        for shapes in (blocks, de_named):
            with self.assertRaisesRegex(ValueError, 'retired app refresh viewport'):
                gate.check_refresh_draw(shapes | {gate.OLD_REFRESH_VIEWPORT: ''})
        with self.assertRaisesRegex(ValueError, 'obsolete NativeLibraryRefreshViewport.draw'):
            gate.check_refresh_draw(blocks | {gate.REFRESH_VIEWPORT: blocks[gate.REFRESH_VIEWPORT] +
                                    refresh_method(gate.REFRESH_VIEWPORT, 'draw', DRAW_CANVAS, 'PUBLIC',
                                                   [('virtual', gate.REFRESH_SURFACE, 'paintLeaf', PAINT_LEAF)])})

    def test_library_toolbar_selected_presentations(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        check = lambda paths: gate.check_library_toolbar_sources(paths, root)
        check(inputs)
        read = Path.read_text
        for name in ('NativeLibraryPinnedToolbar', 'NativeLibrarySelectionToolbar', 'PhysicalActionItem', 'NativeCatalogScrollView',
                     'NativeReverbWindow', 'NativeLibraryScreen', 'NativeScreen', 'NativeLibraryPanelViewport'):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.subTest(origin=name), self.assertRaisesRegex(ValueError, 'wrong selected Library toolbar input'):
                    check(wrong)
        for name, old, new in (
                ('NativeReverbWindow', 'libraryHeader = NativeLibraryPinnedToolbar', 'libraryHeader = NativeLibrarySelectionToolbar'),
                ('NativeReverbWindow', 'this@NativeReverbWindow, controls, backdrop, fields', 'this@NativeReverbWindow, backdrop, controls, fields'),
                ('NativeReverbWindow', 'NativePage("", toolbar)', 'NativePage("", items)'),
                ('NativeReverbWindow', 'selectionToolbar.rebind(contentHost)', 'selectionToolbar.rebind(fieldsHost)'),
                ('NativeLibrarySelectionToolbar', 'decorations.overlay.add(paint)', 'controls.overlay.add(paint)'),
                ('NativeLibraryPinnedToolbar', 'bar.dispatchTouchEvent(cancel)', 'viewport.dispatchTouchEvent(cancel)'),
                ('NativeLibraryScreen', 'selectionBack = it', 'selectionBack = null')):
            path, = (p for p in inputs if p.stem == name)
            self.assertIn(old, read(path))
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected Library toolbar'):
                    check(inputs)

    def test_physical_compression_selected_mounts(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        check = lambda paths: gate.check_physical_compression(paths, root)
        check(inputs)
        read = Path.read_text
        for name, edge in (('CompressionActionItem', 'editorRestoreKey'), ('NativeScreen', 'CompressionActionItem'),
                ('NativeCompressionSlider', 'bindFace(item.id'), ('NativeSettingsCompressionSlot', 'probe.measuredHeight'),
                ('NativeSettingsPreviewFaces', 'slider.bind(item, dark, null)'), ('NativeReverbWindow', 'compressionSlot.place('),
                ('NativeOnboardingPagerHost', 'slots.place(rows.items(page), geometry'), ('NativeOnboardingBodySlots', 'entry.slot.bind(item, dark,'),
                ('NativeOnboardingScreen', 'nativeOnboardingCompressionSlot(context, kind,'),
                ('CompressionSliderFace', 'NativeCompressionSliderRust.draw(')):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'wrong selected'):
                    check(wrong)
            self.assertIn(edge, read(path))
            with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected compression'):
                    check(inputs)

    def test_compression_endpoint_typography_and_real_callers(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        check = lambda: gate.check_physical_compression(inputs, root)
        check()
        read = Path.read_text
        for name, old, new in (
                ('CompressionSliderFace', 'typography.bindRole(this, TextViewTypography.BODY_SMALL)', 'typography.bindRole(this, TextViewTypography.BODY_LARGE)'),
                ('CompressionSliderFace', 'typography.bindRole(faster, TextViewTypography.BODY_SMALL)', 'typography.bindRole(smaller, TextViewTypography.BODY_SMALL)'),
                ('CompressionSliderFace', 'typography.bindRole(smaller, TextViewTypography.BODY_SMALL)', 'typography.bindRole(faster, TextViewTypography.BODY_SMALL)'),
                ('CompressionSliderFace', 'Layout.BREAK_STRATEGY_SIMPLE', 'Layout.BREAK_STRATEGY_HIGH_QUALITY'),
                ('CompressionSliderFace', 'Layout.HYPHENATION_FREQUENCY_NONE', 'Layout.HYPHENATION_FREQUENCY_FULL'),
                ('CompressionSliderFace', 'setLineSpacing(0f, 1f)', 'setLineSpacing(1f, 1f)'),
                ('CompressionSliderFace', 'TEXT_DIRECTION_RTL else TEXT_DIRECTION_LTR', 'TEXT_DIRECTION_FIRST_STRONG'),
                ('NativeOnboardingScreen', 'R.string.compression_smaller, reverbTypography)', 'R.string.compression_smaller)'),
                ('NativeSettingsCompressionSlot', 'fasterId, smallerId, typography)', 'fasterId, smallerId)'),
                ('NativeSettingsPreviewFaces', 'fasterId, smallerId, typography,', 'fasterId, smallerId,')):
            path, = (p for p in inputs if p.stem == name)
            source = read(path)
            self.assertIn(old, source)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected compression'):
                    check()

    def test_compression_physical_body_and_near_hit_source_contract(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        face, = (p for p in inputs if p.name == 'CompressionSliderFace.kt')
        check = lambda: gate.check_physical_compression(inputs, root)
        check()
        read = Path.read_text
        source = read(face)
        for old, new in (
                ('max(dp(44), dp(16))', 'dp(48)'),
                ('val rowHeight = max(dp(48), leaf.measuredHeight)', 'val rowHeight = leaf.measuredHeight'),
                ('val y = top + rowHeight', 'val y = top + leaf.measuredHeight'),
                ('fun expand() { bounds.left -= extra; bounds.right += extra }',
                 'fun expand() { bounds.left -= extra; bounds.right += extra; bounds.top += 2 }'),
                ('event.x + scrollX < nearVisible.left', 'event.x < nearVisible.left'),
                ('if (accepted && nearEpoch == epoch && leaf.gestureActive)', 'if (accepted)'),
                ('onFilterTouchEventForSecurity(event) && dispatchNear(event, admit)', 'dispatchNear(event, admit)'),
                ('if (!accepted && nearEpoch == epoch) leaf.cancelGesture()', 'Unit'),
                ('finally { event.offsetLocation(-dx, -dy) }', 'finally {}'),
                ('authorizedNearDown === event && !nearDownConsumed', 'true'),
                ('!(expanded && acceptsNearDown(event))', '!acceptsNearDown(event)'),
                ('if (!x.isFinite() || !y.isFinite()) return false', 'if (!x.isFinite()) return false'),
                ('(48f * density - height) / 2f', '(48 * density).roundToInt() / 2f')):
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == face else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected compression'):
                    check()

    def test_compression_color_owner_scale_and_retirement(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        check = lambda paths=inputs: gate.check_compression_color_motion(paths, root)
        check()
        base = root / gate.SUPPLIER_ROOT
        face = base / 'kotlin' / gate.SUPPLIER[1:-1] / 'CompressionSliderFace.kt'
        scale = base / 'java' / gate.SUPPLIER[1:-1] / 'ColorAnimationScale.java'
        rust = root / gate.RENDERER_SRC / 'compression_slider.rs'
        read = Path.read_text
        for wrong in (inputs - {scale}, inputs | {self.root / scale.name}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed compression color'): check(wrong)
        for path, old, new in (
                (rust, 'body: ViewColorTransition<4>', 'body: ViewColorTransition<5>'),
                (rust, '[active, inactive, thumb, tick]', '[thumb, active, inactive, tick]'),
                (rust, 'ink: ViewColorTransition<1>', 'ink: ViewColorTransition<4>'),
                (rust, 'colors.ink.displayed()[0].0 as i32', 'ink'),
                (rust, 'i32::from(colors.body.running()) | (i32::from(colors.ink.running()) << 1)',
                       'i32::from(colors.ink.running()) | (i32::from(colors.body.running()) << 1)'),
                (face, 'now, scale, labelScale, shown,', 'now, labelScale, scale, shown,'),
                (face, 'endpointInkPublished = false // A partial setter', 'endpointInkPublished = true // A partial setter'),
                (face, 'active = oldActive', 'active = active'),
                (rust, 'colors.ink.retarget(next_ink, now, ink_scale, visible)', 'colors.ink.snap(next_ink)'),
                (face, 'if (newInk) inkScale.retryOnNewTarget()', 'if (newTarget) inkScale.retryOnNewTarget()'),
                (face, 'runningColors and 2 != 0 || newInk || needsColorSync', 'runningColors and 1 != 0'),
                (face, 'publishEndpointInk.accept(displayedColors[4])', 'publishEndpointInk.accept(mutedInk)'),
                (rust, 'colors.body.retarget(next, now, scale, visible)', 'colors.body.snap(next)'),
                (rust, 'colors.body.frame(now, scale, visible)', 'colors.body.frame(now, 1f32, visible)'),
                (rust, 'output.len(env)? != 5', 'output.len(env)? < 5'),
                (face, 'val changed = level != value || isEnabled != interactive', 'val changed = true'),
                (face, 'if (newTarget) colorScale.retryOnNewTarget()', 'colorScale.retryOnNewTarget()'),
                (face, '!colorsInitialized || needsColorSync || newTarget || newInk || colorsRunning', '!colorsInitialized || newTarget'),
                (face, 'sampledColors.copyInto(displayedColors)', 'Unit'),
                (face, 'if (colorRun !== this) return', 'if (closed) return'),
                (face, 'colorRun = null // Revoke', 'colorRun = retired // Revoke'),
                (face, 'if (operation == 0) needsColorSync = false', 'needsColorSync = false'),
                (face, 'attempt { heldParent?.requestDisallowInterceptTouchEvent(false) }',
                       'attempt { parent?.requestDisallowInterceptTouchEvent(false) }'),
                (face, 'needsColorSync = true', 'needsColorSync = false'),
                (face, 'if (!closed && !closing && colorsRunning)', 'if (!closed)'),
                (face, 'sampleColors(2, 0L)', 'sampleColors(1, 0L)'),
                (face, 'handle = 0 // Claim', 'handle = retired // Claim'),
                (face, 'displayedColors[2], displayedColors[0], displayedColors[1], displayedColors[3]',
                       'displayedColors[0], displayedColors[1], displayedColors[2], displayedColors[3]'),
                (scale, 'platformFrame(scale, ValueAnimator.areAnimatorsEnabled())', 'normalize(scale)'),
                (scale, '!enabled ? 0f : cached == 0f ? 1f : cached', '!enabled ? 0f : cached'),
                (scale, 'catch (SecurityException ignored) { denied = true; }', 'catch (SecurityException ignored) {}'),
                (scale, 'Math.min(delayMillis * 2, 30000)', '1000'),
                (scale, 'observer.refresh(); // Close', '/* no refresh */ // Close')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'compression color'):
                    check()

    def test_compression_text_surface_final_output_and_applied_paint(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        check = lambda: gate.check_compression_text_surface(inputs, root)
        check()
        base = root / gate.SUPPLIER_ROOT
        paint = base / 'java' / gate.SUPPLIER[1:-1] / 'ReverbMaterialBinding.java'
        face = base / 'kotlin' / gate.SUPPLIER[1:-1] / 'CompressionSliderFace.kt'
        slot = base / 'kotlin' / gate.SUPPLIER[1:-1] / 'NativeSettingsCompressionSlot.kt'
        native = root / gate.RENDERER_SRC / 'window.rs'
        window = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt'
        read = Path.read_text
        for path, old, new in (
            (paint, 'root.getParent() == parent', 'true'),
            (paint, 'plane.getChildAt(slot) == group', 'true'),
            (paint, '!current() || (preferred', 'false || (preferred'),
            (paint, 'colors.getColorForState(solid.getState(), colors.getDefaultColor())', 'applied.fill'),
            (paint, 'lastAlpha != alpha', 'false'),
            (paint, 'NativeSurfaceMaterial.pageInk(fill, alpha, preferred)', 'NativeSurfaceMaterial.pageInk(fill, 255, preferred)'),
            (face, 'if (surfaceInkAdmitted) textSurface?.ink(raw, this, this@CompressionSliderFace, surfaceClip) ?: raw else raw', 'textSurface?.ink(raw, this, this@CompressionSliderFace, surfaceClip) ?: raw'),
            (face, 'if (boundPalette && !surfaceInkAdmitted)', 'if (!surfaceInkAdmitted)'),
            (slot, 'pendingTextSurface?.retire()', 'Unit'),
            (slot, 'placement == attempt && slider === face && published === item', 'true'),
            (slot, 'if (placement != attempt) { it.close(); return null }', 'if (false) { it.close(); return null }'),
            (slot, 'clip?.parent?.let { it !== layer } != true', 'true'),
            (slot, 'wrapper.parent === layer && face.parent === wrapper', 'true'),
            (slot, 'Math.subtractExact(geometry[at + 1], originX)', 'geometry[at + 1]'),
            (native, 'compression_group.is_some_and(|(_, slot)| slot == *owned)', 'true'),
            (paint, 'clip.getParent() != fields', 'false'),
            (native, '!env.is_same_object(output, w.output.as_obj())?', 'false'),
            (native, '!Rc::ptr_eq(&w.page, &self.page)', 'false'),
            (native, 'env.is_same_object(&fields_parent, self.backdrop.as_obj())?', 'true'),
            (native, 'compression_group = Some((index, groups.len() - 1));', 'compression_group = Some((index, 0));'),
            (native, 'self.compression_surface.borrow_mut().take();', '/* stale retained */'),
            (window, 'compressionSlot.clearTextSurface()', 'Unit'),
            (window, 'RendererBridge.compressionTextSurface(filledHandle, geometry, geometry[offset])', 'RendererBridge.compressionTextSurface(filledHandle, geometry.clone(), geometry[offset])')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'compression text surface'): check()

    def test_recording_title_measured_recipe_and_one_use_witness(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        check = lambda paths=inputs: gate.check_recording_title_sources(paths, root)
        check()
        java = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1]
        helper = java / 'TextViewTypography.java'
        for wrong in (inputs - {helper}, inputs | {self.root / helper.name}):
            with self.assertRaisesRegex(ValueError, 'Recording title source'): check(wrong)
        native = root / gate.RENDERER_SRC / 'window.rs'
        scene = root / gate.RENDERER_SRC / 'scenes.rs'
        typography = java / 'TextViewTypography.java'
        read = Path.read_text
        for path, old, new in (
            (root / gate.RENDERER_SRC / 'typography.rs', 'Self::RecordingTitle => Recipe::new(19., 26., 500, 0., Default, true)', 'Self::RecordingTitle => Recipe::new(16., 24., 500, 0., Default, false)'),
            (typography, 'view.setTextDirection(installedDirection);', ''),
            (typography, 'rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR', 'View.TEXT_DIRECTION_LTR'),
            (typography, 'view.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);', ''),
            (typography, '(priorParagraph instanceof RecordingParagraphBinding) != recording', 'false'),
            (typography, 'current.setSpan(binding.leading, 0, text.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);', ''),
            (native, 'self.recording_heading.take().filter(|_| self.callbacks.rows_committed.get())', 'self.recording_heading.take()'),
            (native, 'witness.index != index', 'false'),
            (native, '!Rc::ptr_eq(&self.page, &window.page)', 'false'),
            (native, '!env.is_same_object(&child_parent, &controls)?', 'false'),
            (native, '(i32::MIN | witness.cap)', '(i32::MIN | witness.cap.min(26))'),
            (native, 'natural_recording = Some((index, w, h));', 'natural_recording = Some((index, w, 26));'),
            (native, 'self.recording_heading = prepared_recording;', 'self.recording_heading = None;'),
            (scene, 'let side = scene.dp(16.);', 'let side = scene.dp(16.).min(scene.width / 8);'),
            (scene, 'scene.width - side - width', 'side'),
            (scene, 'row.bottom + inset - (scaled_y(body_row_bottom + scene.dp(4.)) + offset)', 'height - scene.dp(44.)')):
            source = read(path)
            self.assertIn(old, source)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Recording title'): check()

    def test_recording_group_surface_excludes_title_and_keeps_generic_recipe(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        check = lambda: gate.check_compression_text_surface(inputs, root)
        check()
        appearance = root / gate.RENDERER_SRC / 'appearance.rs'
        native = root / gate.RENDERER_SRC / 'window.rs'
        paint = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'ReverbMaterialBinding.java'
        read = Path.read_text
        for path, old, new in (
            (appearance, 'RECORDING_GROUP_RADIUS: f32 = 16.0', 'RECORDING_GROUP_RADIUS: f32 = 20.0'),
            (appearance, 'GROUP_RADIUS: f32 = 20.0', 'GROUP_RADIUS: f32 = 16.0'),
            (appearance, 'Self::RecordingGroup => 5', 'Self::RecordingGroup => 1'),
            (native, 'item.id == "audio.title" && item.kind == "heading"', 'item.id == "audio.title"'),
            (native, 'recording_pending = true;\n                            split_group = true;\n                            continue;', 'recording_pending = true;'),
            (native, '(item.id == "flac" && item.kind == "toggle")', 'item.kind == "compression-slider"'),
            (native, '"choice.channels" | "choice.sample"', '"choice.sample"'),
            (native, 'scene.placements.get(ordinal + 1).and_then(|&(i, _)| self.page.items.get(i)).is_some_and(recording_start)', 'true'),
            (native, 'if recording_group == Some(slot) { Material::RecordingGroup } else { Material::Group }', 'Material::RecordingGroup'),
            (paint, '(kind != 1 && kind != 5)', '(kind != 1)')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old,new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'Recording group surface'): check()

    def test_compression_android_painter_selection_and_packet(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        check = lambda paths: gate.check_compression_android_painter(paths, root)
        check(inputs)
        read = Path.read_text
        for name in ('CompressionSliderCanvas', 'NativeCompressionSliderRust'):
            path, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'missing or shadowed compression Android'):
                    check(wrong)
        painter, = (p for p in inputs if p.stem == 'CompressionSliderCanvas')
        bridge, = (p for p in inputs if p.stem == 'NativeCompressionSliderRust')
        rust = root / gate.RENDERER_SRC / 'compression_slider.rs'
        for path, old, new in (
                (painter, 'new float[57]', 'new float[56]'),
                (painter, 'Paint.FILTER_BITMAP_FLAG', '0'),
                (painter, 'canvas.translate(geometry[55], geometry[56])', 'canvas.translate(0, 0)'),
                (painter, 'circle(canvas, 19, active, activeTick)', 'circle(canvas, 19, inactive, activeTick)'),
                (painter, 'restore(canvas, saved, primary)', 'canvas.restore()'),
                (painter, 'Path.Direction.CCW', 'Path.Direction.CW'),
                (bridge, 'float[] geometry', 'java.nio.ByteBuffer geometry'),
                (rust, 'output.len(env)? != PAINT_WORDS', 'output.len(env)? < PAINT_WORDS'),
                (rust, 'let Some(words) = words else { return Ok(false) };\n        output.set_region(env, 0, &words)?',
                       'let Some(words) = words else { return Ok(false) };\n        output.set_region(env, 1, &words)?')):
            source = read(path)
            self.assertEqual(source.count(old), 1)
            with self.subTest(old=old), patch.object(Path, 'read_text', lambda p: source.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected compression'):
                    check(inputs)
        self.assertEqual(gate.CURRENT_EXPORTS[gate.MIGRATED[gate.COMPRESSION_SLIDER]]['draw'], '(J[F)Z')
        self.assertEqual(gate.EXPORTED[gate.COMPRESSION_SLIDER]['draw'], '(JLjava/nio/ByteBuffer;IIIII)Z')

    def test_selected_compression_slider_face(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        inputs = {Path(p) for p in json.loads(receipt.read_text())['inputFiles']}
        face, = (p for p in inputs if p.name == 'CompressionSliderFace.kt')
        shadow = self.root / face.name
        gate.check_control_sources(inputs)
        for changed in (inputs - {face}, (inputs - {face}) | {shadow}, inputs | {shadow}):
            with self.assertRaisesRegex(ValueError, 'wrong selected CompressionSliderFace'):
                gate.check_control_sources(changed)

    def test_playback_transport_selected_in_service_and_library(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix in ((True, 'JavaWithJavac'), (False, 'Kotlin')):
            ps = {Path(p) for p in json.loads(read(self.root / ('executed-compileRelease' + suffix + '.json')))['inputFiles']}
            check = lambda inputs: gate.check_playback_transport(inputs, root, java=java)
            check(ps)
            cases = [('RecordingPlaybackOwnership', 'current(token) && transportIntentRevision == intentToken'),
                     ('InlinePlaybackSeekQueue', 'Integer completed()')] if java else [
                ('RecordingPlaybackPresentation', 'wantsPlayback -> RecordingPlaybackPhase.PREPARING'),
                ('RecordingPlaybackService', 'currentPlayer(token, current) && ownership.seeks.pending'),
                ('NativeLibraryRange', 'recordingPlaybackPhase(service.playing, service.wantsPlayback)')]
            for stem, edge in cases:
                p, = (v for v in ps if v.stem == stem)
                with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                    check(ps - {p})
                raw = read(p)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda v: raw.replace(edge, 'elsewhere') if v == p else read(v)), self.assertRaises(ValueError):
                    check(ps)

    def test_measured_curve_label_plan_reaches_native_draw(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, stem in ((True, 'JavaWithJavac', 'FrequencyCurveLabels'),
                                   (False, 'Kotlin', 'NativeFrequencyCurveSurface')):
            inputs = {Path(p) for p in json.loads(read(self.root / ('executed-compileRelease' + suffix + '.json')))['inputFiles']}
            check = lambda ps: gate.check_curve_text_geometry(ps, root, java=java)
            owner, = (p for p in inputs if p.stem == stem)
            check(inputs)
            for bad in (inputs - {owner}, inputs | {self.root / owner.name}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                    check(bad)
            cpp = root / gate.SUPPLIER_ROOT / 'cpp/settings_curve.cpp'
            cases = [(owner, 'm[HZ] = l;'), (owner, 'x + w <= last - gap')] if java else [
                (owner, 'FrequencyCurveLabels.place('), (cpp, 'measured=metricCount==labelEnd'),
                (cpp, 'm[6]+m[7]'), (cpp, 'm[dbLabelsAt+i]'), (cpp, 'V(paint,size,ticks); V(paint,color,muted);')]
            for path, edge in cases:
                raw = read(path)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'broken') if p == path else read(p)), self.assertRaises(ValueError):
                    check(inputs)

    def test_playback_visibility_reaches_current_service_scheduler(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix in ((True, 'JavaWithJavac'), (False, 'Kotlin')):
            ps = {Path(p) for p in json.loads(read(self.root / ('executed-compileRelease' + suffix + '.json')))['inputFiles']}
            check = lambda files: gate.check_playback_observation(files, root, java=java)
            check(ps)
            if not java:
                with self.assertRaisesRegex(ValueError, 'retired'):
                    check(ps | {self.root / 'PlaybackPositionObservers.kt'})
            cases = [('PlaybackPositionObservers', 'table.put(first, Boolean.TRUE)')] if java else [
                ('NativeLibraryScreen', 'resumed && attached && range != null'),
                ('RecordingPlaybackService', 'main.post(progress)'), ('RecordingPlayback', 'service?.positionObservationChanged()')]
            for stem, edge in cases:
                owner, = (p for p in ps if p.stem == stem)
                with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                    check(ps - {owner})
                raw = read(owner)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'detached') if p == owner else read(p)), self.assertRaises(ValueError):
                    check(ps)

    def test_revoked_curve_stream_keeps_consuming_until_terminal(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task in ((True, 'JavaWithJavac'), (False, 'Kotlin')):
            inputs = {Path(p) for p in json.loads(read(self.root / ('executed-compileRelease' + task + '.json')))['inputFiles']}
            check = lambda files: gate.check_frequency_stream(files, root, java=java)
            check(inputs)
            cases = (('FrequencyCurveInputView', 'releaseTo(DRAINING)'), ('FrequencyCurveInputView', 'hasCurvePointer() && finishCurveDrag()'),
                     ('FrequencyCurveInputView', 'releaseTo(IDLE);\n        super.onDetachedFromWindow()')) if java else (
                     ('NativeFrequencyCurveSurface', 'FrequencyCurveInputView(context)'), ('NativeSettingsCurve', 'model?.revision != next.revision'))
            for stem, edge in cases:
                owner, = (p for p in inputs if p.stem == stem)
                for wrong in (inputs - {owner}, inputs | {self.root / owner.name}):
                    with self.assertRaisesRegex(ValueError, 'missing or shadowed curve input'):
                        check(wrong)
                raw = read(owner)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'wrong') if p == owner else read(p)), self.assertRaises(ValueError):
                    check(inputs)

    def test_editor_commits_the_live_selection_for_both_hosts(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda files: gate.check_frequency_plot(files, root)
        check(inputs)
        for stem, edge in (
                ('NativeSettingsCurve', 'item.enabled && inputAllowed'),
                ('NativeSettingsCurve', 'if (event.isShiftPressed) gesture.adjustFrequency(step)'),
                ('NativeSettingsCurve', 'ids.higherHzId -> gesture.adjustFrequency(1)'),
                ('NativeSettingsCalibrationSlots', 'graph.bind(item, dark)'),
                ('ClearanceDialBinding', 'previousId = R.id.silence_curve_previous_point_action'),
                ('NativeOnboardingCalibrationBodySlots', 'inputAllowed = dispatch != null'),
                ('NativeScreen', ', FrequencyCurveItem'),
                ('SilenceCurveGesture', 'fun finishSelection(): Boolean = endDrag {}'),
                ('SilenceCurveGesture', 'current.hz != hz || current.db != db'),
                ('SilenceCurvePoints', 'fun defaultSilenceCurvePoints()')):
            owner, = (p for p in inputs if p.stem == stem)
            with self.assertRaisesRegex(ValueError, 'missing or shadowed graph'):
                check(inputs - {owner})
            source = read(owner)
            self.assertIn(edge, source)
            with patch.object(Path, 'read_text', lambda p: source.replace(edge, 'disconnected') if p == owner else read(p)), self.assertRaises(ValueError):
                check(inputs)

    def test_frequency_plot_draws_bound_samples_with_shared_roles(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        surface, = (p for p in inputs if p.stem == 'NativeFrequencyCurveSurface')
        actor, = (p for p in inputs if p.stem == 'NativeSettingsCurve')
        cpp = root / gate.SUPPLIER_ROOT / 'cpp/settings_curve.cpp'
        check = lambda ps: gate.check_frequency_plot(ps, root)
        check(inputs)
        for bad in (inputs - {actor}, inputs - {surface}, inputs | {self.root / surface.name}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed graph'):
                check(bad)
        for owner, edge in ((surface, 'NativeSurfaceMaterial.FILLED_FILL'), (surface, 'packedCurvePoints(), bins'),
                            (actor, 'bindPlot(next.peaks'), (cpp, 'enabled?accent:muted'), (cpp, 'tint(muted,66)')):
            raw = read(owner)
            self.assertIn(edge, raw)
            with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'wrong') if p == owner else read(p)), self.assertRaises(ValueError):
                check(inputs)

    def test_shared_library_window_packet_and_lease_owners(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        window, = (p for p in inputs if p.stem == 'NativeReverbWindow')
        check = lambda ps: gate.check_library_window_owners(ps, root, window)
        check(inputs)
        for stem, edge in (('NativeLibraryWindow', 'LibraryWindowBridge.retainPage('),
                           ('NativeLibraryWindowHost', 'out.writeLong(page(m).token)')):
            owner, = (p for p in inputs if p.stem == stem)
            for bad in (inputs - {owner}, inputs | {window.with_name(owner.name)}):
                with self.assertRaisesRegex(ValueError, 'missing selected Library window'):
                    check(bad)
            raw = read(owner)
            self.assertIn(edge, raw)
            with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'unwired') if p == owner else read(p)), self.assertRaises(ValueError):
                check(inputs)

    def test_missing_library_window_host_input(self):
        self.receipts()
        receipt = self.root / 'executed-compileReleaseKotlin.json'
        original = json.loads(receipt.read_text())
        for name, expected in (
                ('NativeLibraryWindow.kt', 'missing selected Library window model/host'),
                ('NativeLibraryWindowHost.kt', 'missing selected Library window model/host'),
                ('LibraryTimeReadout.kt', 'missing or shadowed selected LibraryTimeReadout.kt')):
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
        bootstrap, = (p for p in inputs if p.name == 'ReverbWindowBootstrap.kt')
        source = bootstrap.read_text()
        gate.check_window_resource_getters(source)
        for name, target in (('reverbWindowBindings', 'bindings'), ('reverbSettingsSelectorResources', 'selectors')):
            line, = (line for line in source.splitlines() if line.startswith('internal val ' + name + ':'))
            self.assertIn('get() = WindowResources.' + target, line)
            wrong = line.replace('WindowResources.' + target, 'error("disconnected")')
            for decoy in ('// ' + line, '/*\n' + line + '\n*/'):
                with self.subTest(name=name, decoy=decoy), self.assertRaisesRegex(ValueError, 'disconnected window resource'):
                    gate.check_window_resource_getters(source.replace(line, decoy + '\n' + wrong))
        adapter, = (p for p in inputs if p.name == 'ClearanceDialBinding.kt')
        for filename in ('ClearanceDial.kt', 'ClearanceDialResources.kt', 'NativeSettingsCalibrationSlots.kt'):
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

    def test_visualization_mailbox_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, edges in (
                (False, 'Kotlin', {'ReverbService': ('read.belongsToVisualizationEpoch(registration.epoch)',
                                                  'visualizationCallbacks.publish(registration, frame)',
                                                  'visualizationCallbacks.dispatchPending(deliverVisualizationFrame)',
                                                  'mainHandler.post(this)'),
                                   'CaptureReadIdentity': ('visualizationEpoch == epoch',)}),
                (True, 'JavaWithJavac', {'IdentityFrameMailbox': ('registration.pending.set(frame)', 'isCurrent(r)) consume.accept'),
                                         'IdentityOwnerRegistry': ('owners.get(i) == owner',)})):
            paths = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            check = lambda inputs: gate.check_visualization_mailbox(inputs, root, java=java)
            check(paths)
            for name, needles in edges.items():
                path, = (p for p in paths if p.stem == name)
                for wrong in (paths - {path}, paths | {self.root / path.name}):
                    with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'wrong selected visualization mailbox'):
                        check(wrong)
                for edge in needles:
                    self.assertIn(edge, read(path))
                    new = 'active.pending.set(frame)' if edge == 'registration.pending.set(frame)' else 'unwired'
                    with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, new) if p == path else read(p)):
                        with self.assertRaisesRegex(ValueError, 'disconnected'):
                            check(paths)
            if not java:
                with self.assertRaisesRegex(ValueError, 'retired visualization mailbox'):
                    check(paths | {path.with_name('IdentityFrameMailbox.kt')})

    def test_about_repository_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task in ((False, 'Kotlin'), (True, 'JavaWithJavac')):
            receipt = self.root / ('executed-compileRelease' + task + '.json')
            inputs = {Path(p) for p in json.loads(read(receipt))['inputFiles']}
            check = lambda paths: gate.check_about_repository_sources(paths, root, java=java)
            check(inputs)
            src, = (p for p in inputs if p.stem == ('AboutRepositoryRow' if java else 'NativeAboutScreen'))
            for wrong in (inputs - {src}, inputs | {self.root / src.name}):
                with self.assertRaisesRegex(ValueError, 'About repository input'):
                    check(wrong)
            for path, old, new in ((
                    (src, 'implements AboutRoute.RepositoryPalette', 'implements Runnable'),
                    (src.parent / 'AboutRoute.java', 'instanceof RepositoryPalette', 'instanceof AboutRepositoryRow'),
                    (root / 'scripts/build_native_core_host.sh', 'classes+=(AboutRoute)', 'classes+=(AboutRepositoryRow)'),
                    (src, 'getChildAt(2) != slug', 'getChildAt(1) != slug'),
                    (src, 'bindRole(slug, TextViewTypography.BODY_SMALL)', 'bindRole(title, TextViewTypography.BODY_SMALL)'),
                    (src, 'rtl ? start - width : start', 'start'),
                    (src.parent / 'AboutRoute.java', 'valueOf(muted), dark', 'valueOf(primary), dark'),
                    (root / gate.RENDERER_SRC / 'about.rs', 'row_text(env, &row, &slug)', 'row_text(env, &row, &repository_title)'),
                    (root / gate.SUPPLIER_ROOT / 'cpp/about_route.cpp', 'id.repositoryPalette,link,dark', 'id.repositoryPalette,link,false'),
                ) if java else ((src, '"SmallThingz/reverb"', '"wrong"'),)):
                raw = read(path)
                self.assertIn(old, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)), self.assertRaises(ValueError):
                    check(inputs)

    def test_home_readout_formatter_and_shared_owner(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, name, disconnects in (
            (True, 'JavaWithJavac', [('NativeHomeReadouts', 'Float.floatToIntBits(seconds)')]),
            (False, 'Kotlin', [('NativeHomeScreen', 'NativeHomeReadouts(ReverbBufferReadoutRows)'),
                               ('NativeHomeScreen', 'if (recording || b.full)'),
                               ('CaptureExportDelivery', 'secondary?.let { NativeItem("home.secondary"')]),
        ):
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{name}.json'))['inputFiles']}
            check = lambda paths: gate.check_home_buffer_readouts(paths, root, java=java)
            check(inputs)
            if not java:
                with self.assertRaisesRegex(ValueError, 'retired Home'):
                    check(inputs | {self.root / 'NativeHomeReadouts.kt'})
            for stem, edge in disconnects:
                owner, = (p for p in inputs if p.stem == stem)
                for bad in (inputs - {owner}, inputs | {self.root / owner.name}):
                    with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                        check(bad)
                raw = read(owner)
                self.assertIn(edge, raw)
                with patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'unwired') if p == owner else read(p)), self.assertRaisesRegex(ValueError, 'disconnected Home'):
                    check(inputs)

    def test_selected_calibration_pulse_lifecycle(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_calibration_pulse_sources(paths, root)
        check(inputs)
        owner, = (p for p in inputs if p.stem == 'NativeCalibrationPressButton')
        for wrong in (inputs - {owner}, inputs | {self.root / owner.name}):
            with self.assertRaisesRegex(ValueError, 'calibration pulse'):
                check(wrong)
        for name, old, new in (
                ('NativeCalibrationPressButton', 'pulse.repeatMode = ValueAnimator.REVERSE', 'pulse.repeatMode = ValueAnimator.RESTART'),
                ('NativeCalibrationPressButton', 'if (heldPulse === pulse)', 'if (true)'),
                ('NativeCalibrationPressButton', 'retired = true\n        settleColors()', 'retired = true'),
                ('NativeCalibrationPressButton', '!retired && publication == pass', '!retired'),
                ('NativeSettingsCalibrationSlots', ' || button !== press || press.parent !== parent', ''),
                ('NativeCalibrationPressButton', 'pulse.duration = 900L', 'pulse.duration = 450L'),
                ('NativeCalibrationPressButton', 'super.onDraw(canvas)', 'postInvalidateOnAnimation(); super.onDraw(canvas)'),
                ('NativeReverbWindow', 'dialAllowed = dialAllowed', 'dialAllowed = true'),
                ('NativeSettingsCalibrationSlots', 'press.bindCurrent(item, dark, preview = preview)', 'press.bindCurrent(item, dark)'),
                ('ClearanceDialBinding', 'R.string.silence_sampling', 'R.string.silence_calibration_hint'),
                ('NativeOnboardingCalibrationBodySlots', 'inputAllowed = dispatch != null', 'inputAllowed = true')):
            p, = (f for f in inputs if f.stem == name)
            raw = read(p)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda f: raw.replace(old, new) if p == f else read(f)):
                with self.assertRaisesRegex(ValueError, 'calibration pulse'):
                    check(inputs)

    def test_shared_onboarding_pager_lifecycle(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        paths = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        for check in (gate.check_onboarding_pager_sources, gate.check_onboarding_back_sources,
                      gate.check_onboarding_accessibility_sources, gate.check_physical_action_sources,
                      gate.check_physical_compression, gate.check_compression_expansion_sources):
            check(paths, root)
        for name in ('NativeOnboardingPagerModel', 'NativeOnboardingPagerHost', 'NativeOnboardingBodySlots', 'NativeOnboardingLoading'):
            owner, = (p for p in paths if p.stem == name)
            for wrong in (paths - {owner}, paths | {self.root / owner.name}):
                with self.assertRaisesRegex(ValueError, 'pager source'):
                    gate.check_onboarding_pager_sources(wrong, root)
        for name, edge in (('NativeOnboardingBodySlots', 'entry.token === token'),
                           ('NativeOnboardingPagerHost', 'placedRevision == sceneRevision && matchesViewport()'),
                           ('NativeReverbWindow', 'createSlot = ::createReverbOnboardingSlot'),
                           ('NativeReverbWindow', 'onboardingLoading?.mounted != true'),
                           ('NativeOnboardingLoading', 'indicator = it'),
                           ('NativeOnboardingLoading', 'ViewCompat.setStateDescription(spinner, label)')):
            path, = (p for p in paths if p.stem == name)
            self.assertIn(edge, read(path))
            with patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'wrong') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'missing pager edge'):
                    gate.check_onboarding_pager_sources(paths, root)

    def test_compression_reveal_uses_shared_owner_on_both_routes(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, owner, cuts in [
                (False, 'Kotlin', 'NativeCompressionExpansion', [
                    ('NativeScreen', 'item.copy(enabled = false)'),
                    ('NativeOnboardingPagerHost', 'NativeCompressionExpansion(viewport, rows)'),
                    ('NativeReverbWindow', 'compressionExpansion.bind(page, "flac")'),
                    ('NativeCompressionExpansion', 'if (pending !== callback) return')]),
                (True, 'JavaWithJavac', 'CompressionRevealSpring', [('CompressionRevealSpring', 'goal + position * decay')])]:
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            check = lambda paths: gate.check_compression_expansion_sources(paths, root, java=java)
            check(inputs)
            path, = (p for p in inputs if p.stem == owner)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'compression motion'):
                    check(wrong)
            for name, fragment in cuts:
                path, = (p for p in inputs if p.stem == name)
                self.assertIn(fragment, read(path))
                with patch.object(Path, 'read_text', lambda p: read(p).replace(fragment, 'disconnected') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected compression'):
                        check(inputs)

    def test_about_ownership_selected_kotlin_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda: gate.check_about_repository_sources(inputs, root)
        check()
        gate.check_screen_result_sources(inputs, root)
        gate.check_onboarding_back_sources(inputs, root)
        for name, old, new in (
                ('NativeAboutScreen', 'publish(version)', 'error("no page")'),
                ('ReverbAboutBindings', 'R.id.about_handle', 'R.id.about_scroll'),
                ('NativeAboutBackdrop', 'AboutBackdrop.replay(bytes', 'unvalidated(bytes'),
                ('NativeReverbWindow', 'scroll === viewport', 'true'),
                ('MainActivity', 'createNativeAboutScreen(host)', 'owner("home")')):
            path, = (p for p in inputs if p.stem == name)
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(name=name), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'disconnected About'):
                    check()

    def test_about_repository_current_abi(self):
        blocks = dict(fixture_blocks(listener()))
        gate.check_dex(blocks.items())
        for owner, token in ((gate.MIGRATED[gate.ABOUT], gate.ABOUT_CREATE),
                             ('Lfixture/AboutCaller;', gate.ABOUT_CREATE),
                             (gate.ABOUT_ROW, 'bind'), (gate.ABOUT_ROUTE, 'repositoryPalette')):
            self.assertIn(token, blocks[owner])
            bad = dict(blocks)
            bad[owner] = bad[owner].replace(token, 'missingFixtureMethod')
            with self.assertRaises(ValueError):
                gate.check_dex(bad.items())

    def test_saved_ui_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_saved_ui_sources(paths, root)
        check(inputs)
        for name in ('NativeListViewportPosition', 'SavedNavigationModels', 'NativeMainScreenSavedState', 'NativeLibrarySavedScrollPosition',
                     'LegacyReverbSavedState', 'LegacyReverbSavedStateRegistry'):
            path, = (p for p in inputs if p.stem == name)
            for bad in (inputs - {path}, inputs | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'saved UI'):
                    check(bad)
        with self.assertRaisesRegex(ValueError, 'saved UI'):
            check(inputs | {self.root / 'SavedScrollModels.kt'})
        unwrap, = (p for p in inputs if p.stem == 'LegacyReleasedStateValue')
        qa = root / 'app/src/reliability/java/app/smallthingz/reverb' / unwrap.name
        with self.assertRaisesRegex(ValueError, 'saved UI'):
            check((inputs - {unwrap}) | {qa})
        for name, old, new in (('native-core', 'NativeListViewportPosition.kt', 'Ignored.kt'),
                               ('NativeSavedStateMigration', 'restored.main?.toBundle()', 'Bundle()'),
                               ('LegacyReverbSavedStateRegistry', 'root?.get(key)', 'null'),
                               ('LegacyReverbSavedStateRegistry', 'SaveableStateRegistry:Dialog:$uuid', 'SaveableStateRegistry:Dialog:fixed'),
                               ('LegacyReverbSavedState', 'if (result != null) consume(slot)', 'if (true) consume(slot)'),
                               ('LegacyReverbSavedState', 'remaining.takeUnless', 'values.takeUnless'),
                               ('LegacyReverbSavedState', 'policy.bufferSlot(policy.unwrap(it))', 'policy.bufferSlot(it)'),
                               ('LegacyReverbSavedState', 'policy.acceptsTile(it)', 'true'),
                               ('LegacyReverbSavedState', 'policy.acceptsDraft(it)', 'policy.acceptsTile(it)'),
                               ('NativeSavedStateMigration', 'import app.smallthingz.nativecomponents.reverb.Released012UiValues',
                                'import wrong.Released012UiValues'),
                               ('LegacyReverbSavedState', 'navigation.copy(showIncidents = it)', 'navigation.copy(showLibrary = it)'),
                               ('NativeMainScreenSavedState', 'if (it.containsKey("empty")) it.getInt("empty") else null', 'it.getInt("empty")'),
                               ('NativeMainScreenSavedState', 'it.getString("pending_reveal")', 'bundle.getString("pending_reveal")'),
                               ('NativeMainScreenSavedState', 'value?.takeIf { it.size == 2 }', 'value?.takeIf { it.size >= 2 }'),
                               ('NativeMainScreenSavedState', 'writeSettingsReadingPosition(this, it.copyOf(), subject)', 'writeSettingsReadingPosition(this, it, subject)'),
                               ('NativeSettingsScreen', 'if (active && !closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()',
                                'activity.currentFocus?.clearFocus()'),
                               ('NativeSettingsScreen', 'active && !closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()',
                                '!closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()'),
                               ('NativeSettingsScreen', 'active && !closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()',
                                'active && host.isCurrentRoute) activity.currentFocus?.clearFocus()'),
                               ('NativeSettingsScreen', 'active && !closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()',
                                'active && !closed) activity.currentFocus?.clearFocus()'),
                               ('NativeSettingsScreen', 'o == null || !o.state.hydrated', 'o == null || !ready'),
                               ('NativeSettingsScreen', 'val editable = ready && !o.state.persisting', 'val editable = !o.state.persisting'),
                               ('NativeSettingsScreen', 'if (ready && restorePosition)', 'if (restorePosition)'),
                               ('NativeSettingsScreen', 'if (ready && pendingRetentionTarget != null)', 'if (pendingRetentionTarget != null)'),
                               ('NativeSettingsScreen', 'val editable = ready && !state.persisting', 'val editable = !state.persisting'),
                               ('NativeSettingsScreen', 'if (!ready) null else o.notificationEditRevision()', 'o.notificationEditRevision()'),
                               ('NativeSettingsScreen', 'if (!ready) null else inline.wheelOwner(maximum)', 'inline.wheelOwner(maximum)'),
                               ('NativeSettingsScreen', 'defaultEnabled = ready', 'defaultEnabled = true'),
                               ('NativeSettingsScreen', 'enabled = ready && !inline.target.busy', 'enabled = !inline.target.busy'),
                               ('NativeSettingsScreen', 'ready && choice.loaded && !choice.saving', 'choice.loaded && !choice.saving'),
                               ('NativeSettingsScreen', 'result.page(editorsReady = ready &&', 'result.page(editorsReady ='),
                               ('NativeSettingsScreen', 'it.setActive(true)', 'Unit'),
                               ('NativeSettingsScreen', 'if (!host.isCurrentRoute) it.setActive(false)', 'Unit'),
                               ('NativeSettingsScreen', 'if (!host.isCurrentRoute) it.setActive(false)', 'it.setActive(false)'),
                               ('NativeSettingsScreen', '!current.active && !current.persisting', '!current.active'),
                               ('NativeSettingsScreen', 'owner?.state?.active == false', 'false'),
                               ('NativeSettingsScreen', 'o.start {\n                discardInactiveEditorOverrides(o)', 'o.start {\n                Unit'),
                               ('NativeSettingsScreen', 'if (active && !closed && host.isCurrentRoute) {\n                        readyToLeave = true',
                                'if (true) {\n                        readyToLeave = true'),
                               ('NativeSettingsScreen', 'restoredSettingsReadingPosition(state)', 'null'),
                               ('NativeSettingsScreen', 'retainedSettingsReadingPosition(saved)', 'saved'),
                               ('NativeSettingsScreen', 'settingsReadingIndex(sectionRows, saved, positionSubject)', 'saved[0]'),
                               ('NativeSettingsScreen', 'if (index < 0)', 'if (false)'),
                               ('NativeSettingsScreen', 'position = intArrayOf(index, offset)', 'position = saved'),
                               ('NativeReverbWindow', 'request.rows.any { id -> items.none { it.id == id } }', 'false'),
                               ('NativeMainScreenSavedState', 'restoredSettingsReadingSubject(saved))', 'null)'),
                               ('MainActivity', 'pendingState.putBundle("settings", settingsPosition)', 'pendingState.remove("settings")')):
            path = root / 'scripts/native-core.gradle' if name == 'native-core' else next(p for p in inputs if p.stem == name)
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'saved UI'):
                    check(inputs)

    def test_settings_reading_subject_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseJavaWithJavac.json'))['inputFiles']}
        check = lambda paths: gate.check_saved_ui_sources(paths, root, java=True)
        check(inputs)
        path, = (p for p in inputs if p.stem == 'SettingsReadingPosition')
        for bad in (inputs - {path}, inputs | {self.root / path.name}):
            with self.assertRaisesRegex(ValueError, 'saved UI'): check(bad)
        raw = read(path)
        for old, new in (('return found;', 'return previous;'),
                         ('if (found >= 0) return -1;', 'if (found >= 0) return found;'),
                         ('subject != null || previous == index', 'previous == index')):
            self.assertEqual(1, raw.count(old))
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'saved UI'): check(inputs)

    def test_production_screen_state_entries_share_selected_suppliers(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        kt = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        java = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseJavaWithJavac.json'))['inputFiles']}
        def check():
            gate.check_saved_ui_sources(kt, root)
            gate.check_saved_ui_sources(java, root, java=True)
            gate.check_onboarding_pager_sources(kt, root)
            gate.check_onboarding_pager_sources(java, root, java=True)
            gate.check_screen_result_sources(kt, root)
            gate.check_screen_result_sources(java, root, java=True)
        check()
        for name in ('MainActivity', 'NativeOnboardingScreen', 'NativeSettingsScreen',
                     'NativeSavedStateMigration', 'NativeMainScreenSavedState'):
            path, = (p for p in kt if p.stem == name)
            for wrong in (kt - {path}, kt | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'saved UI'):
                    gate.check_saved_ui_sources(wrong, root)
        entry, = (p for p in java if p.stem == 'ReverbEntryWindow')
        with self.assertRaisesRegex(ValueError, 'saved UI'):
            gate.check_saved_ui_sources(java - {entry}, root, java=True)
        for name, old, new in (
                ('MainActivity', '"onboarding" -> NativeOnboardingScreen(host)', '"onboarding" -> NativeSettingsScreen(host)'),
                ('MainActivity', 'pendingState.getBundle(name)?.let(screen::restoreState)', 'Unit'),
                ('MainActivity', 'screen.saveState()?.let { putBundle(route, it) }', 'Unit'),
                ('NativeOnboardingScreen', 'onboardingViewportSnapshot(currentPage, offsetFraction, vertical.copyOf())',
                 'onboardingViewportSnapshot(currentPage, offsetFraction, vertical)'),
                ('NativeSavedStateMigration', 'onboardingViewportSnapshot(it.page, it.offsetFraction, it.verticalPositions.toIntArray())', 'Bundle()'),
                ('NativeMainScreenSavedState', 'putFloat("offset", offset)', 'putFloat("offset", 0f)'),
                ('ReverbEntryWindow', 'super.onCreate(savedState);', '/* disconnected registry restoration */')):
            path, = (p for p in kt | java if p.stem == name)
            raw = read(path)
            self.assertEqual(1, raw.count(old))
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaises((ValueError, AssertionError)): check()
        manifest = root / 'app/src/main/AndroidManifest.xml'
        raw = read(manifest)
        with patch.object(Path, 'read_text', lambda p: raw.replace('android.intent.category.LAUNCHER', 'fixture.NO_LAUNCHER') if p == manifest else read(p)):
            with self.assertRaisesRegex(ValueError, 'saved UI'): check()

    def test_screen_result_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, owners, changes in (
            (True, 'JavaWithJavac', ['NativeRouteStack'], [('NativeRouteStack', 'depth - 2', 'depth - 1'),
                 ('NativeRouteStack', 'entries[i] == id', 'i == id')]),
            (False, 'Kotlin', ['NativeScreenRequests', 'NativeScreenResultHost', 'NativeScreenLifecycle'], [
                 ('NativeScreenRequests', '=== caller', '!= null'),
                 ('NativeScreenRequests', 'pending.remove(key)', 'pending[key]'),
                 ('NativeScreenRequests', 'routes.containsRoute(request.route)', 'true'),
                 ('NativeScreenResultHost', 'request.key in launchers', 'false'),
                 ('NativeScreenResultHost', 'registering = false', 'registering = true'),
                 ('NativeScreenResultHost', 'if (inCallback) launchedCode', 'if (false) launchedCode'),
                 ('MainActivity', 'resultHost.restoreRegistrations()', 'Unit'),
                 ('MainActivity', 'routes.previousRoute() == "home"', 'routes.current == "home"')])):
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{suffix}.json'))['inputFiles']}
            check = lambda paths: gate.check_screen_result_sources(paths, root, java=java)
            check(inputs)
            for name in owners:
                owner, = (p for p in inputs if p.stem == name)
                for wrong in (inputs - {owner}, inputs | {self.root / owner.name}):
                    with self.assertRaisesRegex(ValueError, 'screen result'):
                        check(wrong)
            for name, old, new in changes:
                path = next(p for p in inputs if p.stem == name)
                raw = read(path)
                self.assertIn(old, raw)
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'screen result'):
                        check(inputs)

    def test_library_editor_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, owner, changes in (
            (True, 'JavaWithJavac', 'LibraryEditorRevision', [('LibraryEditorRevision', 'frame, identity);', 'frame, id);'),
                ('LibraryEditorRevision', 'putInt(0, utf8.length)', 'putInt(0, value.length())'),
                ('LibraryEditorRevision', 'putLong(8, durationMillis)', 'putLong(8, bytes)'),
                ('LibraryEditorRevision', 'getUrlEncoder().withoutPadding()', 'getEncoder()')]),
            (False, 'Kotlin', 'NativeLibraryEditors', [('NativeLibraryEditors', 'catalogReady && !rangeLoading', 'catalogReady'),
                ('NativeLibraryScreen', 'selected?.editorRevision, editorOwner', 'selected?.editorRevision, null'),
                ('NativeLibraryScreen', 'handlers[id] = run', 'handlers[restoreKey] = run'),
                ('NativeLibraryViewport', 'domain.revision(it) == position.getString("anchor_revision")', 'true'),
                ('NativeLibraryScreen', 'NativeLibraryViewport(host, ReverbLibraryViewportDomain)', 'dummy(host)'),
                ('NativeReverbWindow', 'val item = models[key]', 'val item = models.values.firstOrNull()'),
                ('MountedEditorSnapshot', 'models.putIfAbsent(item.savedEditorKey(), item)', 'models[item.savedEditorKey()] = item'),
                ('NativeReverbWindow', 'items === owner.publication', 'true'),
                ('NativeReverbWindow', 'layer.findViewWithTag<View>(item.id) !== editor', 'false')])):
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{suffix}.json'))['inputFiles']}
            check = lambda paths: gate.check_library_editor_sources(paths, root, java=java)
            check(inputs)
            path, = (p for p in inputs if p.stem == owner)
            for bad in (inputs - {path}, inputs | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'library editor'):
                    check(bad)
            if not java:
                view = next(p for p in inputs if p.name == 'NativeLibraryViewport.kt')
                stale = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1] / view.name
                for bad in (inputs - {view}, inputs | {stale}, inputs - {view} | {stale}):
                    with self.assertRaisesRegex(ValueError, 'library editor'):
                        check(bad)
            for name, old, new in changes:
                path = next(p for p in inputs if p.stem == name)
                raw = read(path)
                self.assertIn(old, raw)
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'library editor'):
                        check(inputs)

    def test_incident_viewport_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, changes in (
            (True, 'JavaWithJavac', [('NativeIncidentViewportState', 'measured[0] >= rows.size()', 'false'),
                                    ('NativeIncidentViewportState', 'rows.get(index)', 'rows.get(0)'),
                                    ('NativeIncidentViewportState', 'anchor == null ? -1 : rows.indexOf(anchor)', 'rows.indexOf(anchor)'),
                                    ('NativeIncidentViewportState', 'rows, anchored, offset', 'rows, index, offset')]),
            (False, 'Kotlin', [('NativeIncidentsScreen', '!choosingDay && deleting == null', '!choosingDay'),
                               ('NativeIncidentsScreen', 'viewport.stop(host, host.isCurrentRoute)', 'viewport.stop(host, true)'),
                               ('MainActivity', 'renderer.viewportPosition(destination, rows)', 'null'),
                               ('MainActivity', 'screen.saveState()?.let', 'null?.let'),
                               ('NativeReverbWindow', 'measuredIncidentRows != request.rows', 'false')])):
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{suffix}.json'))['inputFiles']}
            check = lambda paths: gate.check_incident_viewport_sources(paths, root, java=java)
            check(inputs)
            owner = next(p for p in inputs if p.stem == ('NativeIncidentViewportState' if java else 'NativeIncidentsScreen'))
            for bad in (inputs - {owner}, inputs | {self.root / owner.name}):
                with self.assertRaisesRegex(ValueError, 'incident viewport'):
                    check(bad)
            if not java:
                with self.assertRaisesRegex(ValueError, 'incident viewport'):
                    check(inputs | {self.root / 'NativeIncidentViewportState.kt'})
            for name, old, new in changes:
                path = next(p for p in inputs if p.stem == name)
                raw = read(path)
                self.assertIn(old, raw)
                with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'incident viewport'):
                        check(inputs)

    def test_display_night_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_display_night_sources(paths, root)
        check(inputs)
        observer, = (p for p in inputs if p.stem == 'DisplayAreaNightObserver')
        for bad in (inputs - {observer}, inputs | {self.root / observer.name},
                    inputs | {self.root / 'RecorderDisplayNightObserver.kt'}, inputs | {self.root / 'ReverbApplication.kt'}):
            with self.assertRaisesRegex(ValueError, 'display night'):
                check(bad)
        for name, old, new in (('native-core', 'platform/android-coroutines', 'platform/android'),
                               ('NativeRecorderApplication', 'DisplayAreaNightObserver.create(this)', 'null'),
                               ('DisplayAreaNightObserver', 'area.registerComponentCallbacks(it)', 'context.registerComponentCallbacks(it)'),
                               ('DisplayAreaNightObserver', 'it.resample()', 'Unit'),
                               ('DisplayAreaNightObserver', 'newConfig.isDisplayDark()', 'false'),
                               ('MainActivity', 'displayNightObserver?.dark?.value ?:', 'null ?:'),
                               ('BootCaptureResumeHost', '.nativeIsDark(displayDark)', '.nativeIsDark(false)')):
            path = root / 'scripts/native-core.gradle' if name == 'native-core' else next(p for p in inputs if p.stem == name)
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'display night'):
                    check(inputs)

    def test_renderer_production_feature_contract(self):
        root = Path(gate.__file__).resolve().parents[1]
        check = lambda: gate.check_renderer_feature_contract(root)
        check()
        read = Path.read_text
        manifest = root / 'app/src/main/rust/reverb-ui/Cargo.toml'
        entry = root / 'app/src/main/cpp/CMakeLists.txt'
        link = root / gate.SUPPLIER_ROOT / 'reverb-android.cmake'
        for path, old, new in (
                (manifest, '["reverb"]', '["reverb", "mail"]'),
                (manifest, 'default-features = false', 'default-features = true'),
                (manifest, '["raster", "text-field-declaration"]', '["raster", "linux-jvm-host"]'),
                (manifest, '[features]', '[features]\ndefault = ["fine-seek-host-probes"]'),
                (manifest, '[dependencies]', """[target.'cfg(target_os="android")'.dependencies.extra]
package = "native-ui"
features = ["linux-jvm-host"]
[dependencies]"""),
                (entry, '/app/src/main/rust/reverb-ui', '/app/src/test/rust/reverb-ui'),
                (link, 'cargo build ${reverb_std_flags}', 'cargo build --all-features ${reverb_std_flags}'),
                (link, 'set(reverb_std_flags)', 'set(reverb_std_flags --features fine-seek-host-probes)'),
                (link, '--manifest-path "${reverb_crate}/Cargo.toml"', '--manifest-path "${reverb_repo}/Cargo.toml"')):
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=new), patch.object(Path,'read_text',lambda p: raw.replace(old,new) if p == path else read(p)):
                with self.assertRaises(ValueError):
                    check()
        for selector in ('cfg(target_os = "android")', 'cfg(unix)', 'cfg(not(target_os = "linux"))'):
            extra = f"\n[target.'{selector}'.dependencies]\nunreviewed = '1'\n"
            with self.subTest(selector=selector), patch.object(Path,'read_text',lambda p: read(p) + extra if p == manifest else read(p)):
                with self.assertRaisesRegex(ValueError, 'unreviewed direct production'):
                    check()
        extra = """\n[target.'cfg(target_os = "linux")'.dependencies]
native-ui = {path="../../../../../native-ui/crates/native-ui", features=["linux-jvm-host"]}
[target.'cfg(target_os = "android")'.dev-dependencies]
test-only = "1"
"""
        with patch.object(Path,'read_text',lambda p: read(p) + extra if p == manifest else read(p)):
            check()

    def test_shell_surfaces_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_shell_surfaces(paths, root)
        check(inputs)
        for name in ('NativeFeedbackOverlay', 'NativeHomeRangeFooter', 'RecordingFeedback'):
            owner, = (p for p in inputs if p.stem == name)
            for wrong in (inputs - {owner}, inputs | {self.root / owner.name}):
                with self.assertRaisesRegex(ValueError, 'shell surface'):
                    check(wrong)
        with self.assertRaisesRegex(ValueError, 'shell surface'):
            check(inputs | {self.root / 'AppFeedback.kt'})
        retired = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/RecordingFeedback.kt'
        owner, = (p for p in inputs if p.name == retired.name)
        with self.assertRaisesRegex(ValueError, 'shell surface'):
            check((inputs - {owner}) | {retired})
        for name, old in (('MainActivity', 'acknowledge = AppFeedbackCenter::acknowledge'),
                          ('NativeOnboardingScreen', 'AppFeedbackCenter.acknowledgeDisplayed(event)'),
                          ('RecordingFeedback', 'containsControls = false'),
                          ('NativeReverbWindow', 'footer?.bind(items, actionFocus)'),
                          ('NativeReverbWindow', 'R.drawable.ic_qs_one_shot'), ('NativeReverbWindow', 'it.tone.name'),
                          ('NativeHomeRangeFooter', 'isAttachedToWindow && isEnabled'),
                          ('NativeHomeRangeFooter', 'keys.bind(export, "home", "range.submit")'),
                          ('NativeReverbWindow', 'reverbTypography'), ('NativeFeedbackOverlay', 'childCount == 1'),
                          ('NativeFeedbackOverlay', 'getChildAt(0)'), ('NativeFeedbackOverlay', 'TextViewTypography.BODY_MEDIUM'),
                          ('NativeFeedbackOverlay', 'toneName(it)'), ('NativeFeedbackOverlay', 'next === card'),
                          ('NativeFeedbackOverlay', 'motion.frame(timeNanos, ReverbDurationScale.read(host.context))')):
            path, = (p for p in inputs if p.stem == name)
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(edge=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, 'DISCONNECTED') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'shell surface'):
                    check(inputs)

        overlay, = (p for p in inputs if p.stem == 'NativeFeedbackOverlay')
        renderer = root / gate.RENDERER_SRC / 'feedback.rs'
        for path, old, new in ((overlay, 'shieldTouch(this, label)', 'shieldTouch(host, label)'),
                               (overlay, 'label.setOnTouchListener', 'face.setOnTouchListener'),
                               (overlay, 'if (card !== face)', 'if (card === face)'),
                               (overlay, 'MotionEvent.ACTION_DOWN ->', 'MotionEvent.ACTION_MOVE ->'),
                               (overlay, 'fill.cornerRadius', '16f'),
                               (overlay, 'else -> accepted', 'else -> true'),
                               (overlay, 'var accepted = false', 'label.isClickable = true; var accepted = false'),
                               (renderer, 'Material::Feedback(fill)', 'Material::Group'),
                               (renderer, '(fill, ink) = feedback_palette', '(ink, fill) = feedback_palette'),
                               (renderer, 'ink as i32', 'fill as i32'),
                               (renderer, '&context, dark, &tone', '&parent, dark, &tone'),
                               (renderer, 'mod feedback_palette;', 'mod unused_palette;'),
                               (renderer.with_name('feedback_palette.rs'), 'read(fill)?, read(ink)?', 'read(ink)?, read(fill)?'),
                               (renderer.with_name('appearance.rs'), 'Self::Feedback(fill) => (fill, 18.0)', 'Self::Feedback(_) => (theme.group, 18.0)'),
                               (renderer.with_name('appearance.rs'), 'let grouped = matches!(material, Material::Group | Material::RecordingGroup);',
                                'let grouped = matches!(material, Material::Group | Material::RecordingGroup | Material::Feedback(_));'),
                               (overlay, 'MATCH_PARENT, WRAP_CONTENT', 'WRAP_CONTENT, WRAP_CONTENT'),
                               (renderer, '(-1).into(), (-2).into()', '(-2).into(), (-2).into()'),
                               (renderer, 'start.into(), inset.into(), inset.into()', 'inset.into(), inset.into(), start.into()')):
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(geometry=new), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'shell surface'):
                    check(inputs)

    def test_playback_clock_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, suffix, name, mutations in (
                (True, 'JavaWithJavac', 'PlaybackPositionMath', [('PlaybackPositionMath', 'now < sampled')]),
                (False, 'Kotlin', 'PlaybackTransportClock', [('PlaybackTransportClock', 'next.epoch < previous.epoch'),
                     ('PlaybackTransportClock', 'else heldPositionMillis'), ('NativeHomeRangePreview', 'renderAnchor(next)'),
                     ('NativeLibraryRange', 'state.playbackAnchor?.positionAt'), ('RecordingPlaybackService', 'playbackAnchor = anchor')])):
            inputs = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{suffix}.json'))['inputFiles']}
            check = lambda paths: gate.check_playback_clock_sources(paths, root, java=java)
            check(inputs)
            owner, = (p for p in inputs if p.stem == name)
            negatives = [inputs - {owner}, inputs | {self.root / owner.name}]
            if not java:
                negatives.append(inputs | {self.root / 'RecordingPlaybackClock.kt'})
            for paths in negatives:
                with self.assertRaisesRegex(ValueError, 'playback clock'):
                    check(paths)
            for stem, edge in mutations:
                path, = (p for p in inputs if p.stem == stem)
                raw = read(path)
                self.assertIn(edge, raw)
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: raw.replace(edge, 'DISCONNECTED') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'playback clock'):
                        check(inputs)
            if not java:
                preview, = (p for p in inputs if p.stem == 'NativeHomeRangePreview')
                raw = read(preview)
                # Both seconds arguments have the same type; a swap must break the producer edge.
                swapped = re.sub(r'sample\.(positionSeconds|queuedUntilSeconds)\b',
                                 lambda m: 'sample.' + ('queuedUntilSeconds' if m[1] == 'positionSeconds' else 'positionSeconds'), raw)
                self.assertNotEqual(raw, swapped)
                with patch.object(Path, 'read_text', lambda p: swapped if p == preview else read(p)):
                    with self.assertRaisesRegex(ValueError, 'playback clock consumer: NativeHomeRangePreview'):
                        check(inputs)

    def test_recording_cleanup_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        inputs = {Path(p) for p in json.loads(read(self.root / 'executed-compileReleaseKotlin.json'))['inputFiles']}
        check = lambda paths: gate.check_recording_cleanup_sources(paths, root)
        check(inputs)
        owner, = (p for p in inputs if p.stem == 'RecordingReadCleanup')
        for paths in (inputs - {owner}, inputs | {self.root / owner.name},
                      inputs | {self.root / 'RecordingCleanupOracleNames.kt'},
                      inputs | {self.root / 'RecorderResourceCleanup.kt'}):
            with self.assertRaisesRegex(ValueError, 'recording cleanup'):
                check(paths)
        for name, old in (('DocumentNativeIdentity', 'release = { it.close() }'),
                          ('OptionalRecordingProbeCleanup', 'recordUnexpectedErrorInBackground(appContext, source, error)'),
                          ('CloseableOwnership', 'closePreservingPrimaryFailure(primaryFailure) { release(owner) }'),
                          ('ClosePreservingPrimaryFailure', 'closeError !== primary'),
                          ('native-core', 'OptionalRecordingProbeCleanup')):
            path = root / 'scripts/native-core.gradle' if name == 'native-core' else next(p for p in inputs if p.stem == name)
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(name=name), patch.object(Path, 'read_text', lambda p: raw.replace(old, 'RecordingReadCleanup') if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'recording cleanup'):
                    check(inputs)

    def test_no_replace_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, edges in (
                (False, 'Kotlin', {'RecordingRenameConsent': 'catch (failure: NoReplaceMoveNameTooLong)',
                                   'RecordingFiles': 'attemptRecordingRenameMove { NoReplaceFileMove.moveFileWithoutOverwrite',
                                   'RecordingRepository': 'restoreMove(claim, original)',
                                   'DeletionClaimCopyRecovery': 'catch (_: NoReplaceMoveUnsupported)'}),
                (True, 'JavaWithJavac', {'NoReplaceFileMove': 'if (status == NO_REPLACE_MOVE_NAME_TOO_LONG)',
                                         'NoReplaceMoveJni': None})):
            paths = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            def check(inputs):
                gate.check_no_replace_sources(inputs, root, java=java)
            check(paths)
            mutations = []
            for name, edge in edges.items():
                origin, = (p for p in paths if p.stem == name)
                for wrong in (paths - {origin}, paths | {self.root / origin.name}):
                    with self.subTest(origin=name), self.assertRaisesRegex(ValueError, 'missing or shadowed no-replace'):
                        check(wrong)
                if edge:
                    mutations.append((origin, edge))
            if java:
                adapter, = (p for p in paths if p.stem == 'NoReplaceFileMove')
                mutations.extend(((adapter, 'if (loadFailure != null) throw new IOException'),
                                  (adapter, 'NoReplaceMoveJni.renameNoReplace(directory, oldName, newName)'),
                                  (root / gate.SUPPLIER_ROOT / 'cpp/no_replace_file_move.c', 'close(directory) != 0 && result <= 0')))
            else:
                with self.assertRaisesRegex(ValueError, 'retired no-replace'):
                    check(paths | {self.root / 'NoReplaceFileMove.kt'})
            for path, edge in mutations:
                self.assertIn(edge, read(path))
                with self.subTest(edge=edge), patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == path else read(p)):
                    with self.assertRaisesRegex(ValueError, 'disconnected no-replace'):
                        check(paths)

    def test_shuttle_worker_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        read = Path.read_text
        for java, task, edges in (
                (False, 'Kotlin', {'RangeExportAudio': 'ShuttlePcmBinding.worker.openRun()',
                                   'ShuttlePhaseAlignment': 'ShuttlePcmBinding.worker.coarsePhase',
                                   'PcmRateConverter': 'PcmRateConverter.kernelTableForShuttle()',
                                   'PcmConversionAdmission': 'pcmConversionAdmission.get()?.invoke()'}),
                (True, 'JavaWithJavac', {'ShuttlePcmWorker': 'kernelTable.get(), admission',
                                         'ShuttlePcmJni': None})):
            paths = {Path(p) for p in json.loads(read(self.root / f'executed-compileRelease{task}.json'))['inputFiles']}
            def check(inputs):
                gate.check_shuttle_worker_sources(inputs, root, java=java)
            check(paths)
            for name, edge in edges.items():
                origin, = (p for p in paths if p.stem == name)
                for wrong in (paths - {origin}, paths | {self.root / origin.name}):
                    with self.subTest(origin=name), self.assertRaisesRegex(ValueError, 'missing or shadowed shuttle'):
                        check(wrong)
                if edge:
                    self.assertIn(edge, read(origin))
                    with patch.object(Path, 'read_text', lambda p: read(p).replace(edge, 'unwired') if p == origin else read(p)):
                        with self.assertRaisesRegex(ValueError, 'disconnected shuttle'):
                            check(paths)
            if not java:
                with self.assertRaisesRegex(ValueError, 'retired or shadow shuttle'):
                    check(paths | {origin.with_name('ShuttlePcmNative.kt')})

    def test_silence_fft_selected_sources(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        def roster(task):
            return {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
        kt = root / 'app/src/main/java/app/smallthingz/reverb/SilenceGate.kt'
        platform = root / gate.SUPPLIER_ROOT
        java = platform / 'java' / (gate.VIS_FFT[1:-1] + '.java')
        for task, path in [('Kotlin', kt), ('JavaWithJavac', java)]:
            inputs = roster(task)
            is_java = path == java
            gate.check_silence_fft_sources(inputs, root, java=is_java)
            for wrong in (inputs - {path}, inputs | {self.root / path.name}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                    gate.check_silence_fft_sources(wrong, root, java=is_java)
        gate.check_supplier_source(java.read_text(), gate.VIS_FFT)
        roster_kt = roster('Kotlin')
        raw_java = java.read_text().replace('double[] real', 'float[] real')
        with self.assertRaisesRegex(ValueError, 'native declarations'):
            gate.check_supplier_source(raw_java, gate.VIS_FFT)
        read = Path.read_text
        call = 'VisualizationFft.silencePowersBitReversed(real, imaginary, cosine, sine, scale)'
        for path, old, new in (
                (kt, call, 'if (false) ' + call), (kt, call, 'VisualizationFft.transform256(real, imaginary, cosine, sine)'),
                (kt, 'real[reverse[index].toInt()]', 'real[index]'), (kt, 'imaginary.fill(0.0)', 'Unit'),
                (platform / 'cpp/visualization_fft.c', 'silence_butterflies(n, re, im, cs, sn);', '(void)n;'),
                (kt, 'DoubleArray(size + 2)', 'DoubleArray(size)'), (kt, 'real[binCount + bin]', 'real[bin]'),
                (kt, 'power >= rawPower(i - 1)', 'power >= real[i - 1]'),
                (kt, 'rawPower(nyquistBin - bin + 1)', 'real[nyquistBin - bin + 1]'),
                (kt, 'real[bin] -= projectedReal', 'real[binCount + bin] -= projectedReal'),
                (kt, 'cosine, sine, scale)', 'cosine, sine, 1.0)'),
                (platform / 'cpp/visualization_fft.c', 're[half + 1 + i] =', 're[i] ='),
                (platform / 'cpp/visualization_fft.c', 'i == 0 || i == half', 'i == 0'),
                (platform / 'cpp/visualization_fft.c', 'length <= n; length *= 2', 'length < n; length *= 2'),
                (platform / 'reverb-android.cmake', 'cpp/visualization_fft.c" PROPERTIES', 'cpp/unused.c" PROPERTIES'),
                (root / 'scripts/build_native_core_host.sh', 'cpp/visualization_fft.c', 'cpp/unused.c'),
                (root / 'scripts/build_native_core_host.sh', '-ffp-contract=off', '-ffp-contract=fast')):
            raw = read(path)
            self.assertIn(old, raw)
            with self.subTest(path=path.name, old=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, 'silence FFT'):
                    gate.check_silence_fft_sources(roster_kt, root)

    def test_silence_fft_current_abi(self):
        owner, name, sig = gate.VIS_FFT, gate.SILENCE_FFT, '([D[D[D[DD)V'
        caller = 'Lfixture/SilenceCaller;'
        good = dict(fixture_blocks(listener()))
        gate.check_dex(good.items())
        for bad, why in (({k: v for k, v in good.items() if k != caller}, 'missing external silence FFT'),
                         (good | {owner: good[owner] + method('silenceRealBitReversed', '([D[D[D[D)V', 'PUBLIC STATIC NATIVE')}, 'unexpected native methods'),
                         (good | {caller: good[caller] + call(owner, 'silenceRealBitReversed', '([D[D[D[D)V').replace('invoke-direct', 'invoke-static')}, 'obsolete silence FFT invocation'),
                         (good | {owner: good[owner].replace(sig, '([F[F[F[F)V')}, name),
                         (good | {caller: good[caller].replace(sig, '([F[F[F[F)V')}, 'incompatible control invocation'),
                         (good | {owner: good[owner] + method(name, '([F[F[F[F)V', 'PUBLIC STATIC NATIVE')}, 'ambiguous JNI export')):
            with self.assertRaisesRegex(ValueError, why):
                gate.check_dex(bad.items())
        exports = gate.CURRENT_EXPORTS
        short = 'Java_' + owner[1:-1].replace('/', '_') + '_' + name
        symbols = {'Java_' + o[1:-1].replace('/', '_') + '_' + n for o in gate.library_owners(gate.MOVE_LIB, 'current') for n in exports[o]}
        self.assertIn(short, symbols)
        path = self.root / gate.MOVE_LIB
        path.write_bytes(b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\x3e\x00')
        report = '\n'.join('FUNC GLOBAL DEFAULT 12 ' + sym for sym in symbols - {short})
        with self.assertRaisesRegex(ValueError, 'missing JNI export ' + short):
            gate.check_library(path, 'x86_64', report=report)
        dyn = "Symbol table '.dynsym'\nDynamic section at offset 0\n1: 0 8 FUNC GLOBAL DEFAULT 12 " + short
        obsolete = short.replace('silencePowersBitReversed', 'silenceRealBitReversed')
        with self.assertRaisesRegex(ValueError, 'unexpected JNI definition ' + obsolete):
            gate.check_surface_linkage('fixture', {gate.MOVE_LIB: dyn + '\n2: 0 8 FUNC GLOBAL DEFAULT 12 ' + obsolete})
        for library, symbol in ((gate.RENDERER_LIB, short), ('libother.so', short), (gate.MOVE_LIB, short + '__3D')):
            table = "Symbol table '.dynsym'\nDynamic section at offset 0\n1: 0 8 FUNC GLOBAL DEFAULT 12 " + symbol
            with self.assertRaisesRegex(ValueError, 'unexpected JNI definition'):
                gate.check_surface_linkage('fixture', {library: table})

    def test_settings_toolbar_reveal_selection(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1]
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        toolbar, reveal = kt / 'NativeSettingsPinnedToolbar.kt', kt / 'NativeSettingsCreationReveal.kt'
        screen, window = app / 'NativeSettingsScreen.kt', app / 'NativeReverbWindow.kt'
        gate.check_settings_toolbar_reveal_sources(inputs, root)
        for owner in (toolbar, reveal):
            for wrong in (inputs - {owner}, inputs | {app / owner.name}):
                with self.subTest(name=owner.name), self.assertRaisesRegex(ValueError, 'shadowed Settings toolbar/reveal'):
                    gate.check_settings_toolbar_reveal_sources(wrong, root)
        original = Path.read_text
        for path, before, after in (
                (window, 'pinnedToolbar.bind(controls, viewport, placedItems', 'pinnedToolbar.bind(host, viewport, placedItems'),
                (toolbar, 'clipBelowToolbar(controls.getChildAt(i), lowerEdge)', 'Unit'),
                (toolbar, 'view.dispatchTouchEvent(copy)', 'source.dispatchTouchEvent(copy)'),
                (screen, 't.editorState.target === opened.target', 'true'),
                (kt / 'NativeSettingsSelectorSlots.kt', 'SelectorSection(tileLayer.context, "tile.buffer", tileBufferIds,', 'SelectorSection(layer.context, "tile.buffer", tileBufferIds,'),
                (kt / 'NativeSettingsSelectorSlots.kt', 'dispatch).also { tileLayer.addView(it) }', 'dispatch).also { layer.addView(it) }'),
                (screen, 'settingsCreationReveal = creationReveal.takeIf { ready }', 'settingsCreationReveal = creationReveal'),
                (window, 'creationReveal === reveal && scroll === viewport', 'scroll === viewport'),
                (reveal, '"tile.buffer.capsule"', '"tile.cancel"'),
                (reveal, '!pending || !live() || !isCurrent()', '!pending || !live()'),
                (reveal, 'viewport.scrollTo(0, destination)', 'viewport.scrollTo(0, leading)')):
            raw = original(path)
            self.assertIn(before, raw)
            with self.subTest(path=path.name, edge=before), patch.object(Path, 'read_text', lambda p: raw.replace(before, after) if p == path else original(p)):
                with self.assertRaisesRegex(ValueError, 'Settings toolbar/reveal'):
                    gate.check_settings_toolbar_reveal_sources(inputs, root)

    def test_settings_dropdown_source_selection(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        def roster(task):
            return {Path(p) for p in json.loads((self.root / f'executed-compileRelease{task}.json').read_text())['inputFiles']}
        kotlin, java = roster('Kotlin'), roster('JavaWithJavac')
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1]
        kt = root / gate.SUPPLIER_ROOT / 'kotlin' / gate.SUPPLIER[1:-1]
        slots, modal = kt / 'NativeSettingsDropdownSlots.kt', kt / 'NativeSettingsDropdownWindow.kt'
        descriptor = gate.MIGRATED[gate.DROPDOWN]
        bridge = root / gate.SUPPLIER_ROOT / 'java' / (descriptor[1:-1] + '.java')
        gate.check_supplier_source(bridge.read_text(), descriptor)
        gate.check_settings_dropdown_sources(kotlin, root)
        gate.check_settings_dropdown_sources(java, root, java=True)
        pair = root / gate.SUPPLIER_ROOT / 'java' / gate.SUPPLIER[1:-1] / 'ReverbDropdownPair.java'
        platform = root / 'native-components/platform/android'
        for paths, leaf, javac in ((kotlin, slots, False), (kotlin, modal, False),
                                  (kotlin, platform / 'ChoiceStyle.kt', False),
                                  (kotlin, platform / 'ChoiceRow.kt', False), (java, bridge, True), (java, pair, True)):
            for wrong in (paths - {leaf}, paths | {app / leaf.name}):
                with self.subTest(leaf=leaf.name), self.assertRaisesRegex(ValueError, 'shadowed.*dropdown'):
                    gate.check_settings_dropdown_sources(wrong, root, java=javac)
        original = Path.read_text
        for path, before, after in (
                (kt / 'NativeSettingsPreviewFaces.kt', 'bindSettingsAnchor(item)', 'bindSettingsAnchor(item); setOnClickListener { }'),
                (app / 'NativeReverbWindow.kt', 'dropdownSlots.bindRow(checkNotNull(savedFields), anchor', 'dropdownSlots.bindRow(checkNotNull(savedFields), item'),
                (app / 'NativeSettingsScreen.kt', 'items.getOrNull(keys.indexOf(key))?.let(apply)', 'Unit'),
                (app / 'NativeReverbWindow.kt', 'validationPass == pass && updatingPass == pass && updating &&', 'validationPass == pass && updating &&'),
                (app / 'NativeReverbWindow.kt', 'started && !closed && !awaitingPage && !drawingPreview &&', 'started && !closed && !drawingPreview &&'),
                (app / 'NativeReverbWindow.kt', 'handle == sceneHandle && items === publication && route == destination &&', 'handle == sceneHandle && route == destination &&'),
                (app / 'NativeReverbWindow.kt', 'route == destination &&\n        showingAbout == covered && dark == sceneDark &&', 'route == destination &&\n        dark == sceneDark &&'),
                (app / 'NativeReverbWindow.kt', 'layers != null && layer !== retiringValidationLayer &&', 'layers != null &&'),
                (app / 'NativeReverbWindow.kt', 'layer.parent === layers && content.parent === layers && layers.parent === viewport && viewport.parent === host', 'layer.parent === layers && content.parent === layers'),
                (app / 'NativeReverbWindow.kt', 'if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,\n                        viewport, dropdownRoute, coveredAtEntry, savedDark)) return\n                    val anchor', 'val anchor'),
                (app / 'NativeReverbWindow.kt', 'val face = dropdownSlots.bindRow(checkNotNull(savedFields), anchor, geometry, offset, dividerAtStart, 0, 0)\n                    if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,\n                        viewport, dropdownRoute, coveredAtEntry, savedDark)) return', 'val face = dropdownSlots.bindRow(checkNotNull(savedFields), anchor, geometry, offset, dividerAtStart, 0, 0)'),
                (app / 'NativeReverbWindow.kt', 'if (anchor.dropdown != null && face == null) {', 'if (false) {'),
                (app / 'NativeReverbWindow.kt', 'fullRenderPending = true // Current supplier refusal is not a completed render.', '// pending suppressed'),
                (app / 'NativeReverbWindow.kt', 'if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,\n                viewport, dropdownRoute, coveredAtEntry, savedDark)) return\n            dropdownSlots.retain(dropdownIds)', 'dropdownSlots.retain(dropdownIds)'),
                (app / 'NativeReverbWindow.kt', 'dropdownSlots.retain(dropdownIds)\n            if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,\n                viewport, dropdownRoute, coveredAtEntry, savedDark)) return', 'dropdownSlots.retain(dropdownIds)'),
                (app / 'NativeReverbWindow.kt', 'val dropdownRoute = route\n        val pass = ++validationPass', 'val dropdownRoute = "settings"\n        val pass = ++validationPass'),
                (app / 'NativeReverbWindow.kt', 'if (layoutUpdating && updatingPass == pass) updating = false', 'if (layoutUpdating) updating = false'),
                (app / 'NativeReverbWindow.kt', 'restoreEditors()\n            // A focus restore may synchronously replace this pass before any dropdown/field binding.\n            if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,\n                viewport, dropdownRoute, coveredAtEntry, savedDark)) return', 'restoreEditors()'),
                (slots, 'dispatch(slot.item.id, key)', 'dispatch(key, slot.item.id)'),
                (slots, 'val call = nextMutation() // Supersede an older retirement even when this bind has no face.', 'val call = mutationVersion'),
                (slots, 'if (mutationVersion != call) return\n            val id = slot.item.id', 'val id = slot.item.id'),
                (slots, 'if (slots[id] !== slot) continue', 'if (false) continue'),
                (slots, 'slots.remove(id)\n            slot.face.setOnClickListener(null)\n            oldPopup?.close()', 'oldPopup?.close()\n            slot.face.setOnClickListener(null)\n            slots.remove(id)'),
                (slots, 'slot.face.setOnClickListener(null)\n            oldPopup?.close()', 'oldPopup?.close()\n            slot.face.setOnClickListener(null)'),
                (slots, 'if (slot.face.parent === oldParent) oldParent?.removeView(slot.face)', 'oldParent?.removeView(slot.face)'),
                (slots, 'if (slots[slot.item.id] !== slot) return', 'if (false) return'),
                (slots, 'closePreservingPrimaryFailure(failure) { window.close() }', 'window.close()'),
                (slots, 'for (slot in retiring ?: return)', 'for (slot in slots.values)'),
                (slots, 'if (id in ids) continue', 'if (false) continue'),
                (slots, 'slots[item.id] = created // Register before addView can dispatch attachment/focus.', '// registration removed'),
                (slots, 'if (!currentBinding(call, item.id, slot, layer)) return null\n        slot.item = item', 'slot.item = item'),
                (slots, 'mutationVersion == call && slots[id] === slot && slot.face.parent === layer', 'slots[id] === slot && slot.face.parent === layer'),
                (slots, 'slot.face.bindSettingsAnchor(item)\n        if (!currentBinding(call, item.id, slot, layer)) return null', 'slot.face.bindSettingsAnchor(item)'),
                (slots, 'check(mutationVersion < Long.MAX_VALUE)', 'check(true)'),
                (app / 'NativeReverbWindow.kt', 'settingsDropdownDividerAtStart(placedItems, geometry, offset, rtl)', 'false'),
                (kt / 'NativeSettingsPreviewFaces.kt', 'settingsDropdownDividerAtStart(items, geometry, at, target.layoutDirection == View.LAYOUT_DIRECTION_RTL)', 'true'),
                (slots, 'slot.face.dividerAtStart = dividerAtStart', 'slot.face.dividerAtStart = true'),
                               (slots, 'slot.item === item && slot.face.parent === layer', 'true'),
                               (slots.with_name('MountedSceneBounds.kt'), 'Math.subtractExact(words[offset + 1], originX)', 'words[offset + 1]'),
                (slots, 'val before = at - 5', 'val before = at - 10'),
                (slots, 'previous.dropdown == null) return false', 'previous.dropdown == null) return true'),
                (slots, 'return ReverbDropdownPair.atStart(previous.id, current.id, geometry, at, rtl)', 'return true'),
                (slots, 'current.dropdown == null || previous.dropdown == null', 'false'),
                (platform / 'ChoiceRow.kt', 'super.draw(canvas)\n        if (dividerAtStart)', 'if (dividerAtStart)'),
                (platform / 'ChoiceRow.kt', 'paint.color = style.edge', 'paint.color = style.ink'),
                (platform / 'ChoiceRow.kt', 'width - .5f else .5f', '.5f else width - .5f'),
                (platform / 'ChoiceRow.kt', 'strokeWidth = 1f', 'strokeWidth = style.dp(1).toFloat()'),
                (slots, 'popup: Boolean = false', 'popup: Boolean = true'),
                (slots, 'val face = settingsDropdownRow(layer.context, style)',
                 'val face = settingsDropdownRow(layer.context, style, popup = true)'),
                (modal, 'settingsDropdownRow(context, style, popup = true)',
                 'settingsDropdownRow(context, style)'),
                (slots, 'if (popup) row.surface(first, last, popup, grain) else row.fieldSurface(grain)',
                 'row.surface(first, last, popup, grain)'),
                (slots, 'if (popup) row.surface(first, last, popup, grain) else row.fieldSurface(grain)',
                 'row.fieldSurface(grain)'),
                (platform / 'ChoiceRow.kt', 'background = LocalGrainChoiceSurface.field(style, shader)',
                 'background = LocalGrainChoiceSurface(style, false, false, false, shader)'),
                (platform / 'ChoiceStyle.kt', 'if (popup || fieldOnly) return', 'if (popup) return'),
                (platform / 'ChoiceStyle.kt', 'canvas.drawRect(0f, 0f, w, h, fill)', 'Unit'),
                (platform / 'ChoiceStyle.kt', 'canvas.drawRect(0f, 0f, w, h, grain)', 'Unit'),
                (platform / 'ChoiceStyle.kt', 'canvas.restoreToCount(checkpoint)', 'Unit'),
                (modal, '(range ushr 32).toInt()..range.toInt()', '0..0')):
            raw = original(path)
            self.assertIn(before, raw)
            with self.subTest(path=path.name), patch.object(Path, 'read_text', lambda p: raw.replace(before, after) if p == path else original(p)):
                with self.assertRaisesRegex(ValueError, 'dropdown'):
                    gate.check_settings_dropdown_sources(kotlin, root)
        for before, after in (
                ('"choice.route".equals(currentId)))) return false;', '"choice.route".equals(currentId)))) return true;'),
                ('geometry[before + 1] <= geometry[before + 3]', 'geometry[before + 1] < geometry[before + 3]'),
                ('geometry[before + 2] == geometry[at + 2]', 'true'),
                ('rtl ? geometry[at + 3] == geometry[before + 1]', 'rtl ? true')):
            raw = original(pair)
            self.assertEqual(raw.count(before), 1)
            with patch.object(Path, 'read_text', lambda p: raw.replace(before, after) if p == pair else original(p)):
                with self.assertRaisesRegex(ValueError, 'dropdown'):
                    gate.check_settings_dropdown_sources(java, root, java=True)


    def test_settings_duration_source_selection(self):
        self.receipts()
        root = Path(gate.__file__).resolve().parents[1]
        def roster(task):
            packet = json.loads((self.root / f'executed-compileRelease{task}.json').read_text())
            return {Path(p) for p in packet['inputFiles']}
        kotlin, java = roster('Kotlin'), roster('JavaWithJavac')
        def check(paths=kotlin, javac=False):
            gate.check_settings_duration_sources(paths, root, java=javac)
        check()
        check(java, True)
        app = root / 'app/src/nativeAndroid/java' / gate.APP[1:-1]
        android = root / gate.SUPPLIER_ROOT
        kt = android / 'kotlin' / gate.SUPPLIER[1:-1]
        state = android / 'java' / gate.SUPPLIER[1:-1] / 'NotificationDurationInteractionState.java'
        for path in (kt / 'NativeSettingsDurationWheel.kt', kt / 'NativeSettingsDurationSlots.kt',
                     kt / 'AndroidNotificationSaveSettings.kt', state):
            paths, javac = (java, True) if path == state else (kotlin, False)
            for wrong in (paths - {path}, paths | {app / path.name}):
                with self.subTest(name=path.name), self.assertRaisesRegex(ValueError, 'shadowed Settings duration'):
                    check(wrong, javac)
        with self.assertRaisesRegex(ValueError, 'alternate Settings duration'):
            check(kotlin | {root / 'app/src/main/java' / gate.APP[1:-1] / 'NotificationSaveSettings.kt'})
        original = Path.read_text
        for path, old, new in ((app / 'NativeSettingsScreen.kt', 'o.notificationSecondsChanged(seconds)', 'Unit'),
                               (app / 'NativeSettingsScreen.kt', 'inline.changeSeconds(seconds, maximum)?.also', 'null?.also'),
                               (app / 'NativeSettingsScreen.kt', 'if (!ready) null else o.notificationEditRevision()', 'o.notificationEditRevision()'),
                               (app / 'NativeSettingsScreen.kt', 'if (!ready) null else inline.wheelOwner(maximum)', 'inline.wheelOwner(maximum)'),
                               (app / 'NativeReverbWindow.kt', 'val previousSettingsInputs = if (route == "settings" && !editorsReady)',
                                'val previousSettingsInputs = if (route == "settings" && !editorsReady && items.any { it.id == "loading" })'),
                               (app / 'NativeReverbWindow.kt', 'settingsDurationSlots.bind(checkNotNull(fieldsHost)', 'settingsDurationSlots.bind(host'),
                               (kt / 'NativeSettingsDurationSlots.kt', 'slot.model.interaction === model.interaction', 'true'),
                               (kt / 'NativeSettingsDurationSlots.kt', 'slot.model === model && wheel.parent === layer', 'true'),
                               (kt / 'NativeSettingsDurationSlots.kt', 'Math.subtractExact(geometry[at + 1], originX)', 'geometry[at + 1]'),
                               (kt / 'NativeSettingsDurationWheel.kt', 'duration.finishInteraction(if (hasInput()) model.readOwner()', 'duration.finishInteraction(if (hasInput()) model.revision'),
                               (kt / 'AndroidNotificationSaveSettings.kt', 'completedToken?.let(interactionState::end)', 'Unit'),
                               (state, 'token == owner', 'token != owner')):
            raw = original(path)
            self.assertIn(old, raw)
            with self.subTest(file=path.name, old=old), patch.object(Path, 'read_text', lambda p: raw.replace(old, new) if p == path else original(p)):
                with self.assertRaisesRegex(ValueError, 'Settings duration'):
                    check(java, True) if path == state else check()

    def test_duration_wheel_selection(self):
        self.receipts()
        inputs = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseKotlin.json').read_text())['inputFiles']}
        root = Path(gate.__file__).resolve().parents[1]
        gate.check_duration_sources(inputs, root)
        home, = (p for p in inputs if p.name == 'NativeHomeScreen.kt')
        bounds = home.with_name('NativeHomeDurationBounds.kt')
        for leaf in ('NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt'):
            owner, = (p for p in inputs if p.name == leaf)
            for wrong in (inputs - {owner}, inputs | {bounds.with_name(leaf)}):
                with self.assertRaisesRegex(ValueError, 'missing or shadowed supplier duration'):
                    gate.check_duration_sources(wrong, root)
        with self.assertRaisesRegex(ValueError, 'missing selected duration bounds or adapter'):
            gate.check_duration_sources(inputs - {home}, root)
        with self.assertRaisesRegex(ValueError, 'obsolete selected app duration bounds'):
            gate.check_duration_sources(inputs | {bounds}, root)
        java = {Path(p) for p in json.loads((self.root / 'executed-compileReleaseJavaWithJavac.json').read_text())['inputFiles']}
        owner, = (p for p in java if p.name == 'HomeRangeMath.java')
        gate.check_duration_java(java, root)
        for wrong in (java - {owner}, java | {home.with_name(owner.name)}):
            with self.assertRaisesRegex(ValueError, 'missing or shadowed'):
                gate.check_duration_java(wrong, root)
        read = Path.read_text
        for path, old, new, diagnostic in (*((owner, 'static native double durationMaximum', access + ' static native double durationMaximum', 'visibility')
                        for access in ('public', 'private', 'protected')),
                    (owner, 'durationMaximum(available, start, end, editingEnd, cap)', 'cap', 'constructor/resize'),
                    (home.with_name('RememberedExportRange.kt'), 'restored ushr 32', 'restored ushr 16', 'remembered range restore'),
                    (home, 'return DurationBounds(', 'return Decoy(', 'Home durationBounds')):
            with self.subTest(change=new), patch.object(Path, 'read_text', lambda p: read(p).replace(old, new) if p == path else read(p)):
                with self.assertRaisesRegex(ValueError, diagnostic):
                    (gate.check_duration_java(java, root) if path == owner else gate.check_duration_sources(inputs, root))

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
                       'HomeDurationBridge_project', 'AboutBrandJni_rasterize', 'AboutBrandJni_paint', 'LibraryRefreshJni_draw', 'HomeRangeMath_snapshotLength', 'HomeRangeMath_durationMaximum'):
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
