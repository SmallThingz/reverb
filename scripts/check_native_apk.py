#!/usr/bin/env python3
"""Check Reverb's production sources and the contents of a final universal Android APK."""
import argparse
import hashlib
from collections import Counter
from contextlib import contextmanager
from io import BytesIO
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile


PACKAGE = 'app.smallthingz.reverb'
APP = 'Lapp/smallthingz/reverb/'
SUPPLIER = 'Lapp/smallthingz/nativecomponents/reverb/'
LEGACY_RANGE_SLOTS = APP + 'NativeLibraryRangeSlots;'
RANGE_VIEW_SLOTS = SUPPLIER + 'RangeViewSlots;'
ACTIVITY = APP + 'MainActivity;'
WINDOW = APP + 'NativeReverbWindow;'
LISTENER = 'Lio/smallthingz/nativeui/RustActionListener;'
WATCHER = 'Lio/smallthingz/nativeui/RustTextWatcher;'
# Exact generated classes and JNI signatures loaded by AndroidAppWindow and AndroidEditableBridge.
BRIDGES = {
    LISTENER: ('Landroid/view/View$OnClickListener;', 'onClickWithToken', '(JLandroid/view/View;)V'),
    WATCHER: ('Landroid/text/TextWatcher;', 'afterTextChangedWithToken', '(JLandroid/text/Editable;)V'),
}
ANDROID = '{http://schemas.android.com/apk/res/android}'
# ELF identification class (32/64 bit) and e_machine from the Android ABI.
ABIS = {'armeabi-v7a': (1, 40), 'arm64-v8a': (2, 183), 'x86': (1, 3),
        'x86_64': (2, 62), 'riscv64': (2, 243)}
WINDOW_METHODS = {
    'nativeOpen': '(' + 'Landroid/widget/FrameLayout;' * 3 + 'Ljava/lang/ClassLoader;)J',
    'nativePresent': '(J[BIIFZZFIII)[I',
    'nativeClose': '(J)V',
}


# JVM descriptors are the contract; short JNI export names alone carry no type information.
VIEW = 'Landroid/view/View;'
FRAME = 'Landroid/widget/FrameLayout;'
BUTTON = 'Landroid/widget/Button;'
STRING = 'Ljava/lang/String;'
CONTEXT = 'Landroid/content/Context;'
DIALOG = 'Landroidx/activity/ComponentDialog;'
CONFIRM_DIALOG = APP + 'NativeConfirmationDialog;'
LEGACY_CONFIRM = (CONFIRM_DIALOG, APP + 'NativeConfirmationWindow;')
CLICK = 'Landroid/view/View$OnClickListener;'
BITMAP = 'Landroid/graphics/Bitmap;'
DRAWABLE = 'Landroid/graphics/drawable/Drawable;'
BUFFER = 'Ljava/nio/ByteBuffer;'
MOVE = APP + 'NoReplaceMoveNative;'
MATERIAL = APP + 'ReverbMaterialBinding;'
SUPPLIER_MATERIAL = SUPPLIER + 'ReverbMaterialBinding;'
SWITCH = APP + 'ReverbSwitchMark;'
ABOUT = APP + 'NativeAboutScreen;'
DROPDOWN = APP + 'NativeSettingsDropdownWindow;'
RANGE = APP + 'RangeLayers;'
SURFACE = 'Lorg/smallthingz/ui/NativeSurfaceMaterial;'
RENDERER_LIB = 'libreverb_ui.so'
MOVE_LIB = 'libreverb_file_move.so'
SURFACE_LIB = 'libsmallthingz_ui_jni.so'

CLEARANCE_DIAL = APP + 'NativeClearanceDialRust;'
COMPRESSION_SLIDER = APP + 'NativeCompressionSliderRust;'
CONTROL_SOURCES = {
    CLEARANCE_DIAL: ('ClearanceDialBinding.kt', 'clearance_dial.rs'),
    COMPRESSION_SLIDER: ('NativeCompressionSlider.kt', 'compression_slider.rs'),
}
FINE_SEEK = APP + 'NativeFineSeekRust;'
HOST_PROBES = {APP + 'NativeFineSeekProbe;', APP + 'NativeFineSeekPhaseProbe;',
               APP + 'NativeViewportProof;', APP + 'Mode4Fixture;'}
HOST_PROBE_EXPORT = re.compile(r'Java_app_smallthingz_reverb_NativeFineSeek(?:'
                               r'(?:Phase)?Probe_\w+|Rust_(?:geometry|sampleHorizontal)(?:__\w*)?)$')
DURATION_WHEEL = APP + 'NativeHomeDurationWheel;'
ANCHORED_MENU = APP + 'NativeAnchoredMenu;'
TYPOGRAPHY = APP + 'nativeui/ReverbAndroidTypography;'

EXPORTED = {
    COMPRESSION_SLIDER: {'create': '()J', 'bind': '(JIZIIFZ)V', 'input': '(JIF)I',
                         'draw': '(JLjava/nio/ByteBuffer;IIIII)Z', 'close': '(J)V'},
    CLEARANCE_DIAL: {'create': '(FFF)J', 'bind': '(JFZ)V', 'event': '(JIIFFF)J',
                     'face': '(JIIIIIF[F)V', 'close': '(J)V'},
    FINE_SEEK: {'create': '()J', 'close': '(J)V', 'step': '(JIIIIFFFZZJFFJ[F)V'},
    DURATION_WHEEL: {'readFaces': '(DDIII[I)V'},
    ANCHORED_MENU: {'mountAction': f'(Landroid/widget/LinearLayout;{STRING}Z{CLICK}){BUTTON}'},
    TYPOGRAPHY: {'convert': '(FFFZ)F'},
    WINDOW: WINDOW_METHODS,
    DROPDOWN: {'mountedRows': '(IFII)J'},
    SURFACE: {'colorNative': '(ZI)I', 'grainNative': '(I[I)I', 'pageInk': '(III)J'},
    ABOUT: {'createDialog': f'({CONTEXT}IIII{STRING}{STRING}){DIALOG}'},
    APP + 'NativeConfirmationWindow;': {
        'createDialog': f'({CONTEXT}IIII{STRING}I{STRING}){CONFIRM_DIALOG}',
        'addAction': f'({DIALOG}I{STRING}ZZIZZF{CLICK})V',
        'layoutActions': f'({DIALOG}IIFZ)V',
    },
    APP + 'BootResumeContentView;': {'render': f'({VIEW}{VIEW}{FRAME}{VIEW}{STRING}ZFZ)V'},
    APP + 'NativeFeedbackOverlay;': {'mount': f'({FRAME}{STRING}{STRING}ZF)V'},
    APP + 'nativeui/NativeMeasuredBlob;': {'shape': '(FZZF[F[F)V'},
    APP + 'NativeLibraryRaster;': {
        'create': '()J', 'release': '(J)V', 'waveform': '(J[F[F)V',
        'bind': '(JIIIJJIJZII)V', 'draw': f'(J{BUFFER}IIFJII)Z',
    },
    RANGE: {
        'progress': '(J[FI[FI)V', 'motion': '(JFFFF)V',
        'body': f'(JIIFII){BUFFER}', 'retireWaveform': '(J)V', 'releaseBody': '(J)V',
        'line': f'(J{BUFFER}IIFJI)I', 'needsFrameAfterDraw': '(JJJ)Z',
    },
    MATERIAL: {'nativeWindowEdge': f'({VIEW}ZZF){DRAWABLE}'},
    SWITCH: {'sampleColor': '(IIJ)I'},
    MOVE: {'renameNoReplace': '([B[B[B)I'},
}

# Rust resolves these managed constructors and members by name or passes an
# instance to Android through a framework callback interface.
SETTINGS_DIAL = APP + 'NativeSettingsClearanceDial;'
SETTINGS_SELECTORS = APP + 'NativeSettingsSelectorSlots;'
SETTINGS_STORAGE = APP + 'nativeui/NativeSettingsStorage;'
SETTINGS_APPEARANCE = APP + 'nativeui/ReverbSettingsAppearance;'
RENAME_FIELD = APP + 'NativeLibraryRenameField;'
SUPPLIER_RENAME = SUPPLIER + 'NativeLibraryRenameField;'
MANAGED = {
    SETTINGS_DIAL: {'maximumLabelHeight': f'({FRAME}IZ)I'},
    SETTINGS_SELECTORS: {'measure': f'({FRAME}{STRING}IZ)[I'},
    SETTINGS_STORAGE: {'measure': f'({FRAME}{STRING}I{STRING}IZ)[I', 'surface': f'({FRAME}{BUTTON}ZII)V'},
    TYPOGRAPHY: {'bind': '(Landroid/widget/TextView;Ljava/lang/String;)V'},
    SETTINGS_APPEARANCE: {'bindEditor': '(Landroid/widget/EditText;I)V'},
    RENAME_FIELD: {'measureParts': f'({FRAME}I)J'},
    WINDOW: {'dispatch': f'({STRING}{STRING})V', 'bindRecordingRow': f'({BUTTON}{STRING}ZI)V',
             'bindActionKeys': f'({VIEW}{STRING})V', 'captureControlInputs': '()[I', 'incidentDetailHeights': '()[I'},
    ABOUT: {'onClick': f'({VIEW})V'},
    DIALOG: {'<init>': f'({CONTEXT}I)V'},
    CONFIRM_DIALOG: {'<init>': f'({CONTEXT}I)V', 'cancel': '()V'},
    LEGACY_RANGE_SLOTS: {'mount': f'({FRAME}{STRING}IIII)V'},
    APP + 'ReverbToolbarIcons;': {'bind': f'({BUTTON}{STRING}IZI)V'},
    MATERIAL: {
        '<init>': f'([{DRAWABLE}IIIF)V', 'matches': f'({VIEW}IIIF)Z',
        'release': f'({VIEW})V', 'cachedGrain': f'(){BITMAP}', 'publishGrain': f'({BITMAP})V',
        'grainLayer': f'({BITMAP}III){DRAWABLE}',
    },
    SWITCH: {'bind': '(Landroid/widget/CheckedTextView;FZZIIIILandroid/graphics/Bitmap;I)V'},
    LISTENER: {'<init>': '(J)V', 'onClick': f'({VIEW})V',
               'applyRadioState': '(Landroid/widget/CheckedTextView;ZZ)V'},
    WATCHER: {'<init>': '(J)V', 'afterTextChanged': '(Landroid/text/Editable;)V'},
}
STATIC_OWNERS = {SETTINGS_DIAL, SETTINGS_SELECTORS, SETTINGS_STORAGE, SETTINGS_APPEARANCE, RENAME_FIELD, SUPPLIER_RENAME, DURATION_WHEEL, TYPOGRAPHY, MATERIAL, SUPPLIER_MATERIAL, SWITCH, DROPDOWN, SURFACE, LEGACY_RANGE_SLOTS, RANGE_VIEW_SLOTS, APP + 'ReverbToolbarIcons;'}
DEX_OWNERS = {ACTIVITY, *EXPORTED, *MANAGED, *BRIDGES}


# These owners are resolved with FindClass. The window instance itself is
# passed to Rust, and the two generated listeners are loaded by dotted name.
FIND_CLASSES = {SETTINGS_DIAL, SETTINGS_SELECTORS, SETTINGS_STORAGE, SETTINGS_APPEARANCE, TYPOGRAPHY, RENAME_FIELD, SUPPLIER_RENAME, DIALOG, CONFIRM_DIALOG, MATERIAL, SUPPLIER_MATERIAL, SWITCH, LEGACY_RANGE_SLOTS, RANGE_VIEW_SLOTS,
                APP + 'ReverbToolbarIcons;'}


CAPTURE = '55e14998'
STATIC_SHIM_CAPTURE = '65db9dcc'
LINKED_SHIM_CAPTURE = 'bde0eb48d8fdd340a6f640eb9993c48e554ea2b0'
LINKED_SHIM_TREE = 'bbc1e808e7b118e9aa106950ec7220231c8e13a7'
MENU_CAPTURE = '8f4e53430518af198679f7b6e061afd18c6e499e'
MENU_TREE = 'a09fd2dc541c2f906ac2d19ded2ccda21b643b28'
RENAME_CAPTURE = '71e6a13dea830669fcf503113d2cc0f22d6457bd'
RENAME_TREE = '484b45e3195823ae460236a32dea2494055b00ba'
INCIDENT_CAPTURE = '8068462577a35919339cecffe9192934a160dbba'
INCIDENT_TREE = '268226e54e4b481fc2e7c84e9067b59ae9af8b25'
CAPTURE_IDENTITIES = {alias: (sha, tree)
                      for sha, tree in ((LINKED_SHIM_CAPTURE, LINKED_SHIM_TREE), (MENU_CAPTURE, MENU_TREE),
                                        (RENAME_CAPTURE, RENAME_TREE), (INCIDENT_CAPTURE, INCIDENT_TREE))
                      for alias in (sha, sha[:8])}
LINKED_CONTRACTS = ('current', *CAPTURE_IDENTITIES)
SURFACE_C_API = {'stui_v1_inspection_color', 'stui_v1_grain_strip', 'stui_v1_reader_page_ink'}
SURFACE_JNI_PREFIX = 'Java_org_smallthingz_ui_NativeSurfaceMaterial_'
BLOB = APP + 'nativeui/NativeMeasuredBlob;'


SUPPLIER_ROOT = Path('native-components/app/reverb/android')
RENDERER_SRC = SUPPLIER_ROOT / 'renderer/src'
RENDERER = SUPPLIER + 'RendererBridge;'
TEXT_PORT = SUPPLIER + 'TextViewTypography;'
SWITCH_PORT = SUPPLIER + 'SwitchBinding;'
WINDOW_PORT = SUPPLIER + 'ReverbWindowBindings;'
CLEARANCE_PORT = SUPPLIER + 'ClearanceDialResources;'
BUTTON_PORT = SUPPLIER + 'ButtonPresentation;'
OLD_ICONS = APP + 'ReverbToolbarIcons;'
WINDOW_PORT_FIELDS = {'buttons': BUTTON_PORT, 'typography': TEXT_PORT, 'switchBinding': SWITCH_PORT, 'clearance': CLEARANCE_PORT}
OPEN_PORT = '(Ljava/lang/Object;' + FRAME * 3 + 'Ljava/lang/ClassLoader;' + WINDOW_PORT + ')J'
CURRENT_METHODS = {k: v for k, v in WINDOW_METHODS.items() if k != 'nativeOpen'} | {'openConfigured': OPEN_PORT}
CURRENT_EXPORTS = EXPORTED.copy()
del CURRENT_EXPORTS[WINDOW]
CURRENT_EXPORTS[RENDERER] = CURRENT_METHODS
MIGRATED = {WINDOW: 'RendererBridge', ABOUT: 'DialogFeedbackJni', ANCHORED_MENU: 'DialogFeedbackJni',
            APP + 'NativeConfirmationWindow;': 'DialogFeedbackJni', APP + 'NativeFeedbackOverlay;': 'DialogFeedbackJni',
            APP + 'BootResumeContentView;': 'BootStatusBridge', BLOB: 'NativeMeasuredBlobRust',
            FINE_SEEK: 'NativeFineSeekRust', CLEARANCE_DIAL: 'NativeClearanceDialRust',
            COMPRESSION_SLIDER: 'NativeCompressionSliderRust', RANGE: 'RangeLayers', MOVE: 'NoReplaceMoveJni',
            APP + 'NativeLibraryRaster;': 'NativeLibraryRaster', SWITCH: 'ReverbSwitchNative',
            TYPOGRAPHY: 'TypographyJni', MATERIAL: 'MaterialEdgeJni', DROPDOWN: 'SettingsDropdownBridge', DURATION_WHEEL: 'HomeDurationBridge'}
MIGRATED = {old: SUPPLIER + name + ';' for old, name in MIGRATED.items()}
DISPLAY_BINDINGS = {'bindDisplay': '(JIIIJJIJZIIZJ)V', 'displayActive': '(JZJ)V'}
for old, new in MIGRATED.items():
    if old == WINDOW:
        continue
    methods = CURRENT_EXPORTS.pop(old)
    if old == ABOUT:
        methods = {'createAboutDialog': '(' + CLICK + methods['createDialog'][1:]}
    elif old == APP + 'NativeConfirmationWindow;':
        methods = {name: sig for name, sig in methods.items() if name != 'createDialog'}
    elif old == APP + 'NativeFeedbackOverlay;':
        methods = {'mountFeedback': methods['mount']}
    elif old == APP + 'BootResumeContentView;':
        methods = {'render': '(' + VIEW + methods['render'][1:]}
    elif old == BLOB:
        methods = methods | {'baseRadius': '(FZZF)F'}
    elif old == TYPOGRAPHY:
        methods = methods | {'resolve': '(ILjava/lang/String;FFI[I)I'}
    elif old == RANGE:
        methods = methods | DISPLAY_BINDINGS
    elif old == SWITCH:
        methods = methods | {'sineCoefficient': '(DD)D', 'durationMillis': '(DD)J', 'sampleSpring': '(DDDJ)J',
                             'advance': '([JJF)V', 'bindActive': '([JDIIIZ)V'}
    CURRENT_EXPORTS.setdefault(new, {}).update(methods)
ROUTE_STACK = SUPPLIER + 'NativeRouteStack;'
ENTRY_POLICY = SUPPLIER + 'EntryPolicy;'
ROUTE_FIELDS = {'entries': '[B', 'depth': 'I', 'current': STRING, 'NAMES': '[' + STRING}
REFRESH = SUPPLIER + 'LibraryRefreshJni;'
REFRESH_VIEWPORT = APP + 'NativeLibraryRefreshViewport;'
CANVAS = 'Landroid/graphics/Canvas;'
PAINT = 'Landroid/graphics/Paint;'
WHEEL_BRIDGE = MIGRATED[DURATION_WHEEL]
WHEEL_REPLAY = WHEEL_BRIDGE[:-1] + '$Replay;'
WHEEL_PROJECT = '([IIIFIFIIII)I'
CURRENT_EXPORTS[WHEEL_BRIDGE]['project'] = WHEEL_PROJECT
WHEEL_DRAW = '(' + CANVAS + PAINT * 4 + '[[' + STRING + STRING + 'IIFIFIIIIIFFF)V'
PATH = 'Landroid/graphics/Path;'
REFRESH_SURFACE = SUPPLIER + 'LibraryRefreshSurface;'
REFRESH_MOUNT = SUPPLIER + 'LibraryRefreshMount;'
REFRESH_LEAVES = tuple(SUPPLIER + 'LibraryRefresh' + kind + ';' for kind in ('Arrow', 'Spinner'))
PAINT_LEAF = '(' + VIEW + CANVAS + PAINT + PATH * 2 + 'Z)V'
REFRESH_DRAW = '(' + CANVAS + PAINT + PATH * 2 + PAINT + '[FIZ)V'
REFRESH_RENDERER = {
    REFRESH_SURFACE: {'open': '()J', 'close': '(J)V', 'measureSurface': '(IIF)V', 'placeSurface': '(IIIIF)V',
                      'bindFrame': '(JZFIIJFFI)Z', 'sample': '(JIIFZ[F)I'},
    REFRESH_MOUNT: {'percent': '(F)I'},
}
HOME_RANGE = SUPPLIER + 'HomeRangeMath;'
PLAYER_TIME = SUPPLIER + 'PlayerTime;'
TRIM_GEOMETRY = SUPPLIER + 'TrimGeometry;'
TIMESTAMP = SUPPLIER + 'PlayerTimestampMeasure;'
BINDER = TIMESTAMP[:-1] + '$Binder;'
INTEGER = 'Ljava/lang/Integer;'
TIMESTAMP_ARGS = FRAME + STRING + 'IZ'
CURRENT_MANAGED = MANAGED | {
    TEXT_PORT: {'bindRole': '(Landroid/widget/TextView;I)V', 'measureTimestamp': '(' + TIMESTAMP_ARGS + ')J'},
    BINDER: {'bind': '(Landroid/widget/TextView;)V'},
}
CURRENT_MANAGED[SUPPLIER_MATERIAL] = CURRENT_MANAGED.pop(MATERIAL)
CURRENT_MANAGED[CLEARANCE_PORT] = CURRENT_MANAGED.pop(SETTINGS_DIAL)
CURRENT_MANAGED[SUPPLIER_RENAME] = CURRENT_MANAGED.pop(RENAME_FIELD)
CURRENT_MANAGED[TEXT_PORT]['bindSettingsEditor'] = CURRENT_MANAGED.pop(SETTINGS_APPEARANCE)['bindEditor']
del CURRENT_MANAGED[OLD_ICONS]
CURRENT_MANAGED[BUTTON_PORT] = {'bind': f'({BUTTON}IIZI)V', 'bindStorage': f'({BUTTON}IIZIZIII)V',
                                'measure': CURRENT_MANAGED.pop(SETTINGS_STORAGE)['measure']}
CURRENT_MANAGED[SWITCH_PORT] = CURRENT_MANAGED.pop(SWITCH)
del CURRENT_MANAGED[TYPOGRAPHY], CURRENT_MANAGED[CONFIRM_DIALOG]
CURRENT_MANAGED[WHEEL_BRIDGE] = {'draw': WHEEL_DRAW}
CURRENT_MANAGED[RANGE_VIEW_SLOTS] = CURRENT_MANAGED.pop(LEGACY_RANGE_SLOTS)
FEEDBACK_TIMEOUT = SUPPLIER + 'FeedbackTimeout;'
HOME_BUFFER = SUPPLIER + 'HomeBufferMotion;'
FEEDBACK_VISIBILITY = SUPPLIER + 'FeedbackVisibilityMotion;'
LIBRARY_ATTACH = SUPPLIER + 'LibraryAttachPlayback;'
LIBRARY_TOOLBAR = SUPPLIER + 'LibraryToolbarMotion;'
BRAND_PLATE = SUPPLIER + 'AboutBrandJni;'
ABOUT_ROUTE = SUPPLIER + 'AboutRoute;'
ABOUT_MOUNT = ABOUT_ROUTE[:-1] + '$Mount;'
CURRENT_MANAGED[ABOUT_MOUNT] = CURRENT_MANAGED.pop(ABOUT)
SETTINGS_CURVE = SUPPLIER + 'SettingsCurve;'
BRAND_FIELDS = {'ink': 'Landroid/graphics/Paint;', 'clip': 'Landroid/graphics/Path;',
                'bounds': 'Landroid/graphics/Rect;', 'grain': 'Landroid/graphics/drawable/BitmapDrawable;',
                'foreground': BITMAP, **dict.fromkeys(('surface', 'backgroundId', 'mainId', 'accentId'), 'I')}
PRIVATE_NATIVES = {(WHEEL_BRIDGE, 'project'), (ABOUT_ROUTE, 'bindIds'), (BRAND_PLATE, 'bindIds'), (BRAND_PLATE, 'initialize')} | {(FEEDBACK_VISIBILITY, n) for n in ('bufferAddress', 'retarget', 'sample', 'clear')} | {
                   (LIBRARY_ATTACH, 'transition'), (LIBRARY_TOOLBAR, 'change'), (ROUTE_STACK, 'restore'), (FEEDBACK_TIMEOUT, 'recommend'),
                   (HOME_BUFFER, 'bufferAddress'), (HOME_BUFFER, 'change'), (HOME_BUFFER, 'drag')}
PROJECTION = SUPPLIER + 'NativeHomeBufferProjection;'
GLYPH = SUPPLIER + 'NativeHomeGlyphDrawable;'
IDS = SUPPLIER + 'HomeProjectionIds;'
READOUT = PROJECTION[:-1] + '$Readout;'
GLYPH_CTOR = '([Landroid/graphics/drawable/Drawable;FI)V'
CAMERA = 'Landroid/graphics/Camera;'
PROJECTION_EXPORTS = {
    IDS: {'byteSize': '()I', 'resolve': '(' + BUFFER + ')Z'},
    GLYPH: {'configure': '(' + BUFFER + CAMERA + 'FI)V', 'drawNative': '(' + BUFFER + CANVAS + ')V'},
    PROJECTION: {'bindNative': '(' + BUFFER + 'Landroid/view/ViewGroup;' + STRING + 'FF' + 'Ljava/lang/Class;' * 5 + ')V',
                 'poseNative': '(' + BUFFER + 'ZFF)V', 'unbindNative': '(' + BUFFER + ')V'},
}
PRIVATE_NATIVES.update((owner, name) for owner, methods in PROJECTION_EXPORTS.items() for name in methods)
# Names resolved by GetFieldID/GetMethodID, not by managed callers.
PROJECTION_FIELDS = {
    READOUT: {'view': VIEW, 'alpha': 'F', 'distance': 'F'},
    GLYPH: {'camera': CAMERA, 'angle': 'F', 'scale': 'F', 'visibleFace': 'Z'},
    PROJECTION: {'hasPose': 'Z', 'renderedOne': 'Z', 'displayedOne': 'Z', 'degrees': 'F', 'depth': 'F',
                 'readouts': 'Ljava/util/ArrayList;', 'glyphs': 'Ljava/util/ArrayList;'},
}
PROJECTION_CALLS = {
    (IDS, 'get', '()' + BUFFER): [('static', SUPPLIER + 'ReverbNativeLibraries;', 'loadCore', '()V'),
        ('static', IDS, 'byteSize', '()I'), ('static', IDS, 'resolve', '(' + BUFFER + ')Z')],
    (GLYPH, '<init>', GLYPH_CTOR): [('static', IDS, 'get', '()' + BUFFER),
        ('static', GLYPH, 'configure', PROJECTION_EXPORTS[GLYPH]['configure'])],
    (GLYPH, 'draw', '(' + CANVAS + ')V'): [('direct', GLYPH, 'drawNative', PROJECTION_EXPORTS[GLYPH]['drawNative'])],
    (GLYPH, 'drawLayers', '(' + CANVAS + ')V'): [('super', 'Landroid/graphics/drawable/LayerDrawable;', 'draw', '(' + CANVAS + ')V')],
    (PROJECTION, '<init>', '()V'): [('static', IDS, 'get', '()' + BUFFER)],
    **{(PROJECTION, name, sig): [('direct', PROJECTION, name+'Native', PROJECTION_EXPORTS[PROJECTION][name+'Native'])]
       for name, sig in [('bind', '(Landroid/view/ViewGroup;' + STRING + 'FF)V'), ('pose', '(ZFF)V'), ('unbind', '()V')]},
}
VIS_ANALYZER = APP + 'AudioVisualizationAnalyzer;'
VIS_FFT = SUPPLIER + 'VisualizationFft;'
VIS_ANALYZE = '([BII' + APP + 'PcmSampleFormat;IIZ' + APP + 'ReverbService$BufferSlot;JJ)' + APP + 'ReverbService$VisualizationFrame;'
VIS_SERVICE = APP + 'ReverbService;'
VIS_FACTORY = '()' + VIS_ANALYZER
VIS_PUBLISH = '([BII' + APP + 'ReverbService$BufferSlot;' + APP + 'CaptureReadIdentity;)V'
VIS_CONSUME = '(' + APP + 'CaptureIoCoordinator$Input;' + APP + 'CapturePcmRing$Packet;[B)V'
VIS_SERVICE_LABELS = tuple(' ' + VIS_SERVICE[1:-1].replace('/', '.') + '.' + name + ':' + sig for name, sig in (
    ('consumeQueuedCapture', VIS_CONSUME), ('publishVisualization', VIS_PUBLISH), ('visualizationAnalyzerForAudioOwner', VIS_FACTORY)))
VIS_SPECTRUM = '([F[F[F[IIIII[F)Z'
FILE_EXPORTS = {
    **PROJECTION_EXPORTS,
    LIBRARY_ATTACH: {'transition': '(' + LIBRARY_ATTACH[:-1] + '$Grant;' + VIEW + ')V'},
    SETTINGS_CURVE: {
        'layout': '([FIIFFFFFF)V', 'actions': '(IIIIIIZ)I', 'validEdit': '(IIII)Z',
        'stepHz': '(IIII)I', 'hit': '([IIFFFFFFF)I', 'dragPoint': '(IIIIFFFFFF)J',
        'draw': '(' + CANVAS + 'Landroid/graphics/Paint;' + 'Landroid/graphics/Path;' * 2 + '[F[I[FIIIIFFFIIIZ)V'},
    FEEDBACK_VISIBILITY: {'bufferAddress': '(Ljava/nio/ByteBuffer;)J', 'retarget': '(JZI)J',
                          'sample': '(JJF)J', 'clear': '(J)V'},
    LIBRARY_TOOLBAR: {'change': '(Ljava/nio/ByteBuffer;IFZZ)F'},
    SUPPLIER + 'SettingsSavePolicy;': {'validate': '(' + SUPPLIER + 'SettingsSavePolicy$Input;ZZZIJJJ)J'},
    ABOUT_ROUTE: {'bindIds': '()V', 'start': '(Z)V', 'theme': '(Z)V', 'stop': '()V', 'back': '()Z',
                  'closeControl': '()Landroid/view/View;', 'repository': '()V', 'save': '(Landroid/os/Bundle;)V',
                  'restore': '(Landroid/os/Bundle;)V', 'event': '(' + SUPPLIER + 'AboutRoute$Mount;ILandroid/view/View;F)Z'},
    SUPPLIER + 'AboutBackdrop;': {'retain': '([B)[B', 'replay': '([BI)[I'},
    HOME_BUFFER: {'bufferAddress': '(Ljava/nio/ByteBuffer;)J', 'change': '(JIIFJ)J', 'drag': '(JFF)J'},
    FEEDBACK_TIMEOUT: {'recommend': '(Landroid/view/accessibility/AccessibilityManager;IJZZZ)J'},
    HOME_RANGE: {'rangeSnapshotStartSeconds': '(DFF)D', 'rangeSnapshotEndSeconds': '(DFF)D',
                 'snapshotLength': '(DFF)D', 'homeRangeEndpointsValid': '(DDD)Z',
                 'limits': '(DZ[D)V', 'moved': '(DZDDD[D)V', 'resizedEndpoint': '(DFFZDD)D'},
    PLAYER_TIME: {'quickTileRepresentableSeconds': '(I)I', 'quickTileStepSeconds': '(IIZ)I',
                  'quickTileUnitSeconds': '(I)I', 'recorderDurationText': '(J)' + STRING, 'formatRangeTimeInput': '(D)' + STRING,
                  'nativeLibraryPlayerTimeUnit': '(IZ)J', 'nativeLibraryPlayerTimeText': '(JZ)' + STRING,
                  'nativeLibraryTimeInput': '(I)' + STRING, 'parseNativeLibraryTimeInput': '(' + STRING + ')' + INTEGER,
                  'parseTrimBoundaryEdit': '(' + STRING + 'IZ)I'},
    TRIM_GEOMETRY: {'targetsStart': '(IIIIZ)Z', 'bounds': '(IIIZ)J',
                   'handleLimits': '(IZ)J', 'progressMillis': '(IZF)I'},
    TIMESTAMP: {'measure': '(' + TIMESTAMP_ARGS + 'I' + BINDER + ')J'},
    REFRESH: {'draw': REFRESH_DRAW},
    BRAND_PLATE: {'rasterize': '(IIFII)' + BITMAP, 'bindIds': '()V', 'initialize': '(Landroid/content/Context;I)V',
                  'refresh': '(Landroid/content/Context;)V', 'detach': '()V', 'resize': '(II)V',
                  'beginDraw': '(Landroid/graphics/Canvas;)I', 'paint': '(Landroid/content/Context;Landroid/graphics/Canvas;II)V',
                  'outline': '(Landroid/graphics/Outline;II)V', 'measureBrand': '(III)J',
                  'centerChildren': '(Landroid/widget/LinearLayout;)V'},
    SUPPLIER + 'ExportPcmTile;': {'convert': '([BIIZII[BIII)V'},
    SUPPLIER + 'WaveformEnvelope;': {'peak': '([BII)F'},
    VIS_FFT: {'transform256': '([F[F[F[F)V', 'spectrum256': VIS_SPECTRUM},
    SUPPLIER + 'CaptureBatchClock;': {'startedAtMillis': '(JIII)J'},
    SUPPLIER + 'CatalogScrollMotionJni;': {
        'friction': '(FF)F', 'duration': '(FI)J', 'distance': '(FI)F',
        'sample': '(FJDF)F', 'edgeVelocity': '(FJF)I'},
    SUPPLIER + 'OnboardingViewport;': {
        'geometry': '(JI)J', 'requestedPosition': '(IFII)F', 'positionThresholdFraction': '(IF)F',
        'snapBounds': '(JIZZZ)J',
        'snapDistance': '(JIZZFFFFZ)F', 'coerceAnimationValue': '(FF)F', 'beyondBoundsIndices': '(IIZZI)J'},
    ENTRY_POLICY: {'orientation': '(I)I', 'launchIntent': '(' + CONTEXT + ')Landroid/content/Intent;',
                   'restoreRoutes': '(ZLandroid/os/Bundle;Landroid/os/Bundle;)' + ROUTE_STACK},
    ROUTE_STACK: {'restore': '(ZLjava/util/List;)V', 'snapshot': '()Ljava/util/ArrayList;',
                  'navigate': '(' + STRING + ')Z', 'openSavedRecordingLibrary': '()Z', 'back': '()Z'},
    SUPPLIER + 'ShuttlePcmJni;': {'coarsePhaseNative': '([B[BIZIIIIIII)I',
                                  'createScratchNative': '([FLjava/lang/Runnable;)J',
                                  'releaseScratchNative': '(J)V',
                                  'filterWithScratchNative': '(J[BIIIZIIDLjava/lang/Runnable;)[F'},
    MIGRATED[MOVE]: CURRENT_EXPORTS[MIGRATED[MOVE]],
}
DETAIL_REVEAL = SUPPLIER + 'DetailRevealGeometry;'
CURRENT_EXPORTS[DETAIL_REVEAL] = {'library': '(IIIIZZIIII)I', 'creation': '(IIII)I'}
LIBRARY_WINDOW = SUPPLIER + 'LibraryWindowBridge;'
CURRENT_EXPORTS[LIBRARY_WINDOW] = {
    'open': '()J', 'close': '(J)V', 'retainPage': '(JJII)J', 'releasePage': '(J)V',
    'publish': '(J[B[B[BI)[I', 'request': '(JJII[BI)[I', 'present': '(J[BIIFZZFIIIII)[I',
    'poll': '(JJIIZ[I)Z', 'inspect': '(JJIII[C[BZ[I)Z', 'completePlacement': '(JJIZ)I',
}
CURRENT_EXPORTS.update(FILE_EXPORTS)
CURRENT_EXPORTS.update(REFRESH_RENDERER)
PRIVATE_NATIVES.update((owner, name) for owner, methods in REFRESH_RENDERER.items() for name in methods)
SUPPLIER_OWNERS = set(MIGRATED.values()) | FILE_EXPORTS.keys() | REFRESH_RENDERER.keys() | {DETAIL_REVEAL, LIBRARY_WINDOW}
SUPPLIER_STATIC = SUPPLIER_OWNERS - {LIBRARY_ATTACH, REFRESH_SURFACE, FEEDBACK_VISIBILITY, GLYPH, PROJECTION, HOME_BUFFER, ROUTE_STACK, MIGRATED[RANGE], MIGRATED[APP + 'NativeLibraryRaster;']}
DEX_OWNERS.update(CURRENT_EXPORTS)
DEX_OWNERS.update(CURRENT_MANAGED)
DEX_OWNERS.add(WINDOW_PORT)
DEX_OWNERS.update((VIS_ANALYZER, REFRESH_VIEWPORT, *REFRESH_LEAVES, READOUT))
CALL_OWNERS = {MIGRATED[old] for old in (FINE_SEEK, *CONTROL_SOURCES)} | {HOME_RANGE, DETAIL_REVEAL, ENTRY_POLICY}


ROW_SAMPLER = SUPPLIER + 'RecordingRowSampler;'
ROW_PORT = 'Lio/smallthingz/nativeui/RootAdjunct;'
ROW_DELIVER = '(' + VIEW + 'IJJJ)I'
ROW_OS = {
    'onTouch': '(' + VIEW + 'Landroid/view/MotionEvent;)Z',
    'onLongClick': '(' + VIEW + ')Z',
    'onInitializeAccessibilityNodeInfo': '(' + VIEW + 'Landroid/view/accessibility/AccessibilityNodeInfo;)V',
    'performAccessibilityAction': '(' + VIEW + 'ILandroid/os/Bundle;)Z',
}
CURRENT_MANAGED[ROW_SAMPLER] = {'<init>': '(' + ROW_PORT + ')V'} | ROW_OS
CURRENT_MANAGED[ROW_PORT] = {'<init>': '(J)V'}
DEX_OWNERS.update((ROW_SAMPLER, ROW_PORT))
CURRENT_MANAGED[WINDOW] = CURRENT_MANAGED[WINDOW] | {
    'bindRecordingRow': f'({BUTTON}{STRING}Z){STRING}',
    'dispatchRecordingMenu': f'({VIEW}{STRING}Landroid/graphics/PointF;)V',
}

def supplier_static(owner, name):
    if owner == ABOUT_ROUTE:
        return name == 'bindIds'
    if owner == BRAND_PLATE:
        return name in ('bindIds', 'outline', 'rasterize', 'measureBrand', 'centerChildren')
    if owner == REFRESH_SURFACE:
        return name in ('open', 'close', 'sample')
    return owner in SUPPLIER_STATIC or (owner, name) in {(HOME_BUFFER, 'bufferAddress'), (FEEDBACK_VISIBILITY, 'bufferAddress'), (GLYPH, 'configure')}


def contract_tables(contract):
    if contract == 'current':
        return CURRENT_EXPORTS, CURRENT_MANAGED
    exported = EXPORTED.copy()
    for owner in CONTROL_SOURCES:
        del exported[owner]
    exported[WINDOW] = WINDOW_METHODS | {'nativePresent': '(J[BIIFZZFII)[I'}
    managed = MANAGED.copy()
    del managed[SETTINGS_DIAL]
    del managed[SETTINGS_SELECTORS]
    del managed[SETTINGS_STORAGE]
    if contract in (INCIDENT_CAPTURE, INCIDENT_CAPTURE[:8]):
        return exported, managed
    del exported[FINE_SEEK]
    exported[RANGE] = exported[RANGE].copy()
    del exported[RANGE]['progress']
    del exported[RANGE]['motion']
    managed[WINDOW] = managed[WINDOW].copy()
    del managed[WINDOW]['captureControlInputs']
    del managed[WINDOW]['incidentDetailHeights']
    del managed[TYPOGRAPHY]
    del managed[SETTINGS_APPEARANCE]
    if contract in (RENAME_CAPTURE, RENAME_CAPTURE[:8]):
        return exported, managed
    del managed[RENAME_FIELD]
    del exported[DURATION_WHEEL]
    if contract in (MENU_CAPTURE, MENU_CAPTURE[:8]):
        return exported, managed
    del exported[TYPOGRAPHY]
    del exported[ANCHORED_MENU]
    exported[WINDOW] = WINDOW_METHODS | {'nativePresent': '(J[BIIFZZF)[I'}
    if contract in LINKED_CONTRACTS:
        return exported, managed
    captured_managed = managed | {SWITCH: {'bind': '(Landroid/widget/CheckedTextView;FZIIII)V'}}
    if contract == STATIC_SHIM_CAPTURE:
        return exported, captured_managed
    require(contract == CAPTURE, f'unknown JNI contract {contract}')
    # Keep the capture's class set as well as its original method shapes.
    del exported[DROPDOWN]
    del exported[SURFACE]
    exported[BLOB] = {'shape': '(FZF[F[F)V'}
    del exported[RANGE]['needsFrameAfterDraw']
    exported[RANGE]['advancing'] = '(JJ)Z'
    window = {'dispatch': f'({STRING}{STRING})V', 'bindRecordingRow': f'({BUTTON}{STRING}Z)V'}
    return exported, captured_managed | {WINDOW: window}


def lookup_literals(contract='current'):
    _, managed = contract_tables(contract)
    find_classes = FIND_CLASSES & managed.keys()
    literals = {owner[1:-1] for owner in find_classes}
    for owner in find_classes | {WINDOW, LISTENER, WATCHER}:
        for name, signature in managed[owner].items():
            if name in ('cancel', 'onClick', 'afterTextChanged'):
                continue  # Framework dispatch, not a Rust method lookup.
            literals.update((name, signature))
    for owner, (_, name, signature) in BRIDGES.items():
        literals.update((owner[1:-1].replace('/', '.'), name, signature))
    if contract == 'current':
        for name, sig in {item for port in (TEXT_PORT, SWITCH_PORT, CLEARANCE_PORT, BUTTON_PORT) for item in CURRENT_MANAGED[port].items()}:
            literals.update((name, sig))  # Virtual lookup on supplied object, no FindClass.
        literals.update(WINDOW_PORT_FIELDS)
        literals.update(WINDOW_PORT_FIELDS.values())
        literals.update((ROW_SAMPLER[1:-1].replace('/', '.'), ROW_PORT[1:-1].replace('/', '.'),
                         'deliver', ROW_DELIVER, '(' + ROW_PORT + ')V'))
    return literals


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*cmd):
    result = subprocess.run(cmd, capture_output=True, text=True, errors='replace')
    require(result.returncode == 0, f'{cmd[0]} failed: {result.stderr.strip()}')
    return result.stdout


def check_archive(archive, origin):
    for name in archive.namelist():
        require(not (name.startswith('smallthingz/ui/') and name.endswith('.class')),
                f'obsolete Kotlin UI class in {origin}: {name}')


def check_compile_inputs(receipt, task):
    data = json.loads(receipt.read_text())
    require(data.get('task') == f':app:{task}', f'{receipt}: unexpected compiler task')
    inputs = data.get('inputFiles')
    require(isinstance(inputs, list), f'{receipt}: missing compiler inputs')
    sources = [Path(name) for name in inputs if Path(name).suffix in {'.java', '.kt'}]
    for path in sources:
        # Package declarations identify the obsolete library even when the file
        # lives outside its conventional package directory. Ignore comments and literals.
        package = declared_package(path.read_text())
        require(package != 'smallthingz.ui' and not package.startswith('smallthingz.ui.'),
                f'obsolete Kotlin UI source in {task}: {path}')
    archives = {Path(name) for name in inputs if Path(name).suffix in {'.jar', '.aar'}}
    return len(sources), archives


def declared_package(source):
    # Tokenize only the preamble up to the package declaration. Kotlin block
    # comments nest, and file annotations can contain quoted package-like text.
    tokens = iter(re.finditer(r'//[^\n]*|/\*|\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"'
                              r"|'(?:\\.|[^'\\])*'|`[^`]*`|[\w$]+|[^\s]", source))
    depth = 0
    for match in tokens:
        token = match[0]
        if token == '/*':
            depth += 1
        elif token == '*/' and depth:
            depth -= 1
        elif not depth and token == 'package':
            parts = []
            for part in tokens:
                value = part[0]
                if len(parts) % 2 == 0 and re.fullmatch(r'`[^`]+`|[\w$]+', value):
                    parts.append(value.strip('`'))
                elif len(parts) % 2 and value == '.':
                    parts.append('.')
                else:
                    break
            return ''.join(parts)
    return ''


def check_capture_packet(style, window, renderer):
    # The method descriptor cannot distinguish the nine style values from the two selector heights.
    def compact(source):
        return ''.join(source.split())

    fields = ('preferredWidthDp', 'preferredHeightDp', 'selectorWidthDp', 'selectorHeightDp',
              'selectorSpacingDp', 'segmentWidthDp', 'actionHeightDp', 'actionSpacingDp',
              'actionSizeDp', 'one', 'loop')
    require('funinputs(one:Int,loop:Int)=intArrayOf(' + ','.join(fields) + ')' in compact(style)
            and 'style.inputs(oneHeight,loopHeight)' in compact(style), 'invalid capture control packet producer')
    require('@KeepprivatefuncaptureControlInputs()=captureMeasure.inputs(captureControlStyle)' in compact(window),
            'missing capture control packet binding')
    expected = ('env.call_method(self.callbacks.owner.as_obj(),jni_str!("captureControlInputs"),'
                'jni_sig!("()[I"),&[])?.l()?;letinputs=env.cast_local::<jni::objects::JIntArray>(inputs)?;'
                'letmutvalues=[0;11];env.get_int_array_region(&inputs,0,&mutvalues)?;'
                'let[w,h,sw,sh,spacing,segment,ah,gap,size,one,two]=values;')
    require(expected in compact(renderer), 'invalid bounded capture control packet read')


def check_incident_lookup(window, renderer):
    require(re.search(r'@Keep\s+private\s+fun\s+incidentDetailHeights\s*\(\s*\)', window),
            'missing kept incidentDetailHeights callback')
    require(re.search(r'call_method\s*\(\s*self\.callbacks\.owner\.as_obj\(\)\s*,\s*'
                      r'jni_str!\("incidentDetailHeights"\)\s*,\s*jni_sig!\("\(\)\[I"\)', renderer),
            'missing incidentDetailHeights instance lookup on the window owner')


def rust_static_lookups(renderer):
    return re.findall(r'call_static_method\s*\(\s*jni_str!\("([^"]+)"\)\s*,\s*'
                      r'jni_str!\("([^"]+)"\)\s*,\s*jni_sig!\("([^"]+)"\)', renderer)


def check_range_mount_lookup(library):
    # Don't satisfy mount_range's callback with an unrelated helper or a commented-out call.
    library = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', library)
    mount = re.search(r'^pub fn mount_range\b[^{]*\{(.*?)^\}', library, re.M | re.S)
    expected = (RANGE_VIEW_SLOTS[1:-1], 'mount', CURRENT_MANAGED[RANGE_VIEW_SLOTS]['mount'])
    require(mount and rust_static_lookups(mount[1]) == [expected] and LEGACY_RANGE_SLOTS[1:-1] not in library,
            'missing or obsolete RangeViewSlots.mount lookup in mount_range')


def check_readout_sources(inputs, root, window):
    leaf = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'LibraryTimeReadout.kt')
    adapter, ranges, view = (window.with_name(name + '.kt') for name in
                             ('NativeLibraryTimeReadout', 'NativeLibraryRange', 'NativeLibraryRangeView'))
    for path in (leaf, adapter, ranges, view, window):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.java', '.kt')} == {path},
                f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    owner, projection, live, physical, host = map(code, (leaf, adapter, ranges, view, window))
    require(declared_package(leaf.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'classLibraryTimeReadout(' in owner and 'classNativeLibraryTimeReadout(' not in projection,
            'missing supplier readout implementation')
    require('importapp.smallthingz.nativecomponents.reverb.LibraryTimeReadout' in live and
            'view.timeReadout=LibraryTimeReadout(id,ReverbAndroidTypography.port(),R.string.recording_playback_preparing,'
            'R.string.trim_start_accessibility,R.string.trim_end_accessibility,changed,).also{it.update(this)}' in live and
            'vartimeReadout:LibraryTimeReadout?' in physical and
            'readoutOwner=bindTimeReadout(range.id,plane)' in host and 'readoutOwner?.unbindFrom(contentHost)' in host,
            'missing mounted readout or linked resources/port')
    require('returnview.timeReadout?.also{it.bind(contentHost,contentHost.findViewWithTag(id+".position"),'
            'contentHost.findViewWithTag(id+".duration"))}' in projection and
            'funLibraryTimeReadout.update(detail:NativeLibraryDetail)=update(detail.trimming,detail.readoutPreparing,'
            'detail.firstReadoutMillis,detail.lastReadoutMillis)' in projection and
            'if(view.hostResumed)view.timeReadout?.update(this)' in live, 'missing readout bind/update projection')
    require('privatevaltypography:TextViewTypography' in owner and
            'first=Label(id+".position",startBoundary)' in owner and 'last=Label(id+".duration",endBoundary)' in owner and
            'first.attach(positionView)last.attach(durationView)first.write(this,trim,preparing)last.write(this,trim,false)' in owner and
            'first.unit=afirst.write(this,trim,preparing)' in owner and 'last.unit=blast.write(this,trim,false)' in owner,
            'disconnected readout label owner')
    label = owner.partition('privateclassLabel(')[2].partition('privatevalfirst=')[0]
    write = label.partition('funwrite(owner:LibraryTimeReadout,trim:Boolean,preparing:Boolean){')[2]
    require('valtarget=view?.takeIf{it.tag==id}?:return' in write and
            'valtext=libraryReadoutText(target.context,owner.preparingText,unit,trim,preparing)'
            'if(!TextUtils.equals(target.text,text)){target.text=textowner.typography.refreshPlayerTimestamp(target)}' in write and
            owner.count('.refreshPlayerTimestamp(') == 1, 'missing changed-text Label.write refresh')


def check_readout_factory(facade):
    facade = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', facade))
    require('privatestaticfinalTextViewTypographyPORT=newTextViewTypography(R.id.native_text_binding,R.id.native_timestamp_measure,'
            'R.dimen.native_editor_cursor_width,R.integer.native_editor_selection_alpha);'
            in facade and 'publicstaticTextViewTypographyport(){returnPORT;}' in facade, 'missing immutable typography port')
    require('refreshPlayerTimestamp(' not in facade, 'obsolete app timestamp refresh forwarder')


def check_port_lookup(source, receiver, name, port=TEXT_PORT):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    sig = CURRENT_MANAGED[port][name]
    require(re.search(r'env\.call_method\s*\(\s*' + re.escape(receiver) + r'\s*,\s*'
                      + re.escape(f'jni_str!("{name}")') + r'\s*,\s*' + re.escape(f'jni_sig!("{sig}")'),
                      source), f'missing virtual {port}.{name}')


def check_editor_mount(renderer):
    # Rust owns this lookup, not a DEX caller. Check its place in the real editor loop.
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', renderer))
    loop = code.partition('for(index,bounds)ineditors{')[2].partition('letretired:')[0]
    call = ('env.call_method(self.typography.as_obj(),jni_str!("bindSettingsEditor"),'
            'jni_sig!("(Landroid/widget/EditText;I)V"),'
            '&[JValue::Object(self.fields[&token].view()),(theme.accentasi32).into()])?;')
    require('self.fields.insert(token,field);}ifself.page.route=="settings"{' + call +
            '}crate::appearance::style_control(env,self.fields[&token].view(),' in loop and
            code.count('jni_str!("bindSettingsEditor")') == 1 and SETTINGS_APPEARANCE[1:-1] not in code,
            'missing or misplaced settings editor binding')


def check_static_lookups(renderer):
    calls = rust_static_lookups(re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', renderer))
    for owner in (SETTINGS_SELECTORS,):
        for name, sig in MANAGED[owner].items():
            require((owner[1:-1], name, sig) in calls, f'missing Rust static lookup {owner}.{name}{sig}')


def check_rust_signatures(rust, owner, expected, method_pattern=r'\w+'):
    # A dynamically resolved short JNI name carries no parameter, receiver or return type.
    prefix = 'Java_' + owner[1:-1].replace('/', '_') + '_'
    entry = re.compile(r'#\[unsafe\(no_mangle\)\]\s*pub\s+extern\s+"system"\s+fn\s+'
                       + prefix + '(' + method_pattern + r")(?:<'\w+>)?\s*\(([^)]*)\)\s*(?:->\s*(\w+))?\s*\{")
    types = {'jni::objects::JCharArray': '[C', 'jni::objects::JIntArray': '[I', 'jlong': 'J', 'jint': 'I', 'jfloat': 'F', 'jboolean': 'Z', 'jintArray': '[I',
             'i64': 'J', 'i32': 'I', 'f32': 'F', 'bool': 'Z', 'JFloatArray': '[F', 'JByteArray': '[B',
             'JLongArray': '[J', 'f64': 'D', 'JByteBuffer': BUFFER, 'JString': 'Ljava/lang/String;', 'JIntArray': '[I', '': 'V'}
    descriptors = {}
    for name, params, result in entry.findall(rust):
        args = [re.sub(r"<'\w+>", '', param.split(':', 1)[-1].strip())
                for param in params.split(',') if param.strip()]
        if args[:2] == ['jni::EnvUnowned', 'jni::objects::JClass']:
            args[:2] = ['EnvUnowned', 'JClass']
        require(args[:2] == ['EnvUnowned', 'JClass' if supplier_static(owner, name) else 'JObject'], f'wrong Rust JNI receiver for {owner}.{name}')
        require(name not in descriptors, f'duplicate Rust export {owner}.{name}')
        if owner == RENDERER and name == 'openConfigured':
            require(args[2:] == ['JObject'] * 4 + ['JClassLoader', 'JObject'], 'incompatible Rust openConfigured arguments')
            descriptors[name] = CURRENT_METHODS[name].split(')')[0] + ')' + types.get(result, '?')
            continue
        descriptors[name] = '(' + ''.join(types.get(arg, '?') for arg in args[2:]) + ')' + types.get(result, '?')
    require(descriptors == expected, f'incompatible Rust signatures for {owner}: {descriptors}')


def check_home_input_sources(inputs, root, window):
    controller = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeHomeRangeInput.kt')
    view = window.with_name('NativeLibraryRangeView.kt')
    home = window.with_name('NativeHomeRangeContent.kt')
    for path in (controller, view, home):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.java', '.kt')} == {path},
                f'missing or shadowed selected {path.name}')
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', path.read_text()))

    leaf, physical, caller = map(code, (controller, view, home))
    require(declared_package(controller.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'funinterfaceHomeRangeEndpointGeometry{funendpointDragWidthPixels():Float}' in leaf and
            'classNativeHomeRangeInput(' in leaf and 'view.setOnTouchListener{_,event->touch(event)}' in leaf and
            'if(viewisHomeRangeEndpointGeometry)view.endpointDragWidthPixels()elseview.width.toFloat()' in leaf,
            'missing physical Home input controller')
    require('importapp.smallthingz.nativecomponents.reverb.HomeRangeEndpointGeometry' in physical and
            'classNativeLibraryRangeView(' in physical and
            re.search(r'\):View\(context\),(?:\w+,)*HomeRangeEndpointGeometry(?:,\w+)*\{', physical) and
            'overridefunendpointDragWidthPixels():Float{valcontrols=nativeHomeTimelineControls(this)'
            'returnif(controls!=null)controls.timelineWidthPixels()elsewidth.toFloat()}' in physical,
            'missing physical Home endpoint width')
    require('importapp.smallthingz.nativecomponents.reverb.NativeHomeRangeInput' in caller and
            'valinput=NativeHomeRangeInput(view,durationSeconds,startLabelId=R.string.range_start_accessibility,'
            'endLabelId=R.string.range_end_accessibility,' in caller and
            'input.endpointTouch(target,end,event)' in caller and 'input.close()' in caller,
            'missing selected Home input caller')


def check_waveform_input_sources(inputs, root, window):
    owner = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeLibraryWaveformInput.kt')
    view = window.with_name('NativeLibraryRangeView.kt')
    detail = window.with_name('NativeLibraryRange.kt')
    for path in (owner, view, detail, window):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed selected {path.name}')

    def source(path):
        return re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', path.read_text())

    def compact(text):
        return re.sub(r'\s+', '', text)

    def body(text, name):
        match = re.search(r'^    (?:override |private )?fun ' + name + r'\(.*?^    \}', text, re.S | re.M)
        return compact(match[0]) if match else ''

    leaf, physical, caller, geometry = map(source, (owner, view, detail, window))
    implementation, host = compact(leaf), compact(physical)
    require(declared_package(owner.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'interfaceWaveformTrimHost{valtrimCardInsetPx:Int?}' in implementation and
            'whereV:View,V:WaveformTrimHost' in implementation and
            'host.touchDelegate=it' in body(leaf, 'syncHalo') and
            'if(it.host.touchDelegate===it)it.host.touchDelegate=it.previous' in body(leaf, 'detachHalo') and
            'valinset=view.trimCardInsetPx?.coerceAtLeast(0)?.toFloat()' in implementation and
            'returnview.dispatchTouchEvent(local)' in implementation, 'missing supplier input halo route')
    require('importapp.smallthingz.nativecomponents.reverb.NativeLibraryWaveformInput' in host and
            'importapp.smallthingz.nativecomponents.reverb.WaveformTrimHost' in host and
            'overridevartrimCardInsetPx:Int?' in host and
            'waveformInput?:NativeLibraryWaveformInput(this,cancelGesture).also{waveformInput=it}owner.bind(trimming,begin,move,finish)'
            in body(physical, 'bindWaveformInput') and
            'waveformInput?.let{returnit.touch(event)}' in body(physical, 'onTouchEvent') and
            'waveformInput?.let{it.cancel();return}' in body(physical, 'cancelTouch') and
            'waveformInput?.syncHalo()' in body(physical, 'onAttachedToWindow') and
            all('waveformInput?.detachHalo()' in body(physical, n) for n in ('onDetachedFromWindow', 'close')),
            'missing mounted waveform input routing')
    require('view.bindWaveformInput(trimming,::beginGesture,::moveGesture,::finishGesture)' in body(caller, 'bindWaveformInput') and
            'init{bindWaveformInput()' in compact(caller) and
            'fieldsHost?.findViewWithTag<NativeLibraryRangeView>(items[waveIndex].id)' in body(geometry, 'bindTrimGeometry') and
            'wave.trimCardInsetPx=if(cardLeft!=null&&waveLeft!=null)(waveLeft-cardLeft).coerceAtLeast(0)elsenull'
            in body(geometry, 'bindTrimGeometry') and 'bindTrimGeometry(geometry)' in compact(geometry),
            'missing Library input caller or placed card inset')


def check_waveform_motion_sources(inputs, root, view):
    motion = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeLibraryWaveformMotion.kt')
    for path in (motion, view):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', path.read_text()))

    leaf, host = map(code, (motion, view))
    require(declared_package(motion.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            re.search(r'funinterfaceWaveformFrameSink\{funpublish\(\w+:Float(?:,\w+:Float){3},?\)', leaf) and
            'classNativeLibraryWaveformMotion(' in leaf and 'classDisplayWaveformClock:NativeWaveformClock' in leaf and
            'choreographer.postFrameCallback(frame)' in leaf and 'sink.publish(' in leaf and
            'constructor(sink:WaveformFrameSink):this(DisplayWaveformClock(),' in leaf,
            'missing supplier waveform motion, display clock or primitive sink')
    progress = host.partition('funwaveformProgress(')[2].partition('privatefunsyncWaveformMotion(')[0]
    require('importapp.smallthingz.nativecomponents.reverb.NativeLibraryWaveformMotion' in host and
            'importapp.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCEaslayers' in host and
            re.search(r'valmotion=waveformMotion\?:NativeLibraryWaveformMotion\{(\w+),(\w+),(\w+),(\w+)->'
                      r'layers\.motion\(handle,\1,\2,\3,\4\)', progress) and
            'motion.bind(coarseBuilt.toFloat()/coarse.size,detailBuilt.toFloat()/detail.size,loading,morphStarted)' in progress,
            'missing mounted waveform motion sink')


def check_display_sources(view, library, home):
    # Inspect the selected Kotlin methods, not a synthetic DEX caller or shrinker-private names.
    def method(source, name):
        source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
        block = re.search(r'^    (?:override |private )?fun ' + name +
                          r'\(.*?(?=^    (?:private |override )?fun |^})', source, re.M | re.S)
        require(block, f'missing range method {name}')
        return re.sub(r'\s+', '', block[0])

    for name, alias in (('RangeLayers', 'layers'), ('NativeLibraryRaster', 'raster')):
        require(re.search(r'^import\s+app\.smallthingz\.nativecomponents\.reverb\.' + name +
                          r'\.INSTANCE\s+as\s+' + alias + r'\s*$', view, re.M), f'wrong range supplier {name}')
    require('view.bind(' in method(home, 'paintRange') and
            'bindRange(duration,start,end,anchor,0)' in method(view, 'bind'), 'missing legacy Home range bind')
    require('bindTimeline()' in method(library, 'paint') and 'view.bindLibrary(' in method(library, 'bindTimeline')
            and 'bindRange(duration,start,end,anchor,if(trim)2else1)' in method(view, 'bindLibrary'),
            'missing Library display binding')
    bind = method(view, 'bindRange')
    require('if(mode!=0){libraryDisplayBound=truelayers.bindDisplay(handle,' in bind and
            'hostResumed,SystemClock.elapsedRealtime())' in bind and '}elseraster.bind(handle,' in bind,
            'wrong Library/Home range branch')
    active = method(view, 'setResumed')
    require('if(closed||hostResumed==resumed)return' in active and
            'if(libraryDisplayBound)layers.displayActive(handle,resumed,SystemClock.elapsedRealtime())' in active,
            'unguarded display lifecycle')
    require(not re.search(r'\b(?:bind|bindRange|bindLibrary|bindDisplay|displayActive)\(', method(view, 'onDraw')),
            'draw-time range bind')


def check_rename_sources(inputs, root, window, renderer, catalog):
    field = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER_RENAME[1:-1] + '.kt')
    screen = window.with_name('NativeScreen.kt')
    for path in (window, field, screen):
        require({p for p in inputs if p.name in (path.name, path.stem + '.java')} == {path},
                f'missing or shadowed selected {path.name}')

    def compact(text):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', text))

    host, model, view = (compact(p.read_text()) for p in (window, screen, field))
    require(declared_package(field.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'interfaceLibraryRenameItem{' in view and 'classNativeLibraryRenameFieldprivateconstructor(' in view and
            '):ViewGroup(context)' in view and 'items:List<LibraryRenameItem>' in view and
            'NativeLibraryRenameField(layer.context,item).also{layer.addView(it,' in view and
            'importapp.smallthingz.nativecomponents.reverb.LibraryRenameItem' in model and
            re.search(r'data\s+class\s+NativeItem\s*\([^{}]*?\)\s*:\s*ConfirmationAction\s*,\s*LibraryRenameItem\b', screen.read_text()),
            'missing supplier rename ViewGroup or NativeItem implementation')
    for edge in ('importapp.smallthingz.nativecomponents.reverb.NativeLibraryRenameField',
                 'NativeLibraryRenameField.prepare(fields,visual.items,previewCatalog.model!=null,dark,null)',
                 'rename?.place(visual.items,geometry)',
                 'NativeLibraryRenameField.prepare(checkNotNull(fieldsHost),items,catalog.model!=null,dark,::dispatch)',
                 'rename?.place(placedItems,geometry)', 'fieldsHost?.let(NativeLibraryRenameField::retire)'):
        require(edge in host, 'missing rename window edge: ' + edge)
    require('@JvmStaticfunmeasureParts(layer:FrameLayout,width:Int):Long{' in view and
            'valfield=checkNotNull(layer.findViewWithTag<NativeLibraryRenameField>(groupTag))'
            'field.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))'
            'valoutline=field.editor.measuredHeightreturn(outline.toLong()shl32)or(field.measuredHeight-outline).toLong()' in view,
            'missing packed rename outline/support')
    layout = compact(renderer).partition('catalog.layout(&self.page,&mutscene,trim,|kind,width|{')[2].partition('})?;')[0]
    require(('crate::catalog::MeasuredParts::Rename=>jni_str!("' + SUPPLIER_RENAME[1:-1] + '"),') in layout and
            'letparts=env.call_static_method(class,jni_str!("measureParts"),jni_sig!("(Landroid/widget/FrameLayout;I)J"),'
            '&[JValue::Object(self.fields_host.as_obj()),width.into()])?.j()?;Ok(((parts>>32)asi32,partsasi32))' in layout and
            RENAME_FIELD[1:-1] not in compact(renderer) and
            'ifitem.rename_editor(){let(outline,message)=measure(MeasuredParts::Rename,rect.right-rect.left)?;'
            'rect.bottom=rect.top+outline;support=Some((rect.bottom,message));' in compact(catalog),
            'missing live catalog rename measurement')


def check_blob_sources(inputs, root, window):
    view = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeMeasuredBlob.kt')
    binding = window.with_name('NativeBlobBinding.kt')
    for path in (binding, view):
        require({p for p in inputs if p.name in (path.name, path.stem + '.java')} == {path}, f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', path.read_text()))

    host, face = code(binding), code(view)
    require(declared_package(view.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'classNativeMeasuredBlob(context:Context):View(context)' in face and
            'importapp.smallthingz.nativecomponents.reverb.NativeMeasuredBlob' in host and
            'valtarget=view?:NativeMeasuredBlob(activity).also{' in host and 'layer.addView(it,0)' in host and
            'valradius=blob.measuredBaseRadius()' in host, 'missing measured blob View mount or radius consumer')
    require('returnNativeMeasuredBlobRust.baseRadius(size.toFloat(),compact,visuallyEnabled,activity)' in face and
            'NativeMeasuredBlobRust.shape(size.toFloat(),compact,visuallyEnabled,activity,bins,points)' in face,
            'missing measured blob radius/contour calls')


def check_confirmation_sources(inputs, root, window):
    directory = window.parent
    modal = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeConfirmationWindow.kt')
    adapter = directory / 'NativeConfirmationSheet.kt'
    item = directory / 'NativeScreen.kt'
    require({modal, adapter, item} <= inputs and {p for p in inputs if p.name == modal.name} == {modal},
            'missing or shadowed confirmation modal inputs')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))

    caller, resources, leaf = map(code, (window, adapter, modal))
    require('importapp.smallthingz.nativecomponents.reverb.NativeConfirmationWindow' in caller and
            'NativeConfirmationWindow(activity,confirmationWindowResources)' in caller and 'current.bind(model,dark)' in caller,
            'missing production confirmation consumer')
    require('classNativeItem(' in code(item) and ':ConfirmationAction' in code(item),
            'missing app confirmation action implementation')
    require('NativeConfirmationWindow.Resources(' in resources and 'actionsId=R.id.confirm_actions' in resources
            and 'typealiasNativeConfirmationSheet=PlatformConfirmationSheet<NativeItem>' in resources,
            'missing app confirmation resource/model adapter')
    require('classNativeConfirmationDialog(' in leaf and ':ComponentDialog(context,theme)' in leaf,
            'missing supplier confirmation dialog')
    match = re.search(r'val(\w+?)=NativeConfirmationDialog\(activity,', leaf)
    require(match, 'missing direct supplier confirmation constructor')
    receiver = match[1]
    edges = (receiver + '.setContentView(resources.layout)', 'sheet.actions.forEachIndexed', 'DialogFeedbackJni.addAction(' + receiver + ',resources.actionsId,',
             'DialogFeedbackJni.layoutActions(' + receiver + ',resources.actionsId,', 'showMounted(sheet,' + receiver + ')')
    pos = match.end()
    for edge in edges:
        pos = leaf.find(edge, pos)
        require(pos >= 0, 'disconnected confirmation footer: ' + edge)
        pos += len(edge)
    require('window.findViewById<ViewGroup>(resources.actionsId)' in leaf and
            'check(footer.childCount==sheet.actions.size)' in leaf, 'missing mounted confirmation footer')


def check_configured_ports(window):
    code = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', window)
    constructor = re.search(r'pub fn new\(env: &mut Env[^\n]+bindings: &JObject.*?^        }', code, re.M | re.S)
    require(constructor, 'missing configured window constructor')
    lookups = re.findall(r'env\.get_field\(bindings,\s*jni_str!\("([^"]+)"\),\s*jni_sig!\("([^"]+)"\)\)', code)
    require(sorted(lookups) == sorted(WINDOW_PORT_FIELDS.items()) and
            constructor[0].count('env.get_field(bindings,') == len(lookups), 'wrong configured window fields')
    init = re.sub(r'\s+', '', constructor[0])
    mounting = init.index('AndroidAppWindow::new') if 'AndroidAppWindow::new' in init else -1
    for var in ('typography', 'switch_binding', 'clearance', 'buttons'):
        retain = f'let{var}=env.new_global_ref(&{var})?'
        require(init.count(retain) == 1 and init.index(retain) < mounting, f'wrong configured leaf retention: {var}')
    require('new_global_ref(bindings)' not in init, 'unexpected retained window aggregate')
    check_port_lookup(code, 'self.clearance.as_obj()', 'maximumLabelHeight', CLEARANCE_PORT)
    require(SETTINGS_DIAL[1:-1] not in code and
            'self.fields_host.as_obj().into(), fit_width.into(), rtl.into()' in code,
            'wrong clearance measurement host')


def check_duration_sources(inputs, root):
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    names = ('NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt')
    require({p for p in inputs if p.name in names} == {supplier / n for n in names},
            'missing or shadowed supplier duration wheel/model')
    require({app / n for n in ('NativeHomeDurationBounds.kt', 'NativeHomeScreen.kt', 'NativeReverbWindow.kt',
                               'NativeSettingsDurationSlots.kt', 'NativeSettingsDurationWheel.kt')} <= inputs,
            'missing selected duration bounds or adapter')


def check_control_sources(inputs):
    for owner, (kt, rs) in CONTROL_SOURCES.items():
        paths = [path for path in inputs if path.name == kt]
        require(len(paths) == 1, f'expected one selected {kt}')
        native = next((p for p in paths[0].parents if p.name == 'nativeAndroid'), None)
        require(native, f'{kt} outside nativeAndroid sources')
        if owner == CLEARANCE_DIAL:
            root = native.parents[2] / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
            expected = {root / 'ClearanceDial.kt', root / 'ClearanceDialResources.kt'}
            names = {p.name for p in expected} | {'NativeSettingsClearanceDial.kt'}
            require({p for p in inputs if p.name in names} == expected, 'wrong selected clearance dial sources')
            require('bindFace(item.id,item.label,' in re.sub(r'\s+', '', paths[0].read_text()) and
                    'fun maximumLabelHeight(' in (root / 'ClearanceDialResources.kt').read_text(),
                    'missing selected clearance face adapter or measurement')
            bootstrap = paths[0].with_name('ReverbWindowBootstrap.kt')
            require(bootstrap in inputs and 'ReverbWindowBindings(ReverbAndroidTypography.port(),ReverbSwitchPorts.binding(),clearanceDialResources,reverbButtonPresentation,)'
                    in re.sub(r'\s+', '', bootstrap.read_text()), 'missing configured window bootstrap')
        if owner == COMPRESSION_SLIDER:
            face = native.parents[2] / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'CompressionSliderFace.kt')
            require({p for p in inputs if p.name == face.name} == {face}, 'wrong selected CompressionSliderFace.kt')
        rust = native.parents[2] / RENDERER_SRC / rs
        check_rust_signatures(rust.read_text(), MIGRATED[owner], EXPORTED[owner])


def check_route_lookups(source):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    actual = set(re.findall(r'\bJ\(\s*(Get(?:Static)?FieldID)\s*,\s*cls\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)', source))
    expected = {('GetStaticFieldID' if name == 'NAMES' else 'GetFieldID', name, sig)
                for name, sig in ROUTE_FIELDS.items()}
    require(actual == expected, f'incompatible route field lookups: missing {expected - actual}, extra {actual - expected}')


def check_switch_factory(source):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    require(declared_package(source) == 'app.smallthingz.reverb' and
            'importapp.smallthingz.nativecomponents.reverb.SwitchBinding;' in code and
            'privatestaticfinalSwitchBindingPORT=newSwitchBinding(R.string.switch_role,R.string.state_on,R.string.state_off);'
            in code and 'staticSwitchBindingbinding(){returnPORT;}' in code, 'wrong switch resource factory')


def check_switch_mount(window, appearance):
    def code(source):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    live = code(window)
    require('letswitch_binding=env.new_global_ref(&switch_binding)?' in live and
            'style_control(env,&child,self.typography.as_obj(),self.switch_binding.as_obj(),theme,style,' in live,
            'missing mounted switch binding')
    style = re.search(r'^pub fn style_control\b(.*?)^}', appearance, re.M | re.S)
    require(style and 'ifkind=="toggle"&&env.is_instance_of(view,jni_str!("android/widget/CheckedTextView"))?{'
            'switch_drawable(env,view,switch_binding,theme,density,checked,enabled)?;' in code(style[1]),
            'missing styled toggle drawable')
    leaf = re.search(r'^fn switch_drawable\b(.*?)^}', appearance, re.M | re.S)
    require(leaf, 'missing switch drawable')
    check_port_lookup(leaf[1], 'switch_binding', 'bind', SWITCH_PORT)


def check_window_owner(source):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    calls = re.findall(r'\bRendererBridge\.openConfigured\s*\(([^()\n]+)\)', source)
    expected = ('controls,backdrop,fields', 'content,backdrop,fields', 'content,layers,fields',
                'content,layers,inputLayer', 'content,layers,fields')
    require([re.sub(r'\s+', '', args) for args in calls] ==
            ['this@NativeReverbWindow,' + triple + ',activity.classLoader,reverbWindowBindings' for triple in expected]
            and len(re.findall(r'\bRendererBridge\.openConfigured\b', source)) == len(expected)
            and not re.search(r'\bRendererBridge\.(?:nativeOpen|openWithTypography|openWithSwitchBinding)\b', source), 'wrong renderer opens or typography port')
    for name in CURRENT_MANAGED[WINDOW]:
        require(re.search(r'@(?:androidx\.annotation\.)?Keep\s+private\s+fun\s+' + name + r'\s*\(', source),
                f'missing kept window callback {name}')


def check_material_bindings(source, rules, appearance):
    owner = SUPPLIER_MATERIAL[1:-1]
    cls = owner.rsplit('/', 1)[1]
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    decl = re.search(r'\bclass\s+' + cls + r'\s+extends\s+(?:android\.graphics\.drawable\.)?LayerDrawable\s*\{', source)
    require(decl and declared_package(source) == owner.rsplit('/', 1)[0].replace('/', '.'),
            'wrong supplier drawable class')
    # Only declarations directly inside the drawable count, not nested helpers.
    body = source[decl.end():]
    while re.search(r'\{[^{}]*\}', body):
        body = re.sub(r'\{[^{}]*\}', ';', body)
    body = body.split('}', 1)[0]
    rules = re.sub(r'#[^\n]*', '', rules)
    require(MATERIAL[1:-1].replace('/', '.') not in rules, 'stale material keep owner')
    blocks = re.findall(r'^\s*-keep(?:,allowoptimization)?\s+class\s+' + re.escape(owner.replace('/', '.')) +
                        r'\s*\{([^}]*)\}', rules, re.M)
    members = {re.sub(r'\s*([(),])\s*', r'\1', ' '.join(m.split())) for b in blocks for m in b.split(';')}
    imports = set(re.findall(r'\bimport\s+([\w.]+);', source))
    def java_type(t):
        if t.startswith('['):
            return java_type(t[1:]) + '[]'
        return t[1:-1].replace('/', '.') if t.startswith('L') else {'V':'void','Z':'boolean','F':'float','I':'int'}[t]
    def spelling(t):
        simple = t.rsplit('.', 1)[-1]
        return '(?:' + re.escape(t) + '|' + re.escape(simple) + ')' if t.removesuffix('[]') in imports else re.escape(t)
    for name, sig in CURRENT_MANAGED[SUPPLIER_MATERIAL].items():
        params, result = sig[1:].split(')')
        args = [java_type(t) for t in re.findall(r'\[*L[^;]+;|\[*[ZFI]', params)]
        ctor = name == '<init>'
        prefix = cls if ctor else r'static\s+' + spelling(java_type(result)) + r'\s+' + name
        pattern = r'(?:^|;)\s*(?:(?:private|public|protected)\s+)?' + prefix + r'\s*\(\s*' + r'\s*,\s*'.join(
            spelling(t) + r'\s+\w+' for t in args) + r'\s*\)\s*;'
        require(re.search(pattern, body), f'wrong material declaration {name}{sig}')
        member = ('' if ctor else 'static ' + java_type(result) + ' ') + name + '(' + ','.join(args) + ')'
        require('*' in members or any(re.sub(r'^(public|protected|private) ', '', m) == member for m in members),
                f'missing supplier material keep rule {name}')
    appearance = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', appearance)
    release = re.search(r'\bfn release_background\b[^{]*\{(.*?)^\}', appearance, re.M | re.S)
    require(MATERIAL[1:-1] not in appearance and release and
            (owner, 'release', CURRENT_MANAGED[SUPPLIER_MATERIAL]['release']) in rust_static_lookups(release[1]),
            'wrong material release lookup')


def check_supplier_source(source, owner):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    name = owner[1:-1].rsplit('/', 1)[1]
    decl = re.search(r'\b(?:(public|private|protected)\s+)?final\s+class\s+' + name + r'\b', source)
    require(declared_package(source) == SUPPLIER[1:-1].replace('/', '.') and decl and
            decl[1] == (None if owner == IDS else 'public'), f'wrong supplier class {owner}')
    imports = {path.rsplit('.', 1)[1]: path.replace('.', '/') for path in
               re.findall(r'\bimport\s+([\w.]+);', source)}
    primitives = dict(zip('byte int long float double boolean void char'.split(), 'BIJFDZVC'))

    def descriptor(t):
        if owner == PROJECTION and t == 'Class<?>':
            return 'Ljava/lang/Class;'
        t = re.sub(r'<[\w.]+>', '', t)  # Erased collection element type.
        if t.endswith('[]'):
            return '[' + descriptor(t[:-2])
        first, *nested = t.split('.')
        path = (BINDER[1:-1] if owner == TIMESTAMP and first == 'Binder' else
                owner[1:-1] if first == name else imports.get(first, 'java/lang/' + first))
        if owner == RENDERER and t == 'ReverbWindowBindings':
            return SUPPLIER + t + ';'
        if owner == ENTRY_POLICY and t == 'NativeRouteStack':
            return 'L' + imports.get(t, ROUTE_STACK[1:-1]) + ';'
        return primitives.get(t, 'L' + '$'.join([path, *nested]) + ';')

    declarations = re.findall(r'\b(public|private)\s+(static\s+)?native\s+(?:@Nullable\s+)?([\w.\[\]<>]+)\s+'
                              r'(\w+)\s*\(([^()]*)\)\s*;', source)
    methods = {}
    for access, static, result, method, args in declarations:
        require(access == ('private' if (owner, method) in PRIVATE_NATIVES else 'public'),
                f'wrong native visibility {owner}.{method}')
        require(bool(static) == supplier_static(owner, method) and method not in methods,
                f'wrong receiver or overload {owner}.{method}')
        methods[method] = '(' + ''.join(descriptor(arg.split()[0]) for arg in args.split(',') if arg.strip()) + ')' + descriptor(result)
    expected = {} if owner == RANGE_VIEW_SLOTS else CURRENT_EXPORTS[owner]
    require(len(declarations) == len(re.findall(r'\bnative\b', source)) and methods == expected,
            f'incompatible Java native declarations {owner}: {methods}')


def check_parcel_selection(inputs, root, kotlin):
    base = root / 'native-components/app/reverb/android/legacy-parcel'
    names = [
        'java/androidx/compose/runtime/ParcelableSnapshotMutableState.java',
        'java/androidx/compose/runtime/ParcelableSnapshotMutableIntState.java',
    ]
    if kotlin:
        names.append('kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt')
    expected = {base / n for n in names}
    basenames = {n.name for n in expected}
    selected = {p for p in inputs if p.name in basenames}
    require(selected == expected, 'missing or shadowed supplier legacy parcel compiler input')


def check_sources(receipts, variant='release', contract='current'):
    artifacts = set()
    sources = 0
    for suffix in ('Kotlin', 'JavaWithJavac'):
        task = f'compile{variant.capitalize()}{suffix}'
        receipt = receipts / f'executed-{task}.json'
        if not receipt.exists():
            require(contract != 'current', f'missing executed compiler receipt for {task}')
            # Historical captures can predate executed manifests; never use this for current provenance.
            receipt = receipts / f'configured-{task}.json'
        if suffix == 'Kotlin' and contract in ('current', INCIDENT_CAPTURE, INCIDENT_CAPTURE[:8]):
            inputs = {Path(name) for name in json.loads(receipt.read_text()).get('inputFiles', [])}
            windows = [path for path in inputs if path.name == 'NativeReverbWindow.kt']
            if contract == 'current':
                check_control_sources(inputs)
                require(len(windows) == 1, 'expected one selected NativeReverbWindow.kt')
            for window in windows:
                style = window.with_name('NativeCaptureControlStyle.kt')
                require(style in inputs, 'missing selected capture control packet producer')
                app_src = next(parent for parent in window.parents if parent.name == 'nativeAndroid').parent
                if contract == 'current':
                    check_duration_sources(inputs, app_src.parents[1])
                rust_src = (app_src.parents[1] / RENDERER_SRC if contract == 'current'
                            else app_src / 'main/rust/reverb-ui/src')
                renderer = (rust_src / 'window.rs').read_text()
                window_source = window.read_text()
                check_capture_packet(style.read_text(), window_source, renderer)
                check_incident_lookup(window_source, renderer)
                if contract == 'current':
                    check_rename_sources(inputs, app_src.parents[1], window, renderer, (rust_src / 'catalog.rs').read_text())
                    check_blob_sources(inputs, app_src.parents[1], window)
                    check_rust_signatures((rust_src / 'blob.rs').read_text(), MIGRATED[BLOB], CURRENT_EXPORTS[MIGRATED[BLOB]])
                    check_confirmation_sources(inputs, app_src.parents[1], window)
                    check_parcel_selection(inputs, app_src.parents[1], kotlin=True)
                    access = app_src.parents[1] / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'AndroidAccessSettings.kt')
                    access_names = {access.name, 'AllFilesAccess.kt', 'BatteryOptimization.kt', 'ReleasedAccessSettingsLink.kt'}
                    require({p for p in inputs if p.name in access_names} == {access},
                            'missing or shadowed Android access settings input')
                    for filename, edge in (('NativeHomeRangeFooter.kt', 'reverbButtonPresentation.bind('),
                                           ('NativeLibraryToolbarGlyph.kt', 'reverbButtonPresentation.motionArt(')):
                        caller = window.with_name(filename)
                        require(caller in inputs and edge in caller.read_text(), f'missing selected button caller {filename}')
                    require(not any(p.name in ('NativeLibraryRecordingRows.kt', 'ReferenceRecordingRows.kt')
                                    for p in inputs), 'recording-row oracle or withdrawn binder in production inputs')
                    ranges = [window.with_name(name + '.kt') for name in
                              ('NativeLibraryRangeView', 'NativeLibraryRange', 'NativeHomeRangeContent')]
                    require(set(ranges) <= inputs, 'missing selected range display sources')
                    check_home_input_sources(inputs, app_src.parents[1], window)
                    check_waveform_input_sources(inputs, app_src.parents[1], window)
                    check_waveform_motion_sources(inputs, app_src.parents[1], ranges[0])
                    check_display_sources(*(path.read_text() for path in ranges))
                    check_rust_signatures((rust_src / 'range.rs').read_text(), MIGRATED[RANGE], DISPLAY_BINDINGS,
                                          'bindDisplay|displayActive')
                    screen = window.with_name('NativeLibraryScreen.kt')
                    require(screen in inputs and window.with_name('NativeLibraryAttachPlayback.kt') not in inputs,
                            'wrong selected Library attachment grant owner')
                    model = window.with_name('NativeLibraryWindow.kt')
                    host = window.with_name('NativeLibraryWindowHost.kt')
                    require({model, host} <= inputs, 'missing selected Library window model/host')
                    for path, calls in ((model, ('open','close','publish','request','retainPage','releasePage')),
                                        (host, ('poll','inspect','completePlacement')), (window, ('present',))):
                        code = path.read_text()
                        require(all('LibraryWindowBridge.' + m + '(' in code for m in calls),
                                f'missing selected Library window calls in {path.name}')
                    check_rust_signatures((rust_src / 'catalog_state/bridge.rs').read_text() +
                                          (rust_src / 'lib.rs').read_text(), LIBRARY_WINDOW, CURRENT_EXPORTS[LIBRARY_WINDOW])
                    playback = screen.read_text()
                    require('import ' + LIBRARY_ATTACH[1:-1].replace('/', '.') in playback and
                            'attachPlayback = LibraryAttachPlayback()' in playback and
                            'attachPlayback.arm(detail.view)' in playback and 'attachPlayback.retire()' in playback,
                            'Library screen must arm/retire the supplier grant on the mounted detail view')
                    viewport = window.with_name('NativeLibraryRefreshViewport.kt')
                    require(viewport in inputs, 'missing selected NativeLibraryRefreshViewport.kt')
                    check_refresh_source(viewport.read_text())
                    for owner, file in ((REFRESH_SURFACE, 'library_refresh.rs'), (REFRESH_MOUNT, 'library_refresh_access.rs')):
                        check_rust_signatures((rust_src / file).read_text(), owner, CURRENT_EXPORTS[owner])
                    check_window_owner(window_source)
                    check_projection_lookups(app_src.parents[1])
                    root = app_src.parents[1]
                    check_brand_bindings((root / SUPPLIER_ROOT / 'cpp/about_plate.inc').read_text(),
                                         (root / 'native-components/platform/android/consumer-rules.pro').read_text())
                    require(re.search(r'^import\s+' + re.escape(PROJECTION[1:-1].replace('/', '.')) + r'\s*$',
                                      window_source, re.M), f'missing projection supplier binding {PROJECTION}')
                    check_route_lookups((app_src.parents[1] / SUPPLIER_ROOT / 'route_policy.c').read_text())
                    for filename, edge in (('NativeHomeRangeFooter.kt', 'reverbButtonPresentation.bind('),
                                           ('NativeLibraryToolbarGlyph.kt', 'reverbButtonPresentation.motionArt(')):
                        caller = window.with_name(filename)
                        require(caller in inputs and edge in caller.read_text(), f'missing selected button caller {filename}')
                    require(not any(p.name in ('ReverbToolbarIcons.kt', 'NativeSettingsStorage.kt') for p in inputs),
                            'obsolete selected app button owner')
                    require(window.parent / 'NativeSettingsSelectorSlots.kt' in inputs, 'missing selected NativeSettingsSelectorSlots')
                    facade = window.parent / 'nativeui/ReverbAndroidTypography.java'
                    check_readout_sources(inputs, app_src.parents[1], window)
                    check_editor_mount(renderer)
                    check_port_lookup(renderer, 'self.typography.as_obj()', 'measureTimestamp')
                    appearance = (rust_src / 'appearance.rs').read_text()
                    check_port_lookup(appearance, 'typography', 'bindRole')
                    check_switch_mount(renderer, appearance)
                    require(SWITCH[1:-1] not in appearance, 'obsolete app switch lookup')
                    motion = (rust_src / 'switch_motion.rs').read_text()
                    check_rust_signatures(appearance + '\n' + motion, MIGRATED[SWITCH], CURRENT_EXPORTS[MIGRATED[SWITCH]])
                    type_owner = MIGRATED[TYPOGRAPHY]
                    check_rust_signatures(appearance + '\n' + (rust_src / 'typography.rs').read_text(),
                                          type_owner, CURRENT_EXPORTS[type_owner])
                    check_configured_ports(renderer)
                    toolbar = (rust_src / 'toolbar_icons.rs').read_text()
                    for method in ('bind', 'bindStorage'):
                        check_port_lookup(toolbar, 'buttons', method, BUTTON_PORT)
                    check_port_lookup(renderer, 'self.buttons.as_obj()', 'measure', BUTTON_PORT)
                    require('toolbar_icons::apply(env, self.buttons.as_obj(),' in renderer,
                            'missing mounted button presentation')
                    check_static_lookups(renderer)
                    check_range_mount_lookup((rust_src / 'library.rs').read_text())
                    bridge = (rust_src / 'lib.rs').read_text()
                    check_rust_signatures(bridge, RENDERER, CURRENT_METHODS)
                    check_rust_signatures((rust_src / 'detail_reveal.rs').read_text(), DETAIL_REVEAL,
                                          CURRENT_EXPORTS[DETAIL_REVEAL])
        if suffix == 'JavaWithJavac' and contract == 'current':
            selected = {Path(name) for name in json.loads(receipt.read_text()).get('inputFiles', [])}
            blob_bridge = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (MIGRATED[BLOB][1:-1] + '.java')
            require({p for p in selected if p.name == blob_bridge.name} == {blob_bridge},
                    'missing or shadowed selected NativeMeasuredBlobRust.java')
            check_parcel_selection(selected, app_src.parents[1], kotlin=False)
            port = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (TEXT_PORT[1:-1] + '.java')
            require({p for p in selected if p.name in (facade.name, port.name)} == {facade, port},
                    'missing or shadowed selected timestamp facade/port')
            require(not any(p.name in ('ReverbSettingsAppearance.java', 'ReverbSettingsAppearance.kt') for p in selected | inputs),
                    'obsolete selected app settings editor owner')
            factory = window.with_name('ReverbSwitchPorts.java')
            package_window_port = port.with_name('ReverbWindowBindings.java')
            require(package_window_port in selected, 'missing selected ReverbWindowBindings.java')
            for name in ('ButtonPresentation.java', 'ButtonStorage.java'):
                require({p for p in selected if p.name == name} == {port.with_name(name)}, f'wrong selected {name}')
            require('new NativeHomeGlyphDrawable(' in port.with_name('ButtonPresentation.java').read_text(),
                    'missing supplier button glyph construction')
            aggregate = package_window_port.read_text()
            for field, sig in WINDOW_PORT_FIELDS.items():
                leaf = sig.rsplit('/', 1)[-1][:-1]
                require(re.search(r'\bprivate\s+final\s+' + leaf + r'\s+' + field + r'\s*;', aggregate),
                        f'missing private final source field {field}')
            require(factory in selected, 'missing selected switch resource factory')
            package = port.parent
            mark = package / 'ReverbSwitchMark.java'
            binding = package / 'SwitchBinding.java'
            require({mark, binding} <= selected and
                    {p for p in selected if p.name in ('ReverbSwitchMark.java', 'SwitchBinding.java', 'ReverbSwitchSpring.java')}
                    == {mark, binding}, 'wrong selected switch leaf/port')
            check_switch_factory(factory.read_text())
            check_readout_factory(facade.read_text())
            sampler = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (ROW_SAMPLER[1:-1] + '.java')
            require(sampler in selected, 'missing selected supplier RecordingRowSampler.java')
            drawable = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (SUPPLIER_MATERIAL[1:-1] + '.java')
            require(drawable in selected, f'missing selected supplier {drawable.name}')
            root = app_src.parents[1]
            check_material_bindings(drawable.read_text(), (root / 'native-components/platform/android/consumer-rules.pro').read_text(),
                                    (root / RENDERER_SRC / 'appearance.rs').read_text())
            for owner in SUPPLIER_OWNERS | {RANGE_VIEW_SLOTS}:
                bridge = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (owner[1:-1] + '.java')
                require(bridge in selected, f'missing selected supplier {bridge.name}')
                check_supplier_source(bridge.read_text(), owner)
        if contract == 'current':
            panel = app_src.parents[1] / SUPPLIER_ROOT / 'panel/java' / (SUPPLIER[1:] + 'NativeAnchoredMenuPanel.java')
            task_inputs = inputs if suffix == 'Kotlin' else selected
            require({p for p in task_inputs if p.name == panel.name} == {panel},
                    'missing or shadowed supplier menu panel')
            if suffix == 'Kotlin':
                require(window.with_name('NativeAnchoredMenu.kt') in inputs, 'missing selected menu host')
        count, compiler_archives = check_compile_inputs(receipt, task)
        sources += count
        artifacts.update(compiler_archives)
    require(sources, f'no selected {variant} compiler sources in {receipts}')
    for scope in ('CompileClasspath', 'RuntimeClasspath'):
        receipt = receipts / f'{variant}{scope}.json'
        entries = json.loads(receipt.read_text())
        require(isinstance(entries, list) and entries, f'{receipt}: empty dependency graph')
        for entry in entries:
            path = Path(entry['file'])
            require(path.exists(), f'{receipt}: missing resolved artifact {path}')
            artifacts.add(path)
    for path in sorted(artifacts):
        if path.is_dir():
            require(not any((path / 'smallthingz/ui').rglob('*.class')),
                    f'obsolete Kotlin UI classes in {path}')
        elif path.suffix in {'.aar', '.jar'}:
            with ZipFile(path) as archive:
                check_archive(archive, path)
                if path.suffix == '.aar':
                    for name in archive.namelist():
                        if name == 'classes.jar' or (name.startswith('libs/') and name.endswith('.jar')):
                            with ZipFile(BytesIO(archive.read(name))) as jar:
                                check_archive(jar, f'{path}!{name}')


def check_manifest(xml):
    manifest = ET.fromstring(xml)
    require(manifest.get('package') == PACKAGE, 'unexpected application ID')
    app = manifest.find('application')
    require(app is not None and app.get(ANDROID + 'enabled', 'true') == 'true', 'missing or disabled application')
    launchers = []
    for activity in list(app):
        if activity.tag not in {'activity', 'activity-alias'}:
            continue
        for entry in activity.findall('intent-filter'):
            actions = {n.get(ANDROID + 'name') for n in entry.findall('action')}
            categories = {n.get(ANDROID + 'name') for n in entry.findall('category')}
            if 'android.intent.action.MAIN' in actions and 'android.intent.category.LAUNCHER' in categories:
                launchers.append(activity)
                break
    require(len(launchers) == 1, 'expected exactly one MAIN/LAUNCHER component')
    launcher = launchers[0]
    require(launcher.tag == 'activity' and launcher.get(ANDROID + 'name') in
            {'.MainActivity', PACKAGE + '.MainActivity'} and launcher.get(ANDROID + 'exported') == 'true'
            and launcher.get(ANDROID + 'enabled', 'true') == 'true', 'expected exported MainActivity launcher')


WHEEL_PARENT = 'Landroid/view/ViewGroup;'


def class_blocks(lines):
    descriptor = None
    wheel_parent = replay_code = False
    body = []
    for line in lines:
        header = line.startswith("  Class descriptor") and re.fullmatch(r"  Class descriptor\s*: '([^']+)'\s*", line)
        if header:
            if descriptor:
                yield descriptor, ''.join(body)
            descriptor = header[1]
            wheel_parent = replay_code = False
            body = []
        elif line.startswith('  Superclass'):
            wheel_parent = line.rstrip().endswith("'" + WHEEL_PARENT + "'")
            if wheel_parent or descriptor in DEX_OWNERS or (descriptor and descriptor.startswith(SUPPLIER)):
                body.append(line)
        # In an obfuscated Replay, keep only the method with the stable draw argument list.
        elif '|[' in line and (line.rstrip().endswith(':' + WHEEL_DRAW) or
                               (descriptor == VIS_SERVICE and line.rstrip().endswith(VIS_SERVICE_LABELS))):
            replay_code = True
            body.extend(('\n', line))  # Never merge retained method bodies across discarded metadata.
        elif replay_code and re.match(r'^[0-9a-f]+:', line):
            body.append(line)
        elif wheel_parent or descriptor in DEX_OWNERS or (descriptor and descriptor.startswith(SUPPLIER)) or ('invoke-' in line and
                                          (SUPPLIER in line or any(owner in line for owner in (WINDOW, BLOB, MATERIAL, SWITCH, SETTINGS_DIAL, SETTINGS_APPEARANCE, RENAME_FIELD, OLD_ICONS, SETTINGS_STORAGE, *LEGACY_CONFIRM, LEGACY_RANGE_SLOTS, FINE_SEEK, *CONTROL_SOURCES)))):
            body.append(line)
        if not line[:1].isalnum():
            replay_code = False
    require(descriptor, 'empty DEX class table')
    yield descriptor, ''.join(body)


def method_code(body, owner, name, signature):
    label = owner[1:-1].replace('/', '.') + '.' + name + ':' + signature
    block = re.search(r'\|\[[0-9a-f]+\] ' + re.escape(label) + r'\s*\n((?:[0-9a-f]+:[^\n]*\n)*)', body)
    return block[1] if block else ''


def check_visualization(classes):
    def code(owner, name, sig):
        return method_code(classes.get(owner, ''), owner, name, sig)

    def has(body, op, owner, name, sig):
        return re.search(r'\|[0-9a-f]+: invoke-' + op + r'(?:/range)? [^\n]+, ' +
                         re.escape(owner + '.' + name + ':' + sig) + r'(?=\s|$)', body)

    consume = code(VIS_SERVICE, 'consumeQueuedCapture', VIS_CONSUME)
    # Permit R8 to inline the private publish/factory bodies into their callers.
    caller = (code(VIS_SERVICE, 'publishVisualization', VIS_PUBLISH)
              if has(consume, 'direct', VIS_SERVICE, 'publishVisualization', VIS_PUBLISH) else consume)
    factory = (code(VIS_SERVICE, 'visualizationAnalyzerForAudioOwner', VIS_FACTORY)
               if has(caller, 'direct', VIS_SERVICE, 'visualizationAnalyzerForAudioOwner', VIS_FACTORY) else caller)
    require(has(factory, 'direct', VIS_ANALYZER, '<init>', '()V'), 'missing visualization owner construction')
    require(has(caller, 'virtual', VIS_ANALYZER, 'analyze', VIS_ANALYZE), 'disconnected visualization analyzer')
    ctor = code(VIS_ANALYZER, '<init>', '()V')
    require(ctor and VIS_FFT + '.' not in ctor and 'Ljava/lang/System;.loadLibrary:' not in ctor,
            'missing or eager visualization analyzer constructor')
    analyze = code(VIS_ANALYZER, 'analyze', VIS_ANALYZE)
    require(has(analyze, 'static', VIS_FFT, 'spectrum256', VIS_SPECTRUM), 'missing VisualizationFft.spectrum256 in production analyzer')
    require(not has(analyze, 'static', VIS_FFT, 'transform256', '([F[F[F[F)V'), 'legacy FFT in production analyzer')
    init = code(VIS_FFT, '<clinit>', '()V')
    require(re.search(r'\|[0-9a-f]+: const-string(?:/jumbo)? (v\d+), "reverb_file_move"[^\n]*\n'
                      r'[^\n]*\|[0-9a-f]+: invoke-static(?:/range)? \{\1(?: \.\. \1)?\}, '
                      r'Ljava/lang/System;\.loadLibrary:\(Ljava/lang/String;\)V', init),
            'missing visualization core load')


def check_refresh_source(source):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', source)
    require(declared_package(source) == PACKAGE and
            re.search(r'^\s*import\s+app\.smallthingz\.nativecomponents\.reverb\.LibraryRefreshMount\s*$', source, re.M),
            'wrong LibraryRefreshMount source binding')

    def block(text, start):
        match = re.search(start + r'\s*\{', text)
        if match:
            depth = 1
            for brace in re.finditer(r'[{}]', text[match.end():]):
                depth += 1 if brace[0] == '{' else -1
                if not depth:
                    return text[match.end():match.end() + brace.start()]
        return ''

    viewport = block(source, r'\bclass\s+NativeLibraryRefreshViewport\b[^{]*')
    bind = block(viewport, r'\bfun\s+bindRefresh\s*\([^{]*')
    sample = block(viewport, r'\bfun\s+sample\s*\([^{]*')
    pre_draw = block(viewport, r'\bval\s+sampleFrame\s*=\s*ViewTreeObserver\.OnPreDrawListener')
    require(re.search(r'\bLibraryRefreshMount\s*\(\s*this\s*,', bind)
            and re.search(r'\baddOnPreDrawListener\s*\(\s*sampleFrame\s*\)', bind)
            and re.search(r'\bsample\s*\(\s*SystemClock\.uptimeMillis\(\)\s*\)', bind)
            and re.search(r'\bsample\s*\(\s*now\s*\)', pre_draw)
            and re.search(r'\bindicator\s*\?\.\s*sample\s*\(', sample)
            and not re.search(r'\boverride\s+fun\s+(?:draw|onDraw)\s*\(', viewport),
            'missing mounted LibraryRefreshMount sampling or obsolete viewport draw')


def check_wheel_draw(classes):
    # The public compatibility overload anchors the replay target even if R8 renames it.
    # Match exactly this pair of calls, never an arbitrary helper chain elsewhere in the DEX.
    calls = re.compile(r'\|[0-9a-f]+: invoke-(\w+)(?:/range)? [^\n]+, (L[^;]+;)\.([^:]+):(\S+)')
    def replay_calls(code):
        return {(target, name) for op, target, name, sig in calls.findall(code)
                if op == 'virtual' and sig == WHEEL_DRAW and target != WHEEL_BRIDGE}
    bridge = classes[WHEEL_BRIDGE]
    shared = replay_calls(method_code(bridge, WHEEL_BRIDGE, 'draw', WHEEL_DRAW))
    if WHEEL_REPLAY in classes:
        shared &= {(WHEEL_REPLAY, 'draw')}
    sig = '(' + CANVAS + ')V'
    leaves = [DURATION_WHEEL] if DURATION_WHEEL in classes else classes
    live = set()
    for leaf in leaves:
        body = classes[leaf]
        if not re.search(r"^  Superclass\s*: '" + re.escape(WHEEL_PARENT) + "'", body, re.M):
            continue
        access = re.search(r"name\s*: 'onDraw'\s+type\s*: '" + re.escape(sig)
                           + r"'\s+access\s*: 0x[\da-fA-F]+ \(([^)]*)\)", body)
        flags = set(access[1].split()) if access else set()
        if flags & {'PUBLIC', 'PROTECTED'} and not flags & {'STATIC', 'ABSTRACT', 'NATIVE'}:
            live.update(shared & replay_calls(method_code(body, leaf, 'onDraw', sig)))
    require(len(live) == 1, 'missing common Replay.draw in wheel onDraw and compatibility wrapper')
    owner, name = live.pop()
    code = method_code(classes.get(owner, ''), owner, name, WHEEL_DRAW)
    project = ('static', WHEEL_BRIDGE, 'project', WHEEL_PROJECT)
    instructions = calls.findall(code)
    positions = []
    for i, edge in enumerate(instructions):
        if edge[:2] == project[:2] and edge[3] == WHEEL_PROJECT:
            # javac --release 8 lowers nested-class access to a synthetic outer static forwarder.
            accessor = edge[2]
            if (edge == project or
                (re.search(r"name\s*: '" + re.escape(accessor) + r"'\s+type\s*: '" + re.escape(WHEEL_PROJECT)
                           + r"'\s+access\s*: 0x[\da-fA-F]+ \([^)]*\bSYNTHETIC\b", bridge)
                 and calls.findall(method_code(bridge, WHEEL_BRIDGE, accessor, WHEEL_PROJECT)) == [project])):
                positions.append(i)
    require(len(positions) == 1, 'missing unique wheel projection in managed replay')
    emitted = instructions[positions[0] + 1:]
    for n, desc in [('drawLine', '(FFFF' + PAINT + ')V'), ('drawText', '(' + STRING + 'FF' + PAINT + ')V')]:
        require(('virtual', CANVAS, n, desc) in emitted, 'missing Canvas.' + n + ' after wheel projection')


def check_refresh_draw(classes):
    draw = '(' + CANVAS + ')V'
    def invokes(code, op, target, name, sig):
        return re.search(r'\|[0-9a-f]+: invoke-' + op + r'(?:/range)? [^\n]+, '
                         + re.escape(target + '.' + name + ':' + sig) + r'(?=\s|$)', code)

    require(not method_code(classes.get(REFRESH_VIEWPORT, ''), REFRESH_VIEWPORT, 'draw', draw),
            'obsolete NativeLibraryRefreshViewport.draw(Canvas)')
    for leaf in REFRESH_LEAVES:
        body = classes.get(leaf, '')
        access = re.search(r"name\s*: 'onDraw'\s+type\s*: '" + re.escape(draw)
                           + r"'\s+access\s*: 0x[\da-fA-F]+ \(([^)]*)\)", body)
        flags = set(access[1].split()) if access else set()
        require(flags & {'PROTECTED', 'PUBLIC'} and not flags & {'ABSTRACT', 'NATIVE', 'STATIC'}
                and invokes(method_code(body, leaf, 'onDraw', draw), 'virtual', REFRESH_SURFACE, 'paintLeaf', PAINT_LEAF),
                f'missing mounted indicator paint in {leaf}.onDraw')
    code = method_code(classes.get(REFRESH_SURFACE, ''), REFRESH_SURFACE, 'paintLeaf', PAINT_LEAF)
    sample = invokes(code, 'static', REFRESH_SURFACE, 'sample', REFRESH_RENDERER[REFRESH_SURFACE]['sample'])
    require(sample and invokes(code[sample.end():], 'static', REFRESH, 'draw', REFRESH_DRAW),
            'missing ordered renderer sample and LibraryRefreshJni.draw in mounted leaf')


def check_brand_bindings(source, rules):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    found = dict(re.findall(r'FIELD\(\w+,\s*self,\s*"([^"]+)",\s*"([^"]+)"\)', source))
    require(found == BRAND_FIELDS, 'wrong AboutBrandJni native field lookups')
    rules = re.sub(r'#[^\n]*', '', rules)
    blocks = re.findall(r'-keepclassmembers\s+class\s+app\.smallthingz\.nativecomponents\.reverb\.AboutBrandJni\s*\{([^}]+)\}', rules)
    members = {' '.join(member.split()) for block in blocks for member in block.split(';')}
    for name, sig in BRAND_FIELDS.items():
        typename = 'int' if sig == 'I' else sig[1:-1].replace('/', '.')
        require(typename + ' ' + name in members, f'missing AboutBrandJni keep rule for {name}')
    require('public static native android.graphics.Bitmap rasterize(int,int,float,int,int)' in members,
            'missing AboutBrandJni keep rule for rasterize')


def check_projection_lookups(root):
    source = (root / SUPPLIER_ROOT / 'cpp/home_projection.cpp').read_text()
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    found = {}
    for part in re.split(r'\bCLASS\(', source)[1:]:
        owner = re.match(r'PKG\s*"([^"]+)"\)', part)
        if owner:
            fields = dict(re.findall(r'FIELD\(\w+,\s*"([^"]+)",\s*"([^"]+)"\)', part))
            methods = dict(re.findall(r'METHOD\(\w+,\s*"([^"]+)",\s*"([^"]+)"\)', part))
            found[SUPPLIER + owner[1] + ';'] = fields, methods
    targets = {GLYPH: {'drawLayers': '(' + CANVAS + ')V'}, PROJECTION: {}, READOUT: {'<init>': '(' + VIEW + ')V'}}
    require(found == {o: (fields, targets[o]) for o, fields in PROJECTION_FIELDS.items()},
            'wrong projection supplier JNI lookups')
    rules = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
    rules = re.sub(r'#[^\n]*', '', rules)
    for owner in targets:
        require(re.search(r'^\s*-keep\s+class\s+' + re.escape(owner[1:-1].replace('/', '.')) +
                          r'\s*\{\s*\*;\s*\}', rules, re.M), f'unkept projection JNI target {owner}')


def check_projection(classes, external):
    for owner in PROJECTION_EXPORTS:
        body = classes.get(owner, '')
        flags = re.search(r"^  Access flags\s*:\s*0x[0-9a-fA-F]+ \(([^)]*)\)", body, re.M)
        require(flags and 'FINAL' in flags[1].split() and
                (set(flags[1].split()) & {'PUBLIC','PRIVATE','PROTECTED'}) == (set() if owner == IDS else {'PUBLIC'}),
                f'wrong projection owner access {owner}')
        require(not method_code(body, owner, '<clinit>', '()V') and
                not re.search(r"name\s*: '<clinit>'", body), f'unexpected projection class initializer {owner}')
    for (owner, method, sig), calls in PROJECTION_CALLS.items():
        code = method_code(classes[owner], owner, method, sig)
        cursor = 0
        for opcode, target, name, desc in calls:
            hit = re.search(r'\|[0-9a-f]+: invoke-' + opcode + r'(?:/range)? [^\n]+, ' +
                            re.escape(target + '.' + name + ':' + desc) + r'(?=\s|$)', code[cursor:])
            require(hit, f'missing projection binding {owner}.{method} -> {target}.{name}')
            cursor += hit.end()
    for owner, fields in PROJECTION_FIELDS.items():
        body = classes.get(owner, '')
        section = re.search(r'^  Instance fields\s*-\s*\n(.*?)(?=^  \S|\Z)', body, re.M | re.S)
        for name, sig in fields.items():
            require(section and re.search(r"name\s*: '" + name + r"'\s+type\s*: '" + re.escape(sig) + "'", section[1]),
                    f'missing projection field {owner}.{name}:{sig}')
    require(method_code(classes[READOUT], READOUT, '<init>', '(' + VIEW + ')V'), 'missing projection readout constructor')
    require(external == {(PROJECTION, '<init>'), (PROJECTION, 'bind'), (PROJECTION, 'pose'), (PROJECTION, 'unbind'),
                         (GLYPH, '<init>')}, 'missing projection app caller')


def check_dex(blocks, contract='current'):
    exported, managed = contract_tables(contract)
    classes = {}
    window_calls = set()
    plate_curve_calls = set()
    catalog_calls = set()
    blob_calls = set()
    switch_calls = set()
    footer_calls = set()
    pcm_caller = False
    control_calls = set()
    projection_calls = set()
    control_owners = CALL_OWNERS if contract == 'current' else (FINE_SEEK, *CONTROL_SOURCES)
    retired = {owner: EXPORTED[owner] for owner in (FINE_SEEK, *CONTROL_SOURCES)}
    retired[LEGACY_RANGE_SLOTS] = {'mount'}
    retired[SUPPLIER + 'RoutePolicy;'] = {'apply'}
    checked_owners = (SUPPLIER_OWNERS - {RENDERER} | retired.keys() | {BLOB, MATERIAL, SWITCH, SETTINGS_DIAL, SETTINGS_APPEARANCE, RENAME_FIELD, OLD_ICONS, SETTINGS_STORAGE, *LEGACY_CONFIRM, RANGE_VIEW_SLOTS}
                      if contract == 'current' else control_owners)
    control_call = re.compile(r'\|[0-9a-f]+: invoke-([\w-]+)(?:/range)? [^\n]+, ('
                              + '|'.join(map(re.escape, checked_owners)) + r')\.([^:]+):([^\s]+)')
    call = re.compile(r'\|[0-9a-f]+: invoke-([\w-]+)(?:/range)? [^\n]+, ('
                      + '|'.join(map(re.escape, (WINDOW, RENDERER))) + r')\.([^:]+):([^\s]+)')
    for descriptor, body in blocks:
        require(descriptor not in classes, f'duplicate DEX class {descriptor}')
        require(not descriptor.startswith('Lsmallthingz/ui/'), f'obsolete Kotlin UI class {descriptor}')
        if contract == 'current':
            require(descriptor != RENAME_FIELD, f'obsolete app rename field {descriptor}')
            require(descriptor != SETTINGS_APPEARANCE, f'obsolete app settings editor owner {descriptor}')
            require(descriptor != BLOB, 'obsolete app measured blob View')
            require(descriptor not in LEGACY_CONFIRM,
                    f'obsolete app confirmation owner {descriptor}')
            require(descriptor not in (OLD_ICONS, SETTINGS_STORAGE), f'obsolete button owner {descriptor}')
            require(descriptor != SETTINGS_DIAL, f'obsolete app clearance owner {SETTINGS_DIAL}')
            require(descriptor != SWITCH, f'obsolete app switch mark {SWITCH}')
            require(descriptor not in HOST_PROBES and descriptor.replace(SUPPLIER, APP) not in HOST_PROBES, f'host-only class in Android DEX: {descriptor}')
            require(descriptor != APP + 'NativeAnchoredMenuPanel;', 'obsolete app-owned menu panel')
            require(descriptor != MATERIAL, 'obsolete app-owned ReverbMaterialBinding')
            require(descriptor != APP + 'NativeLibraryAttachPlayback;', 'obsolete app-owned Library attachment grant')
            if descriptor == LEGACY_RANGE_SLOTS:
                require(not re.search(r"name\s*: 'mount'\s+type\s*: '\(", body),
                        'obsolete NativeLibraryRangeSlots.mount definition')
            if descriptor in (FINE_SEEK, MIGRATED[FINE_SEEK]):
                probe = re.search(r"name\s*: '(geometry|sampleHorizontal)'", body)
                require(not probe, f'host-only probe in Android DEX: {probe[1] if probe else ""}')
        if contract == 'current' and (descriptor in MIGRATED or descriptor.startswith(SUPPLIER) and descriptor not in SUPPLIER_OWNERS):
            stale = re.search(r"name\s*: '([^']+)'\s+type\s*: '[^']+'\s+access\s*: 0x[\da-fA-F]+ \([^)]*\bNATIVE\b", body)
            require(not stale, f'obsolete native DEX provider {descriptor}.{stale[1] if stale else ""}')
        wheel_method = contract == 'current' and WHEEL_DRAW in body
        classes[descriptor] = body if descriptor in DEX_OWNERS or descriptor == VIS_SERVICE or wheel_method else ''
        for opcode, owner, name, sig in call.findall(body):
            if contract != 'current' and owner != WINDOW:
                continue
            if contract == 'current':
                require(name not in ('nativeOpen', 'openWithTypography', 'openWithSwitchBinding'), f'incompatible obsolete {name} invocation in {descriptor}')
            if contract == 'current' and name in CURRENT_METHODS:
                require(owner == RENDERER and opcode == 'static' and sig == CURRENT_METHODS[name],
                        f'incompatible {name} invocation in {descriptor}: {opcode} {sig}')
            window_calls.add((owner, name, sig))
        for opcode, owner, name, sig in control_call.findall(body):
            if contract == 'current' and owner == GLYPH and name == '<init>' and descriptor != owner:
                require(sig == GLYPH_CTOR and opcode == 'direct', 'wrong button glyph constructor')
                projection_calls.add((owner, name))
            if contract == 'current' and descriptor.startswith(APP) and owner == PROJECTION:
                target = WINDOW
                if name in ('<init>', 'bind', 'pose', 'unbind'):
                    expected = {'<init>': GLYPH_CTOR if owner == GLYPH else '()V',
                                'bind': '(Landroid/view/ViewGroup;' + STRING + 'FF)V', 'pose': '(ZFF)V', 'unbind': '()V'}
                    require((descriptor == target or (name == 'pose' and descriptor == WINDOW[:-1] + '$bufferPose$1;')) and
                            sig == expected[name] and opcode == ('direct' if name == '<init>' else 'virtual'),
                            f'wrong projection app caller {descriptor} -> {owner}.{name}')
                    projection_calls.add((owner, name))
            if contract == 'current':
                require(owner != RENAME_FIELD, f'obsolete app rename invocation {owner}.{name}')
                require(owner != SETTINGS_APPEARANCE, f'obsolete app settings editor invocation {owner}.{name}')
                require(owner != BLOB, f'obsolete app measured blob invocation {owner}.{name}')
                require(owner not in LEGACY_CONFIRM, f'obsolete app confirmation invocation {owner}.{name}')
                require((owner, name) != (MIGRATED[ABOUT], 'createConfirmationDialog'),
                        'obsolete createConfirmationDialog invocation')
                require(owner not in (OLD_ICONS, SETTINGS_STORAGE), f'obsolete button invocation {owner}.{name}')
                require(owner != SETTINGS_DIAL, f'obsolete app clearance invocation {owner}.{name}')
                require(owner != SWITCH, f'obsolete app switch invocation of {owner}.{name} in {descriptor}')
                require(owner != MATERIAL, f'obsolete material invocation of {owner}.{name} in {descriptor}')
            if contract == 'current' and owner in retired:
                require(name not in retired[owner], f'obsolete control invocation of {owner}.{name} in {descriptor}')
                continue
            if contract == 'current' and owner == RANGE_VIEW_SLOTS:
                if name == 'mount':
                    require(opcode == 'static' and sig == managed[owner][name],
                            f'incompatible RangeViewSlots.mount invocation in {descriptor}')
                continue
            if contract == 'current' and owner == HOME_RANGE:
                require(name == '<init>' or name in exported[owner],
                        f'unexpected HomeRangeMath invocation of {name} in {descriptor}')
            if contract == 'current' and owner == ROUTE_STACK:
                require(name != 'apply', 'obsolete NativeRouteStack.apply invocation')
            if contract == 'current' and name in exported[owner]:
                if owner == MIGRATED[BLOB] and descriptor != owner:
                    blob_calls.add(name)  # Caller may be renamed/inlined.
                if owner == MIGRATED[ABOUT] and name in ('addAction', 'layoutActions'):
                    footer_calls.add(name)
                if owner == MIGRATED[SWITCH] and name in ('advance', 'bindActive'):
                    switch_calls.add(name)  # Caller may be renamed/inlined by R8.
                if owner == LIBRARY_WINDOW and descriptor != owner:
                    catalog_calls.add(name)
                if owner == SUPPLIER + 'ExportPcmTile;' and descriptor == APP + 'PcmNormalizer;':
                    pcm_caller = True
                if (owner, name) in PRIVATE_NATIVES:
                    require(descriptor == owner, f'private native binding invoked by external caller: {owner}.{name}')
                if owner in (BRAND_PLATE, SETTINGS_CURVE):
                    plate_curve_calls.add((owner, name))
                expected_opcode = ('static' if supplier_static(owner, name) else
                                   'direct' if (owner, name) in PRIVATE_NATIVES else 'virtual')
                require(opcode == expected_opcode and sig == exported[owner][name],
                        f'incompatible control invocation of {owner}.{name} in {descriptor}: {opcode} {sig}')
            if owner in control_owners and opcode == ('static' if contract == 'current' else 'virtual'):
                control_calls.add((owner, name, sig))
    require(any(owner == WINDOW and name == '<init>' for owner, name, _ in window_calls), 'missing invocation of native window constructor')
    if contract == 'current':
        require(blob_calls == {'shape', 'baseRadius'}, 'missing measured blob JNI invocation')
        require(footer_calls == {'addAction', 'layoutActions'}, 'missing confirmation footer invocation')
        require(switch_calls == {'advance', 'bindActive'}, 'missing switch motion invocation')
        require(catalog_calls == CURRENT_EXPORTS[LIBRARY_WINDOW].keys(), 'unused Library window JNI method')
    window_bridge = RENDERER if contract == 'current' else WINDOW
    for name, signature in exported[window_bridge].items():
        require((window_bridge, name, signature) in window_calls, f'missing invocation of {window_bridge}.{name}')
    require(APP + 'MainActivity;' in classes, 'missing MainActivity DEX definition')
    registered = {owner: {name: sig} for owner, (_, name, sig) in BRIDGES.items()}
    if contract == 'current':
        registered[ROW_PORT] = {'deliver': ROW_DELIVER}
        require(APP + 'NativeLibraryRecordingRows;' not in classes, 'obsolete managed recording row binder')
    for table, native in ((exported, True), (managed, False), (registered, True)):
        for owner, methods in table.items():
            require(owner in classes, f'missing DEX definition {owner}')
            for name, sig in methods.items():
                match = re.search(r"name\s*: '" + re.escape(name) + r"'\s+type\s*: '" + re.escape(sig)
                                  + r"'\s+access\s*: 0x[0-9a-fA-F]+ \(([^)]*)\)", classes[owner])
                flags = match[1].split() if match else ()
                if owner == WINDOW and name == 'incidentDetailHeights':
                    require('PRIVATE' in flags, f'{owner} missing private instance {name}{sig}')
                if owner in CONTROL_SOURCES:
                    require('PUBLIC' in flags, f'{owner} missing virtual method {name}{sig}')
                if owner == ANCHORED_MENU:
                    require('PRIVATE' in flags and 'FINAL' in flags,
                            f'{owner} missing private final instance native {name}{sig}')
                if owner in SUPPLIER_OWNERS:
                    access = 'PRIVATE' if (owner, name) in PRIVATE_NATIVES else 'PUBLIC'
                    require(set(flags) & {'PUBLIC', 'PRIVATE', 'PROTECTED'} == {access},
                            f'{owner} missing {access.lower()} native {name}{sig}')
                static = supplier_static(owner, name) or (owner in STATIC_OWNERS and name != '<init>') or (owner == LISTENER and name == 'applyRadioState')
                require(match and ('STATIC' in flags) == static and ('NATIVE' in flags) == native
                        and ('ABSTRACT' in flags) == (owner == BINDER)
                        and (owner not in (BINDER, RANGE_VIEW_SLOTS, SUPPLIER_RENAME, TEXT_PORT, SWITCH_PORT, CLEARANCE_PORT, BUTTON_PORT) or 'PUBLIC' in flags), f'{owner} missing or incompatible method {name}{sig}')

    if contract == 'current':
        delivery = re.compile(r'\|[0-9a-f]+: invoke-virtual(?:/range)? [^\n]+, ' +
                              re.escape(ROW_PORT + '.deliver:' + ROW_DELIVER) + r'(?=\s|$)')
        for name, sig in ROW_OS.items():
            code = method_code(classes[ROW_SAMPLER], ROW_SAMPLER, name, sig)
            require(code and len(delivery.findall(code)) == (0 if name == 'onTouch' else 1),
                    f'wrong recording-row terminal delivery in {name}')
        for wrapper, descriptor in (('arm', '(' + VIEW + 'Ljava/lang/Runnable;)V'), ('retire', '()V')):
            body = method_code(classes[LIBRARY_ATTACH], LIBRARY_ATTACH, wrapper, descriptor)
            require(('direct', LIBRARY_ATTACH, 'transition', exported[LIBRARY_ATTACH]['transition'])
                    in control_call.findall(body), f'missing LibraryAttachPlayback.transition in {wrapper}')
        for owner in (BRAND_PLATE, SETTINGS_CURVE):
            for name in exported[owner]:
                if (owner, name) != (BRAND_PLATE, 'rasterize'):  # Called internally by the native compositor.
                    require((owner, name) in plate_curve_calls, f'missing invocation of {owner}.{name}')
        fields = classes[BRAND_PLATE].partition('Instance fields')[2].partition('Direct methods')[0]
        for name, sig in BRAND_FIELDS.items():
            require(re.search(r"name\s*: '" + name + r"'\s+type\s*: '" + re.escape(sig) + "'", fields),
                    f'missing AboutBrandJni instance field {name}:{sig}')
        check_projection(classes, projection_calls)
        initializer = method_code(classes[HOME_RANGE], HOME_RANGE, '<clinit>', '()V')
        require(re.search(r'\|[0-9a-f]+: invoke-static(?:/range)? \{\}, '
                          + re.escape(SUPPLIER + 'ReverbNativeLibraries;.loadCore:()V') + r'(?=\s|$)', initializer),
                'missing ReverbNativeLibraries.loadCore in HomeRangeMath initializer')
        require(WINDOW_PORT in classes, 'missing configured window aggregate')
        fields = classes[WINDOW_PORT].partition('Instance fields')[2].partition('Direct methods')[0]
        for name, sig in WINDOW_PORT_FIELDS.items():
            match = re.search(r"name\s*: '" + name + r"'\s+type\s*: '" + re.escape(sig)
                              + r"'\s+access\s*: 0x[0-9a-fA-F]+ \(([^)\n]*)\)", fields)
            flags = match[1].split() if match else ()
            require('FINAL' in flags and 'STATIC' not in flags,
                    f'missing immutable window field {name}:{sig}')
        callback = method_code(classes[TEXT_PORT], TEXT_PORT, 'measureTimestamp', managed[TEXT_PORT]['measureTimestamp'])
        require(('static', TIMESTAMP, 'measure', exported[TIMESTAMP]['measure']) in control_call.findall(callback),
                'missing PlayerTimestampMeasure.measure call in measureTimestamp')
        resolve = ('static', MIGRATED[TYPOGRAPHY], 'resolve', exported[MIGRATED[TYPOGRAPHY]]['resolve'])
        require(resolve in control_call.findall(classes[TEXT_PORT]), 'missing TextViewTypography.resolve invocation')
        check_wheel_draw(classes)
        check_refresh_draw(classes)
        route = classes[ROUTE_STACK]
        require(re.search(r"name\s*: '<init>'\s+type\s*: '\(\)V'\s+access\s*: 0x[0-9a-fA-F]+ \([^)]*\bPRIVATE\b", route),
                'missing private entry route constructor')
        ctor = method_code(route, ROUTE_STACK, '<init>', '(ZLjava/util/List;)V')
        require(any(op == 'direct' and target == ROUTE_STACK and name == 'restore' and sig == exported[ROUTE_STACK][name]
                    for op, target, name, sig in control_call.findall(ctor)), 'missing private route restore invocation in constructor')
        for name, sig in ROUTE_FIELDS.items():
            static = name == 'NAMES'
            section = re.search(r'^  ' + ('Static' if static else 'Instance') + r' fields\s*-\s*\n(.*?)(?=^  \S|\Z)', route, re.M | re.S)
            header = (r"name\s*: '" + name + r"'\s+type\s*: '" + re.escape(sig)
                      + r"'\s+access\s*: 0x[\da-fA-F]+ \(([^)]*)\)")
            flags = re.findall(header, section[1]) if section else []
            expected = {'PRIVATE', 'STATIC', 'FINAL'} if static else {'PRIVATE'}
            require(len(flags) == 1 and set(flags[0].split()) == expected, f'wrong JNI route field {name}:{sig}')
    if contract == 'current':
        require(pcm_caller, 'missing PcmNormalizer native tile invocation')
        require(APP + 'ReferenceVisualizationAnalyzer;' not in classes, 'test-only visualization oracle in production')
        check_visualization(classes)
    for owner in control_owners:
        for name, sig in exported.get(owner, {}).items():
            require((owner, name, sig) in control_calls, f'missing control invocation of {owner}.{name}{sig}')

    # ART resolves a short exported JNI name before the overload-qualified name.
    # A second native declaration with that name could call the same C function
    # with an incompatible argument list even when the expected method survives.
    native_header = re.compile(r"name\s*: '([^']+)'\s+type\s*: '[^']+'\s+"
                               r"access\s*: 0x[0-9a-fA-F]+ \(([^)]*)\)")
    for owner, methods in exported.items():
        counts = Counter(name for name, flags in native_header.findall(classes[owner]) if 'NATIVE' in flags.split())
        for name in methods:
            require(counts[name] == 1, f'ambiguous JNI export for {owner}.{name}')
        if owner in CONTROL_SOURCES or owner in SUPPLIER_OWNERS:
            require(counts.keys() == methods.keys(), f'unexpected native methods on {owner}: {counts.keys() - methods.keys()}')
    if contract != 'current':
        require(re.search(r"Superclass\s*: '" + re.escape(DIALOG) + "'", classes[CONFIRM_DIALOG]),
                'confirmation cancel override must extend ComponentDialog')
    about_click_owner = ABOUT_MOUNT if contract == 'current' else ABOUT
    require(re.search(r"^    #\d+\s*: '" + re.escape(CLICK) + "'$", classes[about_click_owner], re.M),
            'About dialog repository callback missing OnClickListener')
    for descriptor, (interface, name, signature) in BRIDGES.items():
        body = classes[descriptor]
        require(re.search(r"^    #\d+\s*: '" + re.escape(interface) + "'$", body, re.M),
                f'{descriptor} missing interface {interface}')
        # Check the registered native call inside the framework callback.
        callback = name.removesuffix('WithToken')
        code = method_code(body, descriptor, callback, managed[descriptor][callback])
        target = f'{descriptor}.{name}:{signature}'
        require(re.search(r'\|[0-9a-f]+: invoke-[^\n]+, ' + re.escape(target), code),
                f'{descriptor} missing invocation of {name} in {callback}')

    if SURFACE in exported:
        # The pinned initializer loads the aggregate first and probes colorNative.
        # A library name in the string pool or the inspection fallback alone is insufficient.
        code = method_code(classes[SURFACE], SURFACE, '<clinit>', '()V')
        load = re.search(r'\|[0-9a-f]+: const-string(?:/jumbo)? (v\d+), "smallthingz_ui_jni"[^\n]*\n'
                         r'[^\n]*\|[0-9a-f]+: invoke-static(?:/range)? \{\1(?: \.\. \1)?\}, '
                         r'Ljava/lang/System;\.loadLibrary:\(Ljava/lang/String;\)V', code)
        require(load and re.search(r'\|[0-9a-f]+: invoke-static[^\n]+, ' + re.escape(SURFACE + '.colorNative:(ZI)I'),
                                   code[load.end():]), 'missing pinned NativeSurfaceMaterial load and color probe')


def library_owners(library, contract):
    exported, _ = contract_tables(contract)
    moves = FILE_EXPORTS.keys() if contract == 'current' else {MOVE}
    if library == RENDERER_LIB:
        return exported.keys() - moves - {SURFACE}
    if library == MOVE_LIB:
        return moves
    require(library == SURFACE_LIB and SURFACE in exported, f'unexpected JNI library {library}')
    return {SURFACE}


def check_elf_header(data, abi, library):
    elf_class, machine = ABIS[abi]
    require(data[:6] == b'\x7fELF' + bytes((elf_class, 1)) and data[16:20] ==
            b'\x03\x00' + machine.to_bytes(2, 'little'), f'{abi}/{library}: wrong ELF type or ABI')


def check_library(path, abi, ui=None, contract='current', *, report=None):
    data = path.read_bytes()
    check_elf_header(data, abi, path.name)
    symbols = report if report is not None else run('readelf', '--wide', '--dyn-syms', path)
    defined = set(re.findall(r'\bFUNC\s+GLOBAL\s+DEFAULT\s+\d+\s+(\w+)$', symbols, re.M))
    exported, _ = contract_tables(contract)
    # Older callers passed the renderer/file-move selector. APK inspection
    # selects by the actual filename, including the independent material shim.
    library = path.name if ui is None else (RENDERER_LIB if ui else MOVE_LIB)
    owners = library_owners(library, contract)
    for owner in sorted(owners):
        methods = exported[owner]
        for name in methods:
            symbol = 'Java_' + owner[1:-1].replace('/', '_') + '_' + name
            require(symbol in defined, f'{abi}: missing JNI export {symbol}')
    if contract == 'current' and library == MOVE_LIB:
        projection_literals = {'drawLayers', '(' + CANVAS + ')V', '<init>', '(' + VIEW + ')V'}
        for owner, fields in PROJECTION_FIELDS.items():
            projection_literals.update((owner[1:-1], *fields, *fields.values()))
        for literal in projection_literals:
            require(literal.encode() + b'\0' in data, f'{abi}: missing projection JNI lookup {literal}')
        for literal in ROUTE_FIELDS.keys() | set(ROUTE_FIELDS.values()):
            require(literal.encode() + b'\0' in data, f'{abi}: missing route field lookup {literal}')
        for literal in (BINDER[1:-1], 'bind', CURRENT_MANAGED[BINDER]['bind'], 'java/lang/Integer', 'valueOf', '(I)' + INTEGER):
            require(literal.encode() + b'\0' in data, f'{abi}: missing core JNI lookup data {literal}')
    if library == SURFACE_LIB:
        required = {'Java_org_smallthingz_ui_NativeSurfaceMaterial_' + name for name in exported[SURFACE]}
        extra = {symbol for symbol in defined if symbol.startswith('Java_')} - required
        require(not extra, f'{abi}: unexpected material JNI exports {sorted(extra)}')
    if library == RENDERER_LIB:
        if contract == 'current':
            require(RENAME_FIELD[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app rename field lookup')
            require(SETTINGS_APPEARANCE[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app settings editor lookup')
            require(SETTINGS_DIAL[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app clearance renderer lookup')
            require(CONFIRM_DIALOG[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app confirmation renderer lookup')
            require(MATERIAL[1:-1].encode() + b'\0' not in data,
                    f'{abi}: obsolete ReverbMaterialBinding renderer lookup')
            require(SWITCH[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app switch renderer lookup')
            for obsolete in (OLD_ICONS, SETTINGS_STORAGE):
                require(obsolete[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete button lookup {obsolete}')
            require(TYPOGRAPHY[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app typography renderer lookup')
            require(LEGACY_RANGE_SLOTS[1:-1].encode() + b'\0' not in data,
                    f'{abi}: obsolete NativeLibraryRangeSlots renderer lookup')
        for literal in sorted(lookup_literals(contract)):
            require(literal.encode() + b'\0' in data, f'{abi}: missing JNI lookup data {literal}')


def check_surface_linkage(abi, reports, contract='current'):
    """Inspect the dynamic linker namespace across every packaged library for one ABI."""
    providers = {'Java_' + owner[1:-1].replace('/', '_') + '_' + method:
                 MOVE_LIB if owner in FILE_EXPORTS else RENDERER_LIB
                 for owner in SUPPLIER_OWNERS for method in CURRENT_EXPORTS[owner]}
    functions = SURFACE_C_API
    jni = {SURFACE_JNI_PREFIX + name for name in EXPORTED[SURFACE]}
    # readelf --wide --dyn-syms: index, value, size, type, binding, visibility, section, name.
    row = re.compile(r'^[ \t]*\d+:[ \t]+\S+[ \t]+\S+[ \t]+(\S+)[ \t]+(\S+)[ \t]+(\S+)[ \t]+(\S+)[ \t]+(\S+)', re.M)
    seen_providers = set()
    edges = {}
    aliases = {lib: lib for lib in reports}
    for lib, report in reports.items():
        origin = f'{abi}/{lib}'
        require("Symbol table '.dynsym'" in report and 'Dynamic section at offset' in report,
                f'{origin}: missing dynamic symbol table or dynamic section')
        soname = re.search(r'\(SONAME\)[^\n]*\[([^\]]+)\]', report)
        if soname:
            name = soname[1]
            require(aliases.setdefault(name, lib) == lib, f'{origin}: conflicting SONAME {name}')
        edges[lib] = set(re.findall(r'\(NEEDED\)[^\n]*\[([^\]]+)\]', report))
        exports = set()
        imports = set()
        for kind, binding, visibility, section, symbol in row.findall(report):
            # Count version aliases as potential competing definitions. The new
            # anonymous export script supplies the three unversioned functions.
            base = symbol.partition('@')[0]
            if contract == 'current':
                require(not HOST_PROBE_EXPORT.fullmatch(base), f'{origin}: host-only JNI symbol {symbol}')
                if section != 'UND':
                    require(not base.startswith('Java_app_smallthingz_reverb_'), f'{origin}: obsolete JNI provider {symbol}')
                    if base.startswith('Java_app_smallthingz_nativecomponents_reverb_'):
                        require(symbol in providers and providers[symbol] == lib and kind == 'FUNC'
                                and binding == 'GLOBAL' and visibility == 'DEFAULT' and section.isdecimal(),
                                f'{origin}: unexpected JNI definition {symbol}')
                        require(symbol not in seen_providers, f'{origin}: duplicate definition {symbol}')
                        seen_providers.add(symbol)
            if not (base.startswith('stui_') or base.startswith(SURFACE_JNI_PREFIX)):
                continue
            if section == 'UND':
                if lib == SURFACE_LIB and base in functions:
                    require(symbol == base and binding == 'GLOBAL' and visibility == 'DEFAULT'
                            and kind in ('FUNC', 'NOTYPE'), f'{origin}: incompatible import {symbol}')
                    imports.add(base)
                continue
            if base in functions or base in jni:
                owner = RENDERER_LIB if base in functions else SURFACE_LIB
                require(lib == owner, f'{origin}: {symbol} must be defined solely in {owner}')
                require(symbol == base and kind == 'FUNC' and binding == 'GLOBAL' and visibility == 'DEFAULT'
                        and section.isdecimal(), f'{origin}: invalid export {symbol}')
                require(base not in exports, f'{origin}: duplicate definition {symbol}')
                exports.add(base)
            elif binding != 'LOCAL' and visibility in ('DEFAULT', 'PROTECTED'):
                raise ValueError(f'{origin}: unexpected export {symbol}')
        if lib == RENDERER_LIB:
            require(exports == functions, f'{origin}: missing material definitions {sorted(functions - exports)}')
        if lib == SURFACE_LIB:
            require(exports == jni, f'{origin}: missing material JNI definitions {sorted(jni - exports)}')
            require(imports == functions, f'{origin}: missing material imports {sorted(functions - imports)}')
    require(RENDERER_LIB in edges[SURFACE_LIB], f'{abi}/{SURFACE_LIB}: missing DT_NEEDED {RENDERER_LIB}')
    # A packaged helper can introduce the reverse dependency indirectly.
    pending = [RENDERER_LIB]
    seen = set()
    while pending:
        lib = pending.pop()
        if lib in seen:
            continue
        require(lib != SURFACE_LIB, f'{abi}: renderer-to-shim dependency cycle')
        seen.add(lib)
        for dependency in edges[lib]:
            name = dependency.rsplit('/', 1)[-1]
            if name in aliases:
                pending.append(aliases[name])


def check_reference(path, reference_libs, abi):
    # Use the trusted stripped link output supplied by the build owner. A stub
    # can reproduce an ELF's exports and JNI strings without mounting any Views.
    reference = reference_libs / abi / path.name
    require(reference.is_file(), f'missing reference library {reference}')
    require(path.read_bytes() == reference.read_bytes(),
            f'{abi}/{path.name} differs from the trusted native build')


def check_apk_variant(xml, variant):
    require(variant in ('debug', 'release'), 'ordinary APK gate requires explicit --variant debug or release')
    application = ET.fromstring(xml).find('application')
    debuggable = application.get(ANDROID + 'debuggable', 'false') == 'true'
    require(debuggable == (variant == 'debug'), f'APK debuggable flag does not match {variant}')


@contextmanager
def apk_input(archive, name, scratch, *, fingerprint=False):
    # Only one uncompressed tool input is needed at a time, even for a universal APK.
    path = Path(scratch) / Path(name).name
    digest = hashlib.sha256() if fingerprint else None
    dest = path.open('xb')
    try:
        with dest, archive.open(name) as src:
            while block := src.read(256 * 1024):
                dest.write(block)
                if digest is not None:
                    digest.update(block)
        yield path, digest.hexdigest() if digest is not None else None
    finally:
        path.unlink(missing_ok=True)


def check_apk(apk, analyzer, dexdump, reference_libs=None, contract='current', *, variant=None):
    with ZipFile(apk) as archive, tempfile.TemporaryDirectory() as scratch:
        names = archive.namelist()
        require(all(count == 1 for count in Counter(names).values()), 'duplicate APK entries')
        xml = run(analyzer, 'manifest', 'print', apk)
        check_manifest(xml)
        if contract == 'current':
            check_apk_variant(xml, variant)
        libraries = {name for name in names if re.fullmatch(r'lib/[^/]+/[^/]+\.so', name)}
        require({name.split('/')[1] for name in libraries} == set(ABIS), 'unexpected or missing APK ABIs')
        required = [RENDERER_LIB, MOVE_LIB]
        if contract != CAPTURE:
            required.append(SURFACE_LIB)
        for abi in ABIS:
            for library in required:
                require(f'lib/{abi}/{library}' in libraries, f'missing lib/{abi}/{library}')
        paired = contract in LINKED_CONTRACTS
        named_capture = paired and contract != 'current'
        fingerprints = {}
        if paired:
            require(reference_libs is not None, 'paired successor requires --reference-libs for every packaged library')
            require(all(not name.endswith('.so') or name in libraries for name in names),
                    'shared library outside an ABI directory cannot be paired')
        reports = {}
        for abi in ABIS:
            reports[abi] = {}
            prefix = f'lib/{abi}/'
            selected = sorted(name[len(prefix):] for name in libraries if name.startswith(prefix)) if paired else required
            for library in selected:
                with apk_input(archive, prefix + library, scratch, fingerprint=named_capture) as (path, sha):
                    if reference_libs is not None:
                        check_reference(path, reference_libs, abi)
                    if named_capture:
                        fingerprints.setdefault(abi, {})[library] = sha
                    report = None
                    if paired:
                        report = run('readelf', '--wide', '--dynamic', '--dyn-syms', path)
                        reports[abi][library] = report
                    if library in required:
                        check_library(path, abi, contract=contract, report=report)
                    else:
                        with path.open('rb') as stream:
                            check_elf_header(stream.read(20), abi, library)
        if paired:
            for abi, report in reports.items():
                check_surface_linkage(abi, report, contract)
        dexes = [n for n in names if re.fullmatch(r'classes(?:[2-9]|[1-9]\d+)?\.dex', n)]
        require('classes.dex' in dexes, 'missing primary DEX')

        def dumps():
            for name in dexes:
                with apk_input(archive, name, scratch) as (path, _):
                    with tempfile.TemporaryFile() as errors:
                        with subprocess.Popen([dexdump, '-d', '-n', path], stdout=subprocess.PIPE,
                                              stderr=errors, text=True, errors='replace') as process:
                            try:
                                yield from class_blocks(process.stdout)
                            finally:
                                process.stdout.close()
                            status = process.wait()
                        errors.seek(0)
                        require(status == 0, f'{name}: {errors.read().decode(errors="replace").strip()}')
        check_dex(dumps(), contract)
        if named_capture:
            sha, tree = CAPTURE_IDENTITIES[contract]
            for abi, libraries in fingerprints.items():
                print(json.dumps(dict(contract=sha, tree=tree,
                                      abi=abi, matched_stripped_sha256=libraries), sort_keys=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', nargs='?', type=Path)
    parser.add_argument('--source-only', action='store_true')
    parser.add_argument('--receipts', type=Path, help='qualification runner compiler and dependency receipt directory')
    parser.add_argument('--variant', choices=('debug', 'release'))
    parser.add_argument('--jni-contract', choices=(*LINKED_CONTRACTS, STATIC_SHIM_CAPTURE, CAPTURE), default='current',
                        help='exact DEX and ELF lookup contract of the candidate (default: current sources)')
    parser.add_argument('--reference-libs', type=Path, metavar='DIR',
                        help='trusted stripped DIR/<abi>/*.so; required for the paired successor')
    parser.add_argument('--apkanalyzer', default='apkanalyzer')
    parser.add_argument('--dexdump', default='dexdump')
    args = parser.parse_args()
    if args.source_only == bool(args.apk):
        parser.error('provide an APK or --source-only')
    if args.source_only and args.receipts is None:
        parser.error('--source-only needs --receipts from the qualification runner')
    if args.jni_contract == 'current' and args.variant is None:
        parser.error('ordinary gate requires explicit --variant debug or release')
    if args.receipts is not None:
        check_sources(args.receipts, args.variant or 'release', args.jni_contract)
    if args.apk:
        check_apk(args.apk, args.apkanalyzer, args.dexdump, args.reference_libs, args.jni_contract, variant=args.variant)
    print('Native boundary check passed.')


if __name__ == '__main__':
    try:
        main()
    except (KeyError, ValueError, OSError, BadZipFile, ET.ParseError) as error:
        sys.exit(str(error))
