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
SUMMARY_PLANE = SUPPLIER + 'RecordingSummaryPlane;'
TRIM_BUTTONS = SUPPLIER + 'NativeLibraryTrimButtons;'
SELECTOR_SLOTS = SUPPLIER + 'NativeSettingsSelectorSlots;'
OLD_TRIM_BUTTONS = APP + 'nativeui/NativeLibraryTrimButtons;'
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
STATIC_OWNERS = {SETTINGS_DIAL, SELECTOR_SLOTS, SETTINGS_SELECTORS, SETTINGS_STORAGE, SETTINGS_APPEARANCE, RENAME_FIELD, SUPPLIER_RENAME, SUMMARY_PLANE, TRIM_BUTTONS, DURATION_WHEEL, TYPOGRAPHY, MATERIAL, SUPPLIER_MATERIAL, SWITCH, DROPDOWN, SURFACE, LEGACY_RANGE_SLOTS, RANGE_VIEW_SLOTS, APP + 'ReverbToolbarIcons;'}
DEX_OWNERS = {ACTIVITY, *EXPORTED, *MANAGED, *BRIDGES}


# These owners are resolved with FindClass. The window instance itself is
# passed to Rust, and the two generated listeners are loaded by dotted name.
FIND_CLASSES = {SETTINGS_DIAL, SELECTOR_SLOTS, SETTINGS_SELECTORS, SETTINGS_STORAGE, SETTINGS_APPEARANCE, TYPOGRAPHY, RENAME_FIELD, SUPPLIER_RENAME, SUMMARY_PLANE, TRIM_BUTTONS, DIALOG, CONFIRM_DIALOG, MATERIAL, SUPPLIER_MATERIAL, SWITCH, LEGACY_RANGE_SLOTS, RANGE_VIEW_SLOTS,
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
WINDOW_PORT_FIELDS = {'selectorTag': 'I', 'buttons': BUTTON_PORT, 'typography': TEXT_PORT, 'switchBinding': SWITCH_PORT, 'clearance': CLEARANCE_PORT}
OPEN_PORT = '(Ljava/lang/Object;' + FRAME * 3 + 'Ljava/lang/ClassLoader;' + WINDOW_PORT + ')J'
CURRENT_METHODS = {k: v for k, v in WINDOW_METHODS.items() if k not in ('nativeOpen', 'nativePresent')} | {
    'openConfigured': OPEN_PORT, 'presentWithCapture': '(J[BIIFZZFIII[I)[I',
    'refitIncidentDetails': '(JIIFZZFIII[I)[I', 'refitSettingsTiles': '(JIIFZZFIII[I)[I',
    'attachSettingsTileSection': '(JLandroid/widget/FrameLayout;Landroid/widget/FrameLayout;)V',
    'compressionTextSurface': '(J[II)' + SUPPLIER + 'ReverbMaterialBinding$TextSurface;',
    'readRecordingSection': '(J[I[I)Z',
    'recordingSectionPalette': '(J' + FRAME + '[IIJFZII[I)I',
    'recordingSectionRoots': '(J[I)[Landroid/view/View;',
    'attachSettingsRecordingSection': '(J' + FRAME * 3 + ')V'}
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
    elif old == COMPRESSION_SLIDER:
        methods = methods | {'draw': '(J[F)Z', 'colors': '(JIJFFZIIIII[I)I'}
    elif old == RANGE:
        methods = methods | DISPLAY_BINDINGS | {'libraryBody': '(JIIFIII)' + BUFFER, 'prepareBody': '(JII[F)I', 'homeProgress': '(J[FI[FIZ)V', 'homeMotion': '(JFFFF)V'}
    elif old == SWITCH:
        methods = methods | {'sampleColorPair': '(JJD)J', 'sineCoefficient': '(DD)D', 'durationMillis': '(DD)J', 'sampleSpring': '(DDDJ)J',
                             'advance': '([JJF)V', 'bindActive': '([JDIIIZ)V'}
    CURRENT_EXPORTS.setdefault(new, {}).update(methods)
ROUTE_STACK = SUPPLIER + 'NativeRouteStack;'
ENTRY_POLICY = SUPPLIER + 'EntryPolicy;'
ROUTE_FIELDS = {'entries': '[B', 'depth': 'I', 'current': STRING, 'NAMES': '[' + STRING}
REFRESH = SUPPLIER + 'LibraryRefreshJni;'
OLD_REFRESH_VIEWPORT = APP + 'NativeLibraryRefreshViewport;'
REFRESH_VIEWPORT = SUPPLIER + 'NativeLibraryRefreshViewport;'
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
HOME_BODY = SUPPLIER + 'HomeRangeBackBody;'
HOME_BODY_ABI = {'open': '([F[FFFIIFIIIIIZFFF)J', 'paint': '(JF[F)I', 'drop': '(J)V'}
HOME_RANGE = SUPPLIER + 'HomeRangeMath;'
PLAYER_TIME = SUPPLIER + 'PlayerTime;'
TRIM_GEOMETRY = SUPPLIER + 'TrimGeometry;'
TIMESTAMP = SUPPLIER + 'PlayerTimestampMeasure;'
BINDER = TIMESTAMP[:-1] + '$Binder;'
INTEGER = 'Ljava/lang/Integer;'
TIMESTAMP_ARGS = FRAME + STRING + 'IZ'
CURRENT_MANAGED = MANAGED | {
    TEXT_PORT: {'bindRole': '(Landroid/widget/TextView;I)V', 'bindRecordingTitle': '(Landroid/widget/TextView;Z)V', 'bindRecordingWarning': '(Landroid/widget/TextView;ZZ)V', 'measureTimestamp': '(' + TIMESTAMP_ARGS + ')J'},
    BINDER: {'bind': '(Landroid/widget/TextView;)V'},
}
CURRENT_MANAGED[SUPPLIER_MATERIAL] = CURRENT_MANAGED.pop(MATERIAL)
CURRENT_MANAGED.pop(SETTINGS_DIAL)
CURRENT_MANAGED[CLEARANCE_PORT] = {'measureCalibrationRow': f'({FRAME}IIZZ)J'}
CURRENT_MANAGED[SUPPLIER_RENAME] = CURRENT_MANAGED.pop(RENAME_FIELD)
del CURRENT_MANAGED[SETTINGS_SELECTORS]
CURRENT_MANAGED[SELECTOR_SLOTS] = {'measure': f'({FRAME}{STRING}IZI)[I'}
CURRENT_MANAGED[SUMMARY_PLANE] = {'measure': f'({FRAME}I{STRING}IZZ)I',
                                 'place': f'({FRAME}I{STRING}{BUTTON}IIIIIZLandroid/graphics/drawable/Drawable;)V', 'release': f'({FRAME}{BUTTON})V'}
CURRENT_MANAGED[TRIM_BUTTONS] = {'measureParts': f'({FRAME}I)J'}
CURRENT_MANAGED[TEXT_PORT]['measureLibraryDateHeader'] = '(' + TIMESTAMP_ARGS + ')J'
CURRENT_MANAGED[TEXT_PORT]['bindSettingsEditor'] = CURRENT_MANAGED.pop(SETTINGS_APPEARANCE)['bindEditor']
del CURRENT_MANAGED[OLD_ICONS]
CURRENT_MANAGED[BUTTON_PORT] = {'bind': f'({BUTTON}IIZI)V', 'bindStorage': f'({BUTTON}IIZIZIII)V', 'tileCreate': f'({BUTTON}IZZ)I', 'tileRetry': f'({BUTTON}IZZ)J', 'libraryRetry': f'({BUTTON}IZZ)I',
                                'measure': CURRENT_MANAGED.pop(SETTINGS_STORAGE)['measure']}
CURRENT_MANAGED[SWITCH_PORT] = CURRENT_MANAGED.pop(SWITCH)
del CURRENT_MANAGED[TYPOGRAPHY], CURRENT_MANAGED[CONFIRM_DIALOG]
CURRENT_MANAGED[WHEEL_BRIDGE] = {'draw': WHEEL_DRAW}
CURRENT_MANAGED[RANGE_VIEW_SLOTS] = CURRENT_MANAGED.pop(LEGACY_RANGE_SLOTS) | {
    'mountWithTrimInset': f'({FRAME}{STRING}IIIII)V'}
FEEDBACK_TIMEOUT = SUPPLIER + 'FeedbackTimeout;'
HOME_BUFFER = SUPPLIER + 'HomeBufferMotion;'
FEEDBACK_VISIBILITY = SUPPLIER + 'FeedbackVisibilityMotion;'
LIBRARY_ATTACH = SUPPLIER + 'LibraryAttachPlayback;'
LIBRARY_TOOLBAR = SUPPLIER + 'LibraryToolbarMotion;'
BRAND_PLATE = SUPPLIER + 'AboutBrandJni;'
ABOUT_ROUTE = SUPPLIER + 'AboutRoute;'
ABOUT_MOUNT = ABOUT_ROUTE[:-1] + '$Mount;'
ABOUT_ROW = SUPPLIER + 'AboutRepositoryRow;'
ABOUT_CREATE = 'createAboutRepositoryDialog'
ABOUT_CREATE_SIG = '(' + CLICK + CONTEXT + 'IIII' + STRING * 3 + TEXT_PORT + ')' + DIALOG
ABOUT_PALETTE = '(' + VIEW + 'Z)V'
CURRENT_EXPORTS[MIGRATED[ABOUT]][ABOUT_CREATE] = ABOUT_CREATE_SIG
CURRENT_MANAGED[ABOUT_ROW] = {'<init>': '(' + CONTEXT + 'I)V',
                              'bind': '(' + 'Landroid/widget/TextView;' * 2 + TEXT_PORT + CLICK + ')V'}
ROW_RIPPLE = SUPPLIER + 'RecordingRowRipple;'
CURRENT_MANAGED[ROW_RIPPLE] = {'<init>': f'({BUTTON}Landroid/content/res/ColorStateList;)V'}
FIND_CLASSES.add(ROW_RIPPLE)
FIND_CLASSES.add(ABOUT_ROW)  # Historical lookup tables intersect this set with their own managed owners.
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
SILENCE_FFT = 'silencePowersBitReversed'
SILENCE_FFT_SIG = '([D[D[D[DD)V'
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
    LIBRARY_TOOLBAR: {'change': '(Ljava/nio/ByteBuffer;IFZZ)F', 'alignContour128': '([F[FZ)V'},
    SUPPLIER + 'SettingsSavePolicy;': {'validate': '(' + SUPPLIER + 'SettingsSavePolicy$Input;ZZZIJJJ)J'},
    ABOUT_ROUTE: {'bindIds': '()V', 'start': '(Z)V', 'theme': '(Z)V', 'stop': '()V', 'back': '()Z',
                  'closeControl': '()Landroid/view/View;', 'repository': '()V', 'save': '(Landroid/os/Bundle;)V',
                  'restore': '(Landroid/os/Bundle;)V', 'event': '(' + SUPPLIER + 'AboutRoute$Mount;ILandroid/view/View;F)Z'},
    SUPPLIER + 'AboutBackdrop;': {'retain': '([B)[B', 'replay': '([BI)[I'},
    HOME_BUFFER: {'bufferAddress': '(Ljava/nio/ByteBuffer;)J', 'change': '(JIIFJ)J', 'drag': '(JFF)J'},
    FEEDBACK_TIMEOUT: {'recommend': '(Landroid/view/accessibility/AccessibilityManager;IJZZZ)J'},
    HOME_RANGE: {'restoreRememberedRange': '(FJJ)J', 'rangeSnapshotStartSeconds': '(DFF)D', 'rangeSnapshotEndSeconds': '(DFF)D',
                 'durationMaximum': '(DFFZD)D', 'snapshotLength': '(DFF)D', 'homeRangeEndpointsValid': '(DDD)Z',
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
    VIS_FFT: {SILENCE_FFT: SILENCE_FFT_SIG, 'transform256': '([F[F[F[F)V', 'spectrum256': VIS_SPECTRUM},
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
TRIM_METRICS = LIBRARY_WINDOW[:-1] + '$TrimMetrics;'
QUICK_LAYOUT = SUPPLIER + 'ReverbQuickTileLayout;'
QUICK_RECEIVER = QUICK_LAYOUT[:-1] + '$Receiver;'
SELECTION_COLORS = SUPPLIER + 'RecordingSelectionColors;'
CURRENT_EXPORTS[SELECTION_COLORS] = {'sample': '([I)V'}
CURRENT_EXPORTS[QUICK_LAYOUT] = {'measure': '(IFZZ' + QUICK_RECEIVER + '[I)V'}
CURRENT_MANAGED[TRIM_METRICS] = {'metrics': '()[I'}
CURRENT_EXPORTS[LIBRARY_WINDOW] = {
    'open': '()J', 'close': '(J)V', 'retainPage': '(JJII)J', 'releasePage': '(J)V',
    'publish': '(J[B[B[BI)[I', 'request': '(JJII[BI)[I', 'presentWithTrim': '(J[BIIFZZFIIIII' + TRIM_METRICS + ')[I',
    'poll': '(JJIIZ[I)Z', 'inspect': '(JJIII[C[BZ[I)Z', 'completePlacement': '(JJIZ)I',
}
CURRENT_EXPORTS.update(FILE_EXPORTS)
CURRENT_EXPORTS[HOME_BODY] = HOME_BODY_ABI
PRIVATE_NATIVES.update((HOME_BODY, name) for name in HOME_BODY_ABI)
CURRENT_EXPORTS.update(REFRESH_RENDERER)
PRIVATE_NATIVES.update((owner, name) for owner, methods in REFRESH_RENDERER.items() for name in methods)
SUPPLIER_OWNERS = set(MIGRATED.values()) | FILE_EXPORTS.keys() | REFRESH_RENDERER.keys() | {SELECTION_COLORS, QUICK_LAYOUT, DETAIL_REVEAL, LIBRARY_WINDOW, HOME_BODY}
SUPPLIER_STATIC = SUPPLIER_OWNERS - {LIBRARY_ATTACH, REFRESH_SURFACE, FEEDBACK_VISIBILITY, GLYPH, PROJECTION, HOME_BUFFER, ROUTE_STACK, MIGRATED[RANGE], MIGRATED[APP + 'NativeLibraryRaster;']}
DEX_OWNERS.update(CURRENT_EXPORTS)
DEX_OWNERS.update(CURRENT_MANAGED)
DEX_OWNERS.add(WINDOW_PORT)
DEX_OWNERS.update((VIS_ANALYZER, OLD_REFRESH_VIEWPORT, REFRESH_VIEWPORT, *REFRESH_LEAVES, READOUT))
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

del CURRENT_MANAGED[WINDOW]['captureControlInputs']
del CURRENT_MANAGED[WINDOW]['incidentDetailHeights']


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
        for name, sig in {item for port in (TEXT_PORT, SWITCH_PORT, CLEARANCE_PORT, BUTTON_PORT, TRIM_METRICS) for item in CURRENT_MANAGED[port].items()}:
            literals.update((name, sig))  # Virtual lookup on supplied object, no FindClass.
        literals.update(('measure', '(IIIII)J'))  # Virtual lookup on the measured Quick Tile children.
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


def check_current_capture(inputs, root, window):
    owner = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'NativeCaptureControlStyle.kt'
    def compact(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    require({p for p in inputs if p.stem == owner.stem} == {owner} and window in inputs,
            'missing or shadowed selected capture control packet producer')
    port, caller = compact(owner), compact(window)
    require('captureControlInputs' not in caller and 'RendererBridge.nativePresent' not in caller,
            'obsolete window capture callback')
    # Match the trailing argument at balanced call depth, not a nearby borrow on another scene.
    presentations = []
    for match in re.finditer(r'RendererBridge\.presentWithCapture\(', caller):
        start = match.end()
        depth = 1
        for end in range(start, len(caller)):
            depth += (caller[end] == '(') - (caller[end] == ')')
            if depth == 0:
                presentations.append(caller[start:end])
                break
    expected = (('scene,encodePage("library",NativePage("",header))', 'null'),
                ('window,encodePage("library",NativePage("",toolbar))', 'null'),
                ('temporary,bytes', 'captureWords'),
                ('scene,encodePage("onboarding",page)', 'null'),
                ('sceneHandle,bytes', 'captureWords'))
    require(len(presentations) == len(expected) and all(args.startswith(start + ',') and args.endswith(',' + tail)
            for args, (start, tail) in zip(presentations, expected)), 'wrong capture presentation borrowing')
    require('funpresentMeasurementRequest(route:String):IntArray?=when(route){"home"->captureMeasure.borrowForPresent()'
            '"incidents"->incidentDayHeadingFitRequestelse->null}' in caller, 'wrong capture request route')
    require('valpreviewCaptureMeasure=if(route=="home"&&visual.items.any{it.id.startsWith("home.capture.")})NativeCaptureControlMeasure(captureMeasure.style)elsenull' in caller and
            'previewCaptureMeasure.presentMeasuredCapture(content,visual.items,payload,' in caller and
            'present={bytes,words->presentPreview(bytes,words)}' in caller and
            'content.parent===layers&&fields.parent===layers' in caller and
            'captureMeasure.presentMeasuredCapture(sceneContent,placedItems,payload,' in caller and
            'placedItems===items&&handle==sceneHandle' in caller and
            'present={bytes,words->presentScene(bytes,words,sceneHandle,sceneDark)}' in caller and
            caller.count('captureWords:IntArray?=presentMeasurementRequest(route)') == 2 and
            'if(!homeCapture)captureMeasure.clear()' in caller and
            'importapp.smallthingz.nativecomponents.reverb.presentMeasuredCapture' in caller,
            'disconnected measured capture presentation')
    fields = ('preferredWidthDp', 'preferredHeightDp', 'selectorWidthDp', 'selectorHeightDp',
              'selectorSpacingDp', 'segmentWidthDp', 'actionHeightDp', 'actionSpacingDp', 'actionSizeDp')
    require('packageapp.smallthingz.nativecomponents.reverb' in port
            and 'funNativeCaptureControlStyle.writeStyleWords(words:IntArray){' +
            ''.join(f'words[{i}]={name}' for i, name in enumerate(fields)) + '}' in port
            and 'privateconstvalONE_HEIGHT=9privateconstvalLOOP_HEIGHT=10' in port
            and 'privatevalwords=IntArray(11).also{initialStyle.writeStyleWords(it)it[ONE_HEIGHT]=-1it[LOOP_HEIGHT]=-1}' in port
            and 'funupdateStyle(next:NativeCaptureControlStyle){if(next!=style){discardIconReceipt();hintOp=0}next.writeStyleWords(words)style=next}' in port
            and 'internalfunborrowForPresent():IntArray{discardIconReceipt()returnwords}' in port
            and 'valchanged=one.measuredHeight!=words[ONE_HEIGHT]||loop.measuredHeight!=words[LOOP_HEIGHT]'
            'words[ONE_HEIGHT]=one.measuredHeightwords[LOOP_HEIGHT]=loop.measuredHeightreturnchanged' in port
            and 'funclear(){discardIconReceipt()hintOp=0bounds=nullwords[ONE_HEIGHT]=-1words[LOOP_HEIGHT]=-1}' in port,
            'wrong stable capture packet or measured heights')
    require('internalinlinefunNativeCaptureControlMeasure.presentMeasuredCapture(content:FrameLayout,items:List<PhysicalActionItem>' in port and
            'valrequest=borrowForPresent(items)initialRequest=requestvalfirst=present(payload,request)if(!stillCurrent())returnnullaccept(first)' in port and
            'valfit=measureForFinalize(content,items,first){stillCurrent()}if(!stillCurrent())returnnull'
            'if(candidate){if(accessory==null||!accessoryFitReady(request,ticket,fit))returnnull' in port and
            'valadmitted=accessory.admitsTerminal(first)if(!stillCurrent()||first[20]!=ticket||!accessoryFitReady(request,ticket,fit))returnnull'
            'if(admitted){if(!sealAccessoryFit(request,ticket,fit))returnnullvalresult=accessory.refit(first,request)' in port and
            'if(!accessory.acceptsResult(first,result)||!stillCurrent()||!accessoryFitReady(request,ticket,request))returnnull'
            'returnresult}}valresult=if(fit==null)firstelsepresent(null,fit)' in port and
            'if(!stillCurrent())returnnullcommitIconReceipt(request,first,result,fit!=null)returnresult}finally{finishPresent(initialRequest)}' in port and
            'discardIconReceipt()if(borrowed)returnwords' in port and
            'fundiscardIconReceipt(){iconPacket=nullphase=0}' in port and
            'phase=if(changed)4else3' in port and
            'if(!borrowed||request!==scratch||phase!=(if(finalized)4else3))return' in port and
            'for(iin1..10)if(first[i]!=result[i])return}elseif(result!==first||(first[20]and1)==0)returniconPacket=result' in port and
            'if(iconPacket!==geometry||index<0||index!=geometry[6]' in port and
            'iconPacket=nullout.set(iconLeft,iconTop,iconLeft+iconWidth,iconTop+iconHeight)' in port and
            'if(request==null||request!==scratch)returnborrowed=falsephase=0request[12]=0' in port and
            'if(item.kind!="choice"||(choicesandbit)!=0)return0' in port and
            'if(!primary||slot<0||choices!=3)0else1+2*slot+if(secondary)4else0' in port and
            'words.copyInto(s)s[11]=-11s[12]=op' in port and
            'if(ticket==0){if(!measureSelectors(content,stillCurrent))returnnullreturnwords}' in port and
            'primary.measure(widthSpec,atMost(h))' in port and
            'valiconH=minOf((38*density).roundToInt(),h-ph-primaryGap)' in port and
            'secondary?.measure(widthSpec,atMost(rest-secondaryGap))' in port and
            'primary!==leaf("home.primary")||secondary!==leaf("home.secondary")' in port and
            'valchanged=(ticketand1)==0||hintOp!=op' in port and
            's[12]=-ticketreturns' in port, 'disconnected port capture fit')
    require('privatevalcaptureMeasure=NativeCaptureControlMeasure(NativeCaptureControlStyle())' in caller and
            'get()=captureMeasure.styleset(value){checkMain()if(captureMeasure.style!=value){captureMeasure.updateStyle(value)'
            'if(captureMeasure.bounds!=null)render(true)' in caller, 'disconnected capture style')
    rust = root / RENDERER_SRC
    entry, renderer = compact(rust / 'lib.rs'), compact(rust / 'window.rs')
    check_presentation_metrics(entry)
    require('captureControlInputs' not in renderer and "capture_words:Option<(&JIntArray<'_>,usize)>" in renderer and
            'letcapture=ifself.page.route=="home"&&self.page.items.iter().any(|i|i.id.starts_with("home.capture.")){'
            'let(inputs,_)=capture_words.ok_or(WindowError::Invalid("MissingHomecapturemeasurements"))?;'
            'letmutvalues=[0;11];ifletSome((words,_))=home_request{values.copy_from_slice(&words[..11]);}'
            'else{env.get_int_array_region(inputs,0,&mutvalues)?;}'
            'let[w,h,sw,sh,spacing,segment,ah,gap,size,one,two]=values;' in renderer
            and '(one>=0&&two>=0).then_some([one,two])' in renderer, 'wrong guarded capture packet read')

    require('letprior=window.take_home_offer();window.suspend_recordings();' in entry and
            'ifpacket[12]<0&&(!page.is_null()||prior.is_none())' in entry, 'disconnected entry capture fit')
    require('super::home_readout::fit(&self.page,&mutscene.placements,words,metrics,&mutself.home_serial,prior)?' in renderer and
            'self.home_offer.set(home_fit.and_then(|f|f.receipt));' in renderer and
            'super::home_readout::trailer(&mutgeometry,f.ticket)?;' in renderer and
            'letrole=home_fit.as_ref().and_then(|f|' in renderer, 'disconnected renderer capture fit')
    require('letcapture=ifcapture_words.is_null(){None}else{Some((&capture_words,capture_words.len(env)?))};' in entry and
            'ifcapture.is_some_and(|(_,len)|len==packet.len()){capture_words.get_region(env,0,&mutpacket)?;ifpacket[11]==-11' in entry and
            'letmutpacket=[0;23];' in entry and
            'window.revoke_home_offer();' in entry and
            'inspect_err(|_|revoke_failed_probe(handle))?;' in entry, 'disconnected entry capture fit')
    require('ifcapture.is_none()||self.catalog.is_some()' in renderer and
            'fnrevoke_home_offer(&self){ifself.page.route=="home"{self.home_offer.set(None);self.callbacks.actions.borrow_mut().revoke_offer();}}' in renderer and
            'ifstd::ptr::eq(it,&self.page.items[f.primary]){Some(crate::typography::Role::HomeReadoutPrimary)}' in renderer and
            'iff.secondary.is_some_and(|i|std::ptr::eq(it,&self.page.items[i])){Some(crate::typography::Role::HomeReadoutSecondary)}' in renderer and
            'lettimestamp_ink=matchlibrary_label{Some(LibraryLabel::OrdinaryDuration)=>Some(theme.muted),'
            'Some(LibraryLabel::TrimSelected)=>Some(theme.accent),Some(LibraryLabel::TrimOther)=>Some(theme.ink),_=>None,};' in renderer and
            'density,dialog,role,timestamp_ink.or_else(||{rename.map(|_|ifenabled{theme.accent}else{(theme.ink&0x00ff_ffff)|0x6100_0000})}))?;' in renderer, 'disconnected renderer capture fit')
    fit = compact(rust / 'window/home_readout.rs')
    require('("home.select.one"|"home.select.loop","choice")' in fit and
            'ifselectors[k].replace(i).is_some(){returnmiss();}' in fit and
            'id.starts_with("permission.")' in fit and
            'ifchoices!=3||secondary.is_some()!=s.is_some(){returnmiss();}' in fit and
            'style:words[..9].try_into().unwrap()' in fit and
            'r.ticket.checked_neg()==Some(op)&&r.shape==shape' in fit and
            'ifop>0&&*serial>=i32::MAX/2{returnOk(None);}' in fit and
            'words[19..23]!=[-1;4]' in fit and
            'ifop<0&&!apply{returnErr(err());}' in fit and
            'placements[p].1=first;' in fit and
            '(*serial<<1)|i32::from(apply)' in fit and
            'geometry[20]=ticket;' in fit, 'disconnected fit capture fit')


def check_presentation_metrics(entry):
    # entry is comment/whitespace-stripped lib.rs. Bind each argument tuple to its own export.
    present = ('window.present(env,width,height,density,dark,rtl,font_scale,'
               'crate::settings::Geometry{clearance_width_dp,tile_gutter_dp,compression_height_px},')
    for name, arguments in (('RendererBridge_presentWithCapture', 'None,capture,None,None,request'),
                            ('LibraryWindowBridge_presentWithTrim', 'Some((y,viewport_height,prior,&trim_metrics)),None,None,None,None'),
                            ('RendererBridge_refitIncidentDetails', 'None,None,Some(&heights),None,None'),
                            ('RendererBridge_refitSettingsTiles', 'None,None,None,Some(&rows),None')):
        body = entry.partition(name + "<'a>")[2].partition('.resolve::<')[0]
        require(body.count('window.present(') == 1 and present + arguments + ')?' in body,
                f'disconnected capture / trim heading / incident presentation: {name}')
        if name.endswith(('refitIncidentDetails','refitSettingsTiles')):
            require('letowner=lookup(handle)?;letmutwindow=owner.try_borrow_mut()' in body
                    and 'window.bind(' not in body and 'Page::decode' not in body, 'refit must retain page')


def check_current_incident_details(inputs, root, window):
    port = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'NativeIncidentDetailMeasure.kt'
    for path in (port, window):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed incident measure input: {path.name}')
    def compact(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def edges(text, *wanted):
        for edge in wanted:
            require(edge in text, f'disconnected incident detail edge: {edge}')
    measure, caller = compact(port), compact(window)
    require(not any(name in caller for name in ('funfitIncidentDetails(', 'incidentDetailHeights(', 'measuredIncidentHeights', 'noIncidentHeights')),
            'obsolete window incident measurement state')
    edges(measure, 'packageapp.smallthingz.nativecomponents.reverb', 'internalobjectNativeIncidentDetailMeasure{',
          'detail(item:PhysicalActionItem)=item.kind=="text"&&item.id.startsWith("detail.")',
          'funchangedHeights(items:List<PhysicalActionItem>,content:FrameLayout,geometry:IntArray):IntArray?{',
          'group(item:PhysicalActionItem)=item.kind=="heading"&&item.id.startsWith("group.")',
          'constvalGROUP_FIT=-9privateconstvalDAY_FIT=-10',
          'day(item:PhysicalActionItem)=item.kind=="heading"&&item.id.startsWith("day.")',
          'measured(item:PhysicalActionItem,tag:Int)=detail(item)||(tag!=0&&group(item))||(tag==DAY_FIT&&day(item))',
          'valwords=1L+5L*sizevaltag=if(geometry.size.toLong()==words+1)geometry.last()else0valtagged=tag==GROUP_FIT||tag==DAY_FITcheck(tagged||geometry.size.toLong()==words)',
          'if(measured(items[index],tag))count++index++}if(count==0)returnnull',
          'valscene=content.getChildAt(0)asViewGroupvalcontrols=scene.getChildAt(1)asViewGroupvalfirst=controls.childCount-items.sizecheck(firstin0..1)',
          'valheadingFloor=if(tagged)(48f*content.resources.displayMetrics.density).roundToInt()else0',
          'varheights:IntArray?=nullvarslot=if(tagged)1else0',
          'if(measured(item,tag)){valoffset=1+5*indexcheck(geometry[offset]==index)valwidth=geometry[offset+3].toLong()-geometry[offset+1]check(widthin0L..0x3fffffffL)',
          'valtext=controls.getChildAt(first+index)asTextViewtext.measure(View.MeasureSpec.makeMeasureSpec(width.toInt(),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))',
          'valheight=if(tagged&&group(item))maxOf(headingFloor,text.measuredHeight)elsetext.measuredHeight',
          'if(heights==null&&height.toLong()!=geometry[offset+4].toLong()-geometry[offset+2]){heights=IntArray(count+if(tagged)1else0)',
          'if(tagged)heights[priorSlot++]=tag',
          'for(priorin0untilindex)if(measured(items[prior],tag)){valat=1+5*priorheights[priorSlot++]=geometry[at+4]-geometry[at+2]}',
          'if(heights!=null)heights[slot]=heightslot++}index++}returnheights')
    edges(caller, 'constvalINCIDENT_HEADING_FIT=-9constvalINCIDENT_DAY_HEADING_FIT=-10valincidentDayHeadingFitRequest=intArrayOf(INCIDENT_DAY_HEADING_FIT)',
          'if(geometry[offset]==INCIDENT_DAY_HEADING_FIT||geometry[offset]==INCIDENT_HEADING_FIT){check(route=="incidents"&&offset==1+5*placedItems.size&&offset==geometry.lastIndex)break}')
    require(caller.count('RendererBridge.refitIncidentDetails(') == 2, 'wrong incident refit call count')
    for items, content, handle, density in (('visual.items', 'content', 'temporary', 'host.resources.displayMetrics.density'),
                                            ('items', 'checkNotNull(contentHost)', 'handle', 'density')):
        edges(caller, 'if(route=="incidents"){valheights=NativeIncidentDetailMeasure.changedHeights(' + items + ',' + content +
              ',geometry)if(heights!=null)geometry=RendererBridge.refitIncidentDetails(' + handle + ',width,height,' + density +
              ',dark,rtl,fontScale,settingsGeometry.clearanceWidthDp,settingsGeometry.tileGutterDp,compressionHeightPx,heights)}')
    rust = root / RENDERER_SRC
    entry = compact(rust / 'lib.rs')
    check_presentation_metrics(entry)
    impl = compact(rust / 'window.rs')
    require('incidentDetailHeights' not in impl, 'retired incidentDetailHeights lookup')
    edges(impl, 'ifincident_heights.is_some()&&(self.page.route!="incidents"||self.catalog.is_some()){returnErr(',
          'letprior_incident=self.incident_offer.take().filter(|_|self.callbacks.rows_committed.get());',
          'ifletSome(inputs)=incident_heights{letcounts=crate::incidents::MeasurementCounts::new(&self.page.items);letoffered=prior_incident.filter(|(_,old)|*old==metrics).map(|(tag,_)|tag);',
          'ifinputs.is_null(){returnErr(WindowError::Invalid("NullIncidentsmeasurements"));}letlen=inputs.len(env)?;if!counts.accepts_len(len,offered){returnErr(WindowError::Invalid("InvalidIncidentsmeasurementcount"));}letmutheights=vec![0;len];inputs.get_region(env,0,&mutheights)?;letfloor=scene.dp(48.);counts.fit(&self.page.items,&mutscene.placements,&heights,floor,offered)?;',
          'ifself.page.route=="incidents"&&self.catalog.is_none()&&incident_heights.is_none(){ifletSome((words,1))=capture_words{letmutrequest=[0];words.get_region(env,0,&mutrequest)?;ifmatches!(request[0],crate::incidents::GROUP_FIT|crate::incidents::DAY_FIT){incident_request=Some(request[0]);',
          'ifincident_tag.is_none()&&letSome(tag)=incident_request&&(crate::incidents::group_heading(item)||(tag==crate::incidents::DAY_FIT&&crate::incidents::day_heading(item))){incident_tag=Some(tag);}',
          'ifletSome(tag)=incident_tag{geometry.push(tag);}',
          'self.incident_offer=incident_tag.map(|tag|(tag,metrics));')
    fit = compact(rust / 'incidents.rs').partition('pubfnlayout')[0]
    edges(fit, 'item.kind=="text"&&item.id.starts_with("detail.")', 'constGROUP_FIT:i32=-9;', 'constDAY_FIT:i32=-10;', 'item.kind=="heading"&&item.id.starts_with("day.")',
          'item.kind=="heading"&&item.id.starts_with("group.")',
          'ifdetail_text(item){counts.details+=1;}elseifgroup_heading(item){counts.groups+=1;}elseifday_heading(item){counts.days+=1;}',
          'leteligible=matchoffered{Some(GROUP_FIT)=>self.groups,Some(DAY_FIT)=>self.groups.checked_add(self.days)?,_=>returnNone,};ifeligible==0{returnNone;}eligible.checked_add(self.details)?.checked_add(1)',
          '(self.details!=0&&len==self.details)||Some(len)==self.extended_len(offered)',
          'ifpacket.len()==self.details{returnfit_rows(items,rows,packet);}ifpacket.first().copied()!=offered{returnErr(WindowError::Invalid("InvalidIncidentsgroupmeasurementtag"));}fit_measured(items,rows,&packet[1..],Some(floor),offered==Some(DAY_FIT))',
          'fit_measured(items,rows,heights,None,false)',
          'letmutheights=heights.iter();letmutoffset=0_i64;',
          'letitem=items.get(*index).ok_or_else(invalid)?;',
          'letoriginal_bottom=i64::from(bounds.bottom);lettop=i64::from(bounds.top)+offset;letfloor=group_floor.filter(|_|group_heading(item));letbottom=ifdetail_text(item)||floor.is_some()||(days&&day_heading(item)){ifprevious_measured.is_some_and(|previous|previous>=*index){returnErr(invalid());}previous_measured=Some(*index);letheight=heights.next().copied().filter(|h|*h>=0).ok_or_else(invalid)?;top+i64::from(height.max(floor.unwrap_or(0)))}else{original_bottom+offset};',
          'letfitted=(i32::try_from(top).map_err(overflow)?,i32::try_from(bottom).map_err(overflow)?);'
          'bounds.top=fitted.0;bounds.bottom=fitted.1;offset=bottom-original_bottom;}ifheights.next().is_some(){returnErr(invalid());}')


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
    code = re.sub(r'\s+', '', mount[1]) if mount else ''
    methods = CURRENT_MANAGED[RANGE_VIEW_SLOTS]
    require(f'letclass=jni_str!("{RANGE_VIEW_SLOTS[1:-1]}");' in code and
            'JValue::Int(inset.unwrap_or(-1))' in code and
            ('ifinset.is_some(){env.call_static_method(class,jni_str!("mountWithTrimInset"),'
             f'jni_sig!("{methods["mountWithTrimInset"]}"),&args)?;}}else{{'
             f'env.call_static_method(class,jni_str!("mount"),jni_sig!("{methods["mount"]}"),&args[..6])?;') in code and
            LEGACY_RANGE_SLOTS[1:-1] not in library, 'missing or obsolete RangeViewSlots.mount lookup in mount_range')


def range_view_source(root):
    return root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'NativeLibraryRangeView.kt'


def check_range_waveform_sources(inputs, root, *, java=False):
    pkg = 'app.smallthingz.nativecomponents.reverb'
    def code(path, package):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'wrong selected range waveform source: {path.name}')
        raw = path.read_text()
        require(declared_package(raw) == package, f'wrong range waveform package: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    if java:
        bridge = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'RangeLayers.java'
        code(bridge, pkg)
        check_supplier_source(bridge.read_text(), MIGRATED[RANGE])
        rust = re.sub(r'\s+', '', (root / RENDERER_SRC / 'range.rs').read_text())
        require('#[unsafe(no_mangle)]pubunsafeextern"system"fnJava_app_smallthingz_nativecomponents_reverb_RangeLayers_libraryBody('
                'env:*mutjni::sys::JNIEnv,_:jni::sys::jobject,id:jlong,w:jint,h:jint,density:jfloat,primary:jint,track:jint,tertiary:jint,'
                ')->jni::sys::jobject{letpalette=WaveformBodyPalette{body:Color(primaryasu32),track:Color(trackasu32),emphasis:Color(tertiaryasu32),};'
                'unsafe{borrow_body(env,id,w,h,density,palette)}' in rust and
                'borrow_body(env,id,w,h,density,legacy_palette(inkasu32,accentasu32))' in rust and
                'model.render_body(w,h,density,palette)' in rust and
                'NewDirectByteBuffer)(env,pixels.as_ptr().cast_mut().cast(),pixels.len()asjlong)' in rust,
                'disconnected range waveform renderer palette')
        raw_native = (root / RENDERER_SRC / 'range.rs').read_text()
        check_rust_signatures(raw_native, MIGRATED[RANGE], {'prepareBody': '(JII[F)I', 'homeProgress': '(J[FI[FIZ)V', 'homeMotion': '(JFFFF)V'}, 'prepareBody|homeProgress|homeMotion')
        native = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw_native))
        require('self.body_revision=self.body_revision.checked_add(1)?;(self.body_revision!=u64::MAX).then_some(self.body_revision)' in native and
                'frame.wobble_phase_seconds.to_bits()==phase.to_bits()' in native and
                'self.detail_available=detail_available;' in native and 'model.publish_waveform(a,ca,b,cb);' in native and
                'let_=self.advance_body_revision();self.detail_available=false;self.body.retire_waveform();' in native and
                'ifoutput.len(env)?!=519{returnOk(0);}' in native and
                'letmutmodels=models.try_borrow_mut().ok()?;models.get_mut(&id)?.prepare_body(w,h,&mutpacket)' in native and
                'output.set_region(env,0,&packet[..count])?;' in native and
                'models.get(&id).is_some_and(|model|model.body_revision==revision)' in native and
                'Ok(ifcurrent{kind}else{0})' in native and
                'letrevision=self.advance_body_revision()?;' in native and
                'let_=self.advance_body_revision();ifself.surface.as_ref()' in native and
                'packet[7..7+n].copy_from_slice(amplitudes);' in native and
                'PreparedWaveform::Empty=>Some((revision,1,7))' in native,
                'disconnected range waveform revisioned copy-out')
        helper = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'WaveformSampleCopies.java'
        leaf = code(helper, pkg)
        require('staticfloat[]retain(float[]owned,float[]incoming){if(owned==incoming)returnowned;'
                'if(owned!=null&&owned.length==incoming.length){for(inti=0;i<owned.length;i++){'
                'if(Float.floatToRawIntBits(owned[i])!=Float.floatToRawIntBits(incoming[i]))returnincoming.clone();}'
                'returnowned;}returnincoming.clone();}' in leaf, 'disconnected range waveform owned channel')
        return
    physical = code(range_view_source(root), pkg)
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    for name, callbacks in (('NativeHomeRangeContent', '::cancelInput,{}'), ('NativeLibraryRange', '::cancelGesture,{},::cancelFineSeek')):
        caller = code(app / (name + '.kt'), 'app.smallthingz.reverb')
        require('import'+pkg+'.NativeLibraryRangeView' in caller and
                'NativeLibraryRangeView(context,R.string.range_export_duration,R.id.native_home_timeline_controls,{_,_->},'+callbacks in caller,
                'disconnected range waveform mounted constructor: '+name)
    window = code(app / 'NativeReverbWindow.kt', 'app.smallthingz.reverb')
    require('if(route!="library"){trimHeading.bind(null,trimAppearance,dark)return}'
            'valwaveIndex=items.indexOfFirst{it.kind=="library-range"}if(waveIndex<0)return'
            'valwaveId=items[waveIndex].idvalwave=fieldsHost?.findViewWithTag<NativeLibraryRangeView>(waveId)?:return'
            'if(!drawingPreview&&wave.parent===fieldsHost&&wave.tag==waveId)wave.setLibraryPalette(dark)' in window and
            'this.dark=darkrenderFeedback()render(true)' in window and 'trimButtons.place(placedItems,geometry)bindTrimPalette()' in window,
            'disconnected range waveform published dark')
    draw = physical.partition('overridefunonDraw(canvas:Canvas)')[2].partition('overridefunonTouchEvent')[0]
    paint = physical.partition('privatefunpaintBody(')[2].partition('internalfundrawHomeOpeningBody(')[0]
    require('funsetLibraryPalette(dark:Boolean){if(closed)returnif(!libraryPaint||libraryDark!=dark){libraryDark=darklibraryPaletteValid=false}'
            'valpaletteChanged=!libraryPaletteValid&&refreshLibraryPalette()if(!libraryPaint){libraryPaint=truebodyDirty=trueinvalidateBodyOwner()}'
            'elseif(paletteChanged)invalidate()}' in physical and
            'if(!libraryPaletteValid){if(libraryPaint)refreshLibraryPalette()elserefreshPalette()}' in physical and draw and
            not any(edge in paint + draw for edge in ('refreshPalette(', 'refreshLibraryPalette(', 'NativeSurfaceMaterial.', 'setLibraryPalette(')),
            'disconnected range waveform mounted palette or draw-time read')
    roles = code(root / 'native-components/platform/android/NativeSurfaceMaterial.kt', 'org.smallthingz.ui')
    for role, color in (('FILLED_FILL','primary'),('MUTED_INK','on_surface_variant'),
                        ('TERTIARY','tertiary'),('NEUTRAL_INK','on_surface')):
        require(role+'->if(dark)android.R.color.system_'+color+'_darkelseandroid.R.color.system_'+color+'_light' in roles,
                'disconnected range waveform platform role: '+role)
    require(all('val'+variable+'=NativeSurfaceMaterial.color(context,dark,NativeSurfaceMaterial.'+role+')' in physical
                for variable, role in (('primary','FILLED_FILL'),('track','MUTED_INK'),('emphasis','TERTIARY'),('markerInk','NEUTRAL_INK'))) and
            'privatefunrefreshPalette():Boolean=refreshPalette(NativeSurfaceMaterial.isDark(context))' in physical and
            'privatefunrefreshLibraryPalette():Boolean=refreshPalette(libraryDark?:NativeSurfaceMaterial.isDark(context))' in physical and
            'libraryPrimary=primarylibraryTrack=tracklibraryEmphasis=emphasislibraryMarker=markerInk' in physical and
            'if(libraryPaint!=(mode!=0)){libraryPaint=mode!=0libraryPaletteValid=falsebodyDirty=true}' in physical and
            'valtint=layers.line(handle,geometry,w,h,density,sampledAt,libraryMarker)' in physical,
            'disconnected range waveform paint roles or cursor')
    require('privatevalhandle=run{ReverbNativeLibraries.loadRenderer()raster.create()}' in physical and
            'contentDescription=context.getString(durationLabelId)' in physical and
            'valcontrols=getTag(timelineControlsTagId)as?NativeHomeTimelineControls' in physical and
            'cancelInput()raster.release(handle)lastCoarse=nulllastDetail=null' in physical,
            'disconnected range waveform handle or resources')
    require('if(coarseBuiltCount!=coarseBuilt||detailBuiltCount!=detailBuilt||!coarse.contentEquals(lastCoarse)||!detail.contentEquals(lastDetail)){'
            'valretainedCoarse=WaveformSampleCopies.retain(lastCoarse,coarse)valretainedDetail=WaveformSampleCopies.retain(lastDetail,detail)'
            'lastCoarse=retainedCoarselastDetail=retainedDetailcoarseBuiltCount=coarseBuiltdetailBuiltCount=detailBuiltuploadPending=true' in physical and
            physical.count('WaveformSampleCopies.retain(') == 2, 'disconnected range waveform accepted snapshots')
    require('if(!closed&&!samplesRetired&&lastDetail!=null){layers.retireWaveform(handle)samplesRetired=true}' in physical and
            'if(samplesRetired||uploadPending){valcoarse=checkNotNull(lastCoarse)valdetail=checkNotNull(lastDetail)'
            'if(homeProgress)layers.homeProgress(handle,coarse,coarseBuiltCount,detail,detailBuiltCount,homeDetailAvailable)'
            'elselayers.progress(handle,coarse,coarseBuiltCount,detail,detailBuiltCount)'
            'if(!currentBody(pass,w,h,density))returnfalsesamplesRetired=falseuploadPending=false}' in physical and
            'valkind=layers.prepareBody(handle,w,h,words)' in paint and
            'if(!currentBody(pass,w,h,density)||!painter.matches(w,h,density,libraryPrimary,libraryTrack,libraryEmphasis)||!painter.prepareLive(kind,words))returnfalse' in paint and
            not any(old in paint + draw for old in ('Bitmap','copyPixelsFromBuffer','layers.libraryBody(', 'layers.releaseBody(')),
            'disconnected range waveform rehydrate or Android geometry')
    require('privatevarbodyDirty=trueset(value){field=valueif(value&&bodyRevision<Long.MAX_VALUE)bodyRevision++}' in physical and
            '!closed&&pass!=Long.MAX_VALUE&&bodyRevision==pass&&width==w&&height==h&&resources.displayMetrics.density==density' in physical and
            'if(closed||drawingBody||width<=0||height<=0||bodyRevision==Long.MAX_VALUE)return' in draw and
            'drawingBody=truetry{' in draw and 'finally{drawingBody=false}' in draw and
            'if(bodyDirty||painter!==retained)' in paint and
            'valrecorded=if(painter.canRecord())painter.recordLive()elsenullif(!currentBody(pass,w,h,density))returnfalsebodyPainter=painterbodyPicture=recordedpicture=recordedbodyDirty=false' in paint and
            'if(picture!=null)HomeRangeBodyPainter.replay(canvas,picture)elsepainter.drawLive(canvas)' in paint and
            'if(!currentBody(pass,w,h,density)||bodyPainter!==painter)returnfalse' in paint and
            'elseHomeRangeBodyPainter(w,h,density,0f,1f,libraryPrimary,libraryTrack,libraryEmphasis,false)' in paint and
            'bodyPainter=nullbodyPicture=nullbodyWords=nullbodyDirty=true' in physical,
            'disconnected range waveform current command recording')
    require('layers.homeMotion(handle,homeMorph,revealCoarse,revealDetail,revealPhase)' in physical and
            'if(homeProgress)publishHomeFrame()else{layers.motion(handle,morph,coarseFraction,detailFraction,phase)' in physical and
            'waveformProgress(coarse,coarseBuilt,detail,detailBuilt,loading,morphStarted=false)' in physical and
            'if(!homeProgress||homeDetailAvailable!=detailAvailable){homeProgress=truehomeDetailAvailable=detailAvailableuploadPending=truebodyDirty=true}' in physical and
            '(!homeProgress||homePresentationActive)' in physical,
            'disconnected range waveform Home frame or lifecycle')
    frozen = physical.partition('internalfunacquireHomeRangeBackBody(')[2].partition('overridefunonDraw(')[0]
    require('HomeRangeBackBody.acquireFrame(drawn.coarse,drawn.detail,drawn.start,drawn.end,drawn.width,drawn.height,drawn.density,drawn.primary,drawn.track,drawn.emphasis,drawn.coarseBuilt,drawn.detailBuilt,drawn.available,drawn.coarseFront,drawn.detailFront,drawn.phase,initialMorph)' in frozen and
            not any(old in physical for old in ('themeColor(', 'textColorPrimary', 'colorAccent', '70shl24')),
            'disconnected range waveform Home palette or frozen colors')
    require('valdrawn=homeDrawn?:returnnullif(!drawn.valid||drawn.opening!==expectedOpening||' in frozen and
            'drawn.valid&&homeDrawn===drawn&&drawn.serial==serial' in frozen and 'held.close()returnnull' in frozen and
            'if(drawn!=null&&drawn.opening===owner)drawn.valid=falseif(picture!=null)HomeRangeBodyPainter.replay' in paint and
            'if(!paintBody(canvas,w,h,density,pass,null))return' in draw and
            'if(currentBody(pass,w,h,density))recordHomeDraw(w,h,density)' in draw and
            'drawn.emphasis=libraryEmphasisdrawn.valid=true' in frozen and
            'drawn.coarse=lastCoarsedrawn.detail=lastDetaildrawn.coarseBuilt=coarseBuiltCountdrawn.detailBuilt=detailBuiltCount' in physical and
            'drawn.phase=if(homeProgress)revealPhaseelse0f' in physical and
            'drawn.primary=libraryPrimarydrawn.track=libraryTrackdrawn.emphasis=libraryEmphasis' in physical and
            'privatefunretireBody(){homeDrawn=null' in physical,
            'disconnected range waveform drawn freeze')
    reader = code(root / 'native-components/app/reverb/android-coroutines/kotlin' / SUPPLIER[1:-1] /
                  'NativeHomeWaveformReader.kt', pkg)
    home = code(app / 'NativeHomeRangeContent.kt', 'app.smallthingz.reverb')
    producer = code(root / 'native-components/app/reverb/android-coroutines/kotlin' / SUPPLIER[1:-1] / 'ProgressiveWaveform.kt', pkg)
    require('worker.await()currentCoroutineContext().ensureActive()onPassFinished(pass)' in producer and
            'currentCoroutineContext().ensureActive()onSnapshot(pass,update)' in producer and
            'context.ensureActive()readPass(pass){index,magnitude->context.ensureActive()' in producer and
            'buildProgressiveWaveform(coarsePass,detailPass,bucketCount,firstPass=if(coarse==null)coarsePasselsedetailPass' in reader and
            'onPassFinished={pass->valsamples=checkNotNull(returned)returned=nullif(pass==coarsePass)coarse=samplesonSamples(pass,checkNotNull(coarse),samples)}' in reader and
            'onPassStarted={pass->owner.ensureActive()returned=nullonPassStarted(pass)}' in reader and
            'onSnapshot={pass,snapshot->owner.ensureActive()onSnapshot(pass,snapshot)}' in reader and
            'catch(cancelled:CancellationException){throwcancelled}' in reader and
            'currentCoroutineContext().ensureActive()onFailure(failure)returnfalse' in reader and
            'funcurrent()=!closed&&!covered&&reading===attempt&&attempt.isActive&&view.isAttachedToWindow' in home and
            'attempt=scope.launch(start=CoroutineStart.LAZY)' in home and
            'finally{if(reading===attempt)reading=null}}reading=attemptattempt.start()' in home and
            'onSamples={pass,first,data->if(current()){coarse=first' in home and
            'onSnapshot={pass,snapshot->if(current())' in home and
            'detailAvailable=true' in home and
            'view.homeWaveformProgress(progressCoarse,progressCoarseCount,progressDetail,progressDetailCount,detailAvailable,loading)' in home and
            'funsamples(coarse:FloatArray,detail:FloatArray)=samples(coarse,detail,detailComplete=true)' in physical and
            'valdetailBuilt=if(detailComplete)detail.sizeelse0'
            'valsameCoarse=coarse.contentEquals(lastCoarse)valsameDetail=detail.contentEquals(lastDetail)'
            'if(sameCoarse&&sameDetail&&coarseBuiltCount==coarse.size&&detailBuiltCount==detailBuilt)return'
            'layers.progress(handle,coarse,coarse.size,detail,detailBuilt)' in physical and
            'coarseBuiltCount=coarse.sizedetailBuiltCount=detailBuilt'
            'if(!sameCoarse)lastCoarse=coarse.copyOf()if(!sameDetail)lastDetail=detail.copyOf()' in physical,
            'disconnected range waveform completed-pass provenance')


def check_readout_sources(inputs, root, window):
    leaf = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'LibraryTimeReadout.kt')
    ranges = window.with_name('NativeLibraryRange.kt')
    require(not any(p.stem == 'NativeLibraryTimeReadout' for p in inputs), 'retired selected NativeLibraryTimeReadout')
    view = range_view_source(root)
    screen = window.with_name('NativeLibraryScreen.kt')
    keys = leaf.with_name('TrimTimestampContent.kt')
    for path in (leaf, keys, ranges, view, window, screen):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.java', '.kt')} == {path},
                f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    owner, live, physical, host = map(code, (leaf, ranges, view, window))
    require(declared_package(leaf.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'classLibraryTimeReadout(' in owner,
            'missing supplier readout implementation')
    require('importapp.smallthingz.nativecomponents.reverb.LibraryTimeReadout' in live and
            'view.timeReadout=LibraryTimeReadout(id,reverbTypography,R.string.recording_playback_preparing,'
            'R.string.trim_start_accessibility,R.string.trim_end_accessibility,changed,).also{it.update(this)}' in live and
            'vartimeReadout:LibraryTimeReadout?' in physical and
            'readoutOwner=bindTimeReadout(range?.id?:return,plane)' in host and 'valcontent=contentHostvalreadout=readoutOwnerreadoutOwner=null' in host and 'readout?.unbindFrom(content)' in host,
            'missing mounted readout or linked resources/port')
    require(all('importapp.smallthingz.nativecomponents.reverb.' + helper in host for helper in ('publishedRangeView', 'bindTimeReadout'))
            and 'RangeViewSlots.published(id)as?NativeLibraryRangeView' in owner
            and 'valview=publishedRangeView(id)?:returnnullvalrangePlane=view.parentas?FrameLayout?:returnnull' in owner
            and 'if(!view.isAttachedToWindow||!contentHost.isAttachedToWindow||rangePlane.parent!==contentHost.parent)returnnull' in owner
            and 'returnview.timeReadout?.also{it.bind(contentHost,contentHost.findViewWithTag(id+".position"),'
            'contentHost.findViewWithTag(id+".duration"))}' in owner and
            'funLibraryTimeReadout.update(detail:NativeLibraryDetail)=update(detail.trimming,detail.readoutPreparing,'
            'detail.firstReadoutMillis,detail.lastReadoutMillis)' in live and
            'if(view.hostResumed)view.timeReadout?.update(this)' in live, 'missing readout bind/update projection')
    require('privatevaltypography:TextViewTypography' in owner and
            'first=Label(id+".position",startBoundary)' in owner and 'last=Label(id+".duration",endBoundary)' in owner and
            'first.attach(positionView)last.attach(durationView)first.write(this,trim,preparing)last.write(this,trim,false)' in owner and
            'first.unit=afirst.write(this,trim,preparing)' in owner and 'last.unit=blast.write(this,trim,false)' in owner,
            'disconnected readout label owner')
    require('(outer.getChildAt(0)as?ViewGroup)?.getChildAt(1)as?ViewGroup' in owner and
            'boundControls=controlsOf(plane?:return)?:return' in owner and
            'controlsOf(outer)===controls&&host.parent===controls&&label.view===host&&host.tag==label.id' in owner and
            'valrange=publishedRangeView(id)?:returnfalsevalrangePlane=range.parentas?FrameLayout?:returnfalse' in owner and
            'range.timeReadout===this' in owner and 'rangePlane!==outer&&rangePlane.parent===outer.parent' in owner and
            '!ownsLabel(label,host)||host.accessibilityDelegate!=null' in owner and
            'label.handle===this&&o.ownsLabel(label,host)&&host.accessibilityDelegate===this' in owner,
            'disconnected trim timestamp controls lease')
    require(declared_package(keys.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'valcontent=object:TrimTimestampContent(context)' in host and
            'g.owner.keyLeaf(this,g.range,start)===v' in code(keys) and
            'funisTrimKeyAttemptCurrent(expectedAttempt:Any?):Boolean=attempt===expectedAttempt' in code(keys) and
            'if(!isTrimKeyAttemptCurrent(expectedAttempt)||!admits()||generation!=before||'
            '!isTrimKeyAttemptCurrent(expectedAttempt))return' in code(keys), 'disconnected trim key host')
    producer = code(screen)
    # Commit on normal layout completion, never from failure cleanup.
    commit = ('valtrimMount=stagedTrimReadoutvaltrimAttempt=trimKeyAttempt'
              'if(trimMount!=null&&trimAttempt!=null&&trimKeyHost!=null&&trimMount.content===trimKeyHost&&'
              'trimMount.matchesScene()&&trimKeyHost.isTrimKeyAttemptCurrent(trimAttempt)){'
              'committedTrimReadout=trimMounttrimKeysCompleted=bindCommittedTrimReadout(trimAttempt)}')
    normal = host.partition('fullRenderPending=falseupdating=falselayoutUpdating=false')[2].partition('}catch(failure:Throwable){')[0]
    require('items===publication&&publication.getOrNull(index)===item&&handle==sceneHandle' in host and
            'contentHost===content&&fieldsHost===fields&&range.parent===fields' in host and
            'committedTrimReadout===this&&!updating&&!drawingPreview&&!fullRenderPending' in host and
            'matchesScene()&&range.timeReadout===readout' in host and
            'valreadoutItems=placedItems.takeIf{route=="library"&&!drawingPreview&&it===items}' in host and
            'valreadoutIndex=readoutItems?.indexOfFirst{it.kind=="library-range"}?:-1' in host and
            'stagedTrimReadout=readoutItems?.let{captureTrimReadoutMount(it,readoutIndex)}' in host and
            'valitem=publication.getOrNull(index)?:returnnull' in host and
            'valcurrent=itemsvalrange=if(publication===current)current.getOrNull(index)elsecurrent.firstOrNull{it.kind=="library-range"}' in host and
            'bindReadouts(readoutItems,readoutIndex)' in host and
            host.count(commit) == 1 and 'finally{' not in normal and
            'bufferProjection.confirmInkPose(oneShot,blobBinding.bufferSettled&&oneShot==filledOneShot)}'
            + commit + 'reflowCompleted=' in normal and
            'valreadout=readoutOwner?:returnfalsevalcontent=mount.contentas?TrimTimestampContent?:returnfalseif(!content.isTrimKeyAttemptCurrent(expectedAttempt)||!mount())returnfalsereadout.bindBoundaries(mount.item.trimReadoutBoundaries,mount)returnpublishCommittedTrimKeys(mount,readout,expectedAttempt)}' in host and
            'if(!content.isTrimKeyAttemptCurrent(expectedAttempt)||readoutOwner!==readout||!mount())returnfalse'
            'content.publishTrimKeys(readout,mount.range,boundaries,mount,expectedAttempt)' in host and
            'if(scroll===this&&!updating&&!fullRenderPending){valmount=committedTrimReadoutvalreadout=readoutOwner'
            'if(mount!=null&&readout!=null)publishCommittedTrimKeys(mount,readout)}' in host and
            'trimKeyHost.finishTrimKeys(keys,trimKeysCompleted)' in host and
            'readoutOwner=bindTimeReadout(range?.id?:return,plane)if(!updating)bindCommittedTrimReadout()' in host, 'disconnected trim boundary commit')
    require('funadmitsBoundary()=current()&&ready()&&trimBoundaryInputAvailable(editor)' in producer and
            'if(!admitsBoundary())returnfalse' in producer and
            'editor.boundary(start,at)returntrue' in producer and
            'overridefunadjust(start:Boolean,millis:Int)=adjustBoundary(start,millis)' in producer and
            'trimReadoutBoundaries=boundaries)' in producer, 'disconnected trim boundary commit')
    require('b.durationMillis==duration&&current(host)===b&&b.adjust(start,millis)' in owner and
            'old.owner=nullvalhost=view?:returnif(host.accessibilityDelegate===old)host.accessibilityDelegate=null' in owner, 'disconnected trim boundary commit')
    label = owner.partition('privateclassLabel(')[2].partition('privatevalfirst=')[0]
    write = label.partition('funwrite(owner:LibraryTimeReadout,trim:Boolean,preparing:Boolean){')[2]
    require('valtarget=view?.takeIf{it.tag==id}?:return' in write and
            'valtext=libraryReadoutText(target.context,owner.preparingText,unit,trim,preparing)'
            'if(!TextUtils.equals(target.text,text)){target.text=textif(view!==target||target.tag!=id)return'
            'owner.typography.refreshPlayerTimestamp(target)if(view!==target||target.tag!=id)return}' in write and
            owner.count('.refreshPlayerTimestamp(') == 1, 'missing changed-text Label.write refresh')


def check_window_resource_getters(source):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    require('reverbWindowBindings:ReverbWindowBindingsget()=WindowResources.bindings' in code and
            'reverbSettingsSelectorResources:NativeSettingsSelectorResourcesget()=WindowResources.selectors' in code,
            'disconnected window resource bootstrap')


def check_readout_factory(facade):
    facade = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', facade))
    require('importapp.smallthingz.nativecomponents.reverb.TextViewTypography' in facade and
            'privateobjectTypographyPort{valvalue=TextViewTypography(R.id.native_text_binding,R.id.native_timestamp_measure,'
            'R.dimen.native_editor_cursor_width,R.integer.native_editor_selection_alpha)}' in facade and
            '@get:JvmName("getReverbTypography")internalvalreverbTypography:TextViewTypographyget()=TypographyPort.value' in facade,
            'missing immutable typography port')
    require('refreshPlayerTimestamp(' not in facade, 'obsolete app timestamp refresh forwarder')


def check_port_lookup(source, receiver, name, port=TEXT_PORT):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    sig = CURRENT_MANAGED[port][name]
    require(re.search(r'env\.call_method\s*\(\s*' + re.escape(receiver) + r'\s*,\s*'
                      + re.escape(f'jni_str!("{name}")') + r'\s*,\s*' + re.escape(f'jni_sig!("{sig}")'),
                      source), f'missing virtual {port}.{name}')


def check_typography_terminal_line_source(java):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', java))
    leading = code.partition('staticfinalclassLeadingimplementsLineHeightSpan{')[2].partition('publiclongmeasureTimestamp(')[0]
    require(leading.count("if(!trim||end!=text.length()||end==0||text.charAt(end-1)=='\\n')metrics.descent=descent;") == 1 and
            'if(!trim||start!=0)metrics.ascent=descent-requested;' in leading,
            'disconnected typography terminal-line boundary')


def check_library_header_direction_source(java):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', java))
    role = code.partition('publicvoidbindRole(TextViewview,inttoken){')[2].partition('publicvoidbindKind(')[0]
    require(role.count('intparagraphDirection=token==LIBRARY_DATE_HEADER?'
                       '(view.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL?'
                       'View.TEXT_DIRECTION_RTL:View.TEXT_DIRECTION_LTR):0;'
                       'bind(view,token,null,paragraphDirection);') == 1,
            'disconnected Library header paragraph direction')
    require('booleanrecording=token==RECORDING_TITLE||paragraphDirection!=0;' in code and
            'if(recording)((RecordingParagraphBinding)binding).install(view,paragraphDirection);' in code and
            'view.setTextAlignment(View.TEXT_ALIGNMENT_TEXT_START);installedDirection=direction;'
            'view.setTextDirection(installedDirection);' in code,
            'disconnected Library header directed binding')


def check_library_date_header(screen, catalog, renderer, java, rules):
    require(all(edge in screen for edge in ('else -> libraryListItemKey(section)',
            'NativeLibrarySlot(sectionId(entry), slotKind(entry))', 'is LibraryListItem.Header -> "heading"',
            'is LibraryListItem.Header -> add(id, entry.dateLabel, kind = "heading")')),
            'disconnected Library date publication')
    require('match children.as_slice() { [index] => self.header_class(page, *index), _ => None,' in ' '.join(catalog.split()) and
            'if self.date_header(page, index) { return Some(HeaderClass::Date); }' in catalog and
            '!matches!(item.id.as_str(), "save-job-recovery" | "library-catalog-recovery")' in catalog and
            'rows.is_prefix_text(slot) && item.id.encode_utf16().eq(rows.id(slot).iter().copied())' in catalog and
            'measure(MeasuredParts::LibraryHeader(children[0], class), width)?' in catalog and
            'item.id.strip_prefix("header:") != Some(item.label.as_str())' in catalog,
            'disconnected Library date slot')
    arm = renderer.partition('MeasuredParts::LibraryHeader(index, class) => {')[2].partition('}')[0]
    check_port_lookup(arm, 'self.typography.as_obj()', 'measureLibraryDateHeader')
    require('env.new_string(&self.page.items[index].label)' in arm and
            '&[self.fields_host.as_obj().into(), (&text).into(), width.into(), rtl.into()]' in arm and
            'return Ok(((size >> 32) as i32, size as i32))' in arm and
            'library_headers.push((index, class))' in arm and
            'LibraryLabel::Header(crate::catalog::HeaderClass::Date) => "library-date-header"' in renderer and
            'LibraryLabel::Header(crate::catalog::HeaderClass::Recovery) => "library-recovery-header"' in renderer, 'disconnected Library date measurement')
    member = 'measureLibraryDateHeader'
    body = java.partition('public long ' + member + '(FrameLayout plane, String text, int width, boolean rtl) {')[2].partition('}')[0]
    require('return PlayerTimestampMeasure.measure(plane, text, width, rtl, timestampTag, dateHeaderBinder);' in body and
            'dateHeaderBinder = view -> bindRole(view, LIBRARY_DATE_HEADER);' in java, 'wrong Library date binder')
    check_library_header_direction_source(java)
    check_typography_terminal_line_source(java)
    stanza = rules.partition('class ' + TEXT_PORT[1:-1].replace('/', '.') + ' {')[2].partition('}')[0]
    require('public long ' + member + '(android.widget.FrameLayout,java.lang.String,int,boolean);' in stanza,
            'missing Library date member keep')


def check_recording_section_roots(renderer):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', renderer))
    capture = code.partition('letmutprepared_recording_root=None;')[2].partition('crate::appearance::background')[0]
    require('section.host.present(' in capture and
            'prepared_recording_root=Some(env.new_global_ref(root)?);' in capture and
            'letview=child_at(env,root,*slot)?;' in capture and
            'letparent=parent_of(env,&view)?;ifview.is_null()||!env.is_same_object(&parent,root)?{' in capture and
            'Ok(env.new_global_ref(&view)?)' in capture,
            'missing Recording pre-style root snapshot')
    declaration = code.partition('letmutrecording_rows=')[2].partition('letmutchildren=')[0]
    require('repeat_with(||(RecordingRowSource::Managed,None)).take(rows.len())' in declaration and
            'recording_rows[ordinal-members.start].0=RecordingRowSource::Control(recording_children.len());' in code and
            'recording_rows[ordinal-members.start].0=RecordingRowSource::Editor(self.tokens[index]);' in code,
            'missing Recording ordinal ownership')
    verify = code.partition('fncheck_rows(')[2].partition('structCompressionSurface')[0]
    require('env.is_same_object(root,self.root.as_obj())?' in verify and
            'RecordingRowSource::Control(slot)=>(child_at(env,root,*slot)?,root)' in verify and
            'window.fields.get(token)' in verify and
            '!env.is_same_object(&view,saved.as_obj())?||!env.is_same_object(&actual,parent)?' in verify,
            'missing Recording retained identity check')
    read = code.partition("pubfnrecording_section_roots<'local>")[2].partition("pubfncompression_text_surface<'local>")[0]
    require('!self.callbacks.rows_committed.get()' in read and '!Rc::ptr_eq(&receipt.page,&self.page)' in read and
            '!env.is_same_object(output,receipt.output.as_obj())?' in read and
            read.count('receipt.check_rows(env,self,host)?;') == 2 and
            'receipt.words[5].checked_add(1)' in read and
            'env.new_object_array(len,jni_str!("android/view/View"),JObject::null())?' in read and
            'views.set_element(env,0,receipt.root.as_obj())?;' in read and
            'views.set_element(env,i+1,view.as_obj())?' in read,
            'missing Recording current root read')
    final = code.partition('ifstarts.is_empty(){output.set_region')[2].partition('Ok(output)')[0]
    require('receipt.check_rows(env,self,host)?;' in final and
            final.index('receipt.check_rows(env,self,host)?;') < final.index('self.callbacks.rows_committed.set(true);') <
            final.index('*self.recording_section.borrow_mut()=prepared_recording_section;'),
            'missing Recording checked publication')


def check_editor_mount(renderer):
    # Rust owns this lookup, not a DEX caller. Check its place in the real editor loop.
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', renderer))
    loop = code.partition('for(index,bounds,in_recording)ineditors{')[2].partition('letretired:')[0]
    call = ('env.call_method(self.typography.as_obj(),jni_str!("bindSettingsEditor"),'
            'jni_sig!("(Landroid/widget/EditText;I)V"),'
            '&[JValue::Object(self.fields[&token].view()),(theme.accentasi32).into()])?;')
    require('self.fields.insert(token,field);}ifself.page.route=="settings"{' + call +
            '}crate::appearance::style_control(env,self.fields[&token].view(),' in loop and
            code.count('jni_str!("bindSettingsEditor")') == 1 and SETTINGS_APPEARANCE[1:-1] not in code,
            'missing or misplaced settings editor binding')
    prefix = code.partition('for&(index,_,in_recording)in&editors{')[2].partition('present_main(&mutself.host,')[0]
    require('letwanted=ifin_recording{section.field_pane.as_obj()}else{self.fields_host.as_obj()};' in prefix and
            'letactual=parent_of(env,field.view())?;if!env.is_same_object(&actual,wanted)?{' in prefix and
            'returnErr(WindowError::Invalid("Recordingeditorparentchanged"));' in prefix and
            'let(field_parent,bounds)=ifin_recording{' in loop and
            'section.field_pane.as_obj(),IRect::new(' in loop and
            '}else{(self.fields_host.as_obj(),bounds)};' in loop and
            'field.update(env,&declaration)?;bind_child_bounds(env,field_parent,field.view(),bounds)?;' in loop and
            'letfield=self.bridge.mount(env,field_parent,&node,move|edit|{' in loop,
            'missing Recording editor parent binding')



def check_static_lookups(renderer):
    calls = rust_static_lookups(re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', renderer))
    for owner in (SELECTOR_SLOTS,):
        for name, sig in CURRENT_MANAGED[owner].items():
            require((owner[1:-1], name, sig) in calls, f'missing Rust static lookup {owner}.{name}{sig}')


def check_selector_aggregate(inputs, path):
    require({p for p in inputs if p.stem == path.stem} == {path}, 'missing or shadowed ReverbWindowBindings')
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    require('privatefinalintselectorTag;' in code and 'ButtonPresentationbuttons,intselectorTag){' in code
            and 'this.selectorTag=selectorTag;' in code, 'wrong configured selector tag')


def check_selector_sources(inputs, root):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    port = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'NativeSettingsSelectorSlots.kt'
    def code(path, *edges):
        text = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
        for edge in edges:
            require(edge in text, f'disconnected selector {path.name}: {edge}')
    require({p for p in inputs if p.stem == port.stem} == {port}, 'missing selected NativeSettingsSelectorSlots or shadow')
    for name in ('NativeSettingsScreen', 'NativeScreen', 'NativeReverbWindow', 'ReverbWindowBootstrap'):
        require(app / (name + '.kt') in inputs, f'missing selected selector caller {name}')
    code(port, 'packageapp.smallthingz.nativecomponents.reverb', 'interfaceSelectorActionItem:PhysicalActionItem',
         'layer.setTag(selectorResources.selectorTag,this)', 'layer?.setTag(selectorResources.selectorTag,null)',
         'for((id,keys)inselectorResources.sectionOptions)', 'section.bind(items[first],options,dark,interactive)',
         'valkey=tileBufferIds.first()', 'valpair=options.size==2&&options.indices.all{options[it].id==tileBufferIds[it]',
         'options[it].tileBuffer==options.first().tileBuffer', 'if(!pair||(previous!=null&&(previous.parent!==tileLayer||previous.tileBuffer!=options.first().tileBuffer))){sections.remove(key)?.retire()}',
         'if(pair){valsection=sections.getOrPut(key)', 'section.bind(null,options,dark,interactive)',
         '@JvmStaticfunmeasure(layer:FrameLayout,id:String,width:Int,rtl:Boolean,selectorTag:Int):IntArray='
         '(layer.getTag(selectorTag)as?NativeSettingsSelectorSlots)?.sections?.get(id)?.geometry(width,rtl)?:IntArray(0)')
    code(app / 'NativeScreen.kt', 'PhysicalActionItem,SelectorActionItem')
    code(app / 'NativeSettingsScreen.kt', ':SelectorBufferAdmission{')
    code(app / 'ReverbWindowBootstrap.kt', 'selectors=NativeSettingsSelectorResources(selectorTag=R.id.native_settings_selectors,',
         'systemIcon=R.drawable.reverb_theme_system,lightIcon=R.drawable.reverb_theme_light,darkIcon=R.drawable.reverb_theme_dark,',
         'themeOptionIds=Collections.unmodifiableList(AppThemeMode.entries.map{"option.theme.$it"})',
         'bindings=ReverbWindowBindings(reverbTypography,reverbSwitchBinding,clearanceDialResources,buttons,R.id.native_settings_selectors,)')
    code(app / 'NativeReverbWindow.kt', 'settingsSelectorSlots=NativeSettingsSelectorSlots(settingsGeometry.selectors,reverbSettingsSelectorResources){',
         'previewSelectors=if(route=="settings")NativeSettingsSelectorSlots(settingsGeometry.selectors,reverbSettingsSelectorResources)elsenull',
         'settingsSelectorSlots.prepare(layer,items,dark,', 'previewSelectors?.prepare(fields,visual.items,dark,interactive=false,tileLayer=previewTileSection.fieldPane)')
    rust = root / RENDERER_SRC
    code(rust / 'window.rs', 'letselector_tag=env.get_field(bindings,jni_str!("selectorTag"),jni_sig!("I"))?.i()?;',
         'typography,switch_binding,clearance,buttons,selector_tag,',
         'crate::settings_selectors::fit(&self.page,&mutscene,bottom,|id,width|{letid=env.new_string(id)?;'
         'letresult=env.call_static_method(jni_str!("' + SELECTOR_SLOTS[1:-1] + '"),jni_str!("measure"),'
         'jni_sig!("(Landroid/widget/FrameLayout;Ljava/lang/String;IZI)[I"),&[self.fields_host.as_obj().into(),(&id).into(),width.into(),rtl.into(),self.selector_tag.into()])?.l()?;'
         'letarray=env.cast_local::<jni::objects::JIntArray>(result)?;letmutsizes=vec![0;array.len(env)?];'
         'if!sizes.is_empty(){env.get_int_array_region(&array,0,&mutsizes)?;}Ok(sizes)')
    code(rust / 'settings_selectors.rs', 'for(id,count)in[("theme",3),("choice.mode",2)]', 'letsizes=measure(id,scene.width)?;',
         'pair[0].id=="tile.buffer.ONE_SHOT"&&pair[1].id=="tile.buffer.LOOPING"', 'letsizes=measure("tile.buffer.ONE_SHOT",right-left-padding*2)?;')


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
        if owner == RENDERER and name == 'compressionTextSurface':
            require(args[2:] == ['jlong', 'JIntArray', 'jint'] and result == 'jobject', 'incompatible Rust compression surface arguments')
            descriptors[name] = CURRENT_METHODS[name]
            continue
        if owner == RENDERER and name == 'recordingSectionRoots':
            require(args[2:] == ['jlong', 'JIntArray'] and result == 'jobject', 'incompatible Rust Recording roots arguments')
            descriptors[name] = CURRENT_METHODS[name]
            continue
        if owner == RENDERER and name == 'recordingSectionPalette':
            require(args[2:] == ['jlong', 'JObject', 'JIntArray', 'jint', 'jlong', 'jfloat', 'jboolean', 'jint', 'jint', 'JIntArray'],
                    'incompatible Rust Recording palette arguments')
            descriptors[name] = '(J' + FRAME + '[IIJFZII[I)' + types.get(result, '?')
            continue
        if owner == RENDERER and name == 'attachSettingsRecordingSection':
            require(args[2:] == ['jlong', 'JObject', 'JObject', 'JObject'], 'incompatible Rust Recording attachment arguments')
            descriptors[name] = '(J' + FRAME * 3 + ')' + types.get(result, '?')
            continue
        if owner == RENDERER and name == 'attachSettingsTileSection':
            require(args[2:] == ['jlong', 'JObject', 'JObject'], 'incompatible Rust tile attachment arguments')
            descriptors[name] = '(JLandroid/widget/FrameLayout;Landroid/widget/FrameLayout;)' + types.get(result, '?')
            continue
        parameters = args[2:]
        if owner == QUICK_LAYOUT and name == 'measure':
            require(parameters[-2:] == ['JObject', 'JIntArray'], 'wrong Rust Quick Tile receiver or output')
            parameters[-2] = QUICK_RECEIVER
        if owner == LIBRARY_WINDOW and name == 'presentWithTrim':
            require(parameters[-1:] == ['JObject'], 'wrong Rust presentation metric receiver')
            parameters = parameters[:-1] + [TRIM_METRICS]
        descriptors[name] = '(' + ''.join(arg if arg in (TRIM_METRICS, QUICK_RECEIVER) else types.get(arg, '?') for arg in parameters) + ')' + types.get(result, '?')
    require(descriptors == expected, f'incompatible Rust signatures for {owner}: {descriptors}')


def check_home_input_sources(inputs, root, window):
    controller = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeHomeRangeInput.kt')
    view = range_view_source(root)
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
    require(declared_package(view.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'classNativeLibraryRangeView(' in physical and
            re.search(r'\):View\(context\),(?:\w+,)*HomeRangeEndpointGeometry(?:,\w+(?:\.\w+)*)*\{', physical) and
            'overridefunendpointDragWidthPixels():Float{valcontrols=getTag(timelineControlsTagId)as?NativeHomeTimelineControls'
            'returnif(controls!=null)controls.timelineWidthPixels()elsewidth.toFloat()}' in physical,
            'missing physical Home endpoint width')
    require('importapp.smallthingz.nativecomponents.reverb.NativeHomeRangeInput' in caller and
            'valinput=NativeHomeRangeInput(view,durationSeconds,startLabelId=R.string.range_start_accessibility,'
            'endLabelId=R.string.range_end_accessibility,' in caller and
            'input.endpointTouch(target,end,event)' in caller and 'input.close()' in caller,
            'missing selected Home input caller')


def check_home_body_renderer(selected, root):
    java = root / SUPPLIER_ROOT / 'java' / (HOME_BODY[1:-1] + '.java')
    require({p for p in selected if p.stem == java.stem} == {java}, 'missing or shadowed selected HomeRangeBackBody.java')
    pose = java.with_name('HomeRangePose.java')
    require({p for p in selected if p.stem == pose.stem} == {pose}, 'missing or shadowed HomeRangePose.java')
    pose_text = pose.read_text()
    require(declared_package(pose_text) == 'app.smallthingz.nativecomponents.reverb' and
            'final class HomeRangePose' in pose_text and 'static boolean write(float[] out' in pose_text,
            'wrong selected Home pose source')
    code = java.read_text()
    check_supplier_source(code, HOME_BODY)
    compact = lambda text: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', text))
    source = compact(code)
    require('body.handle=open(coarse,detail,start,end,width,height,density,bodyColor,trackColor,emphasisColor,coarseBuilt,detailBuilt,detailAvailable,coarseFront,detailFront,phase);' in source and
            'if(body.sample(initialMorph))returnbody;' in source and
            '@NullablestaticHomeRangeBackBodyacquire(@Nullablefloat[]coarse,@Nullablefloat[]detail,floatstart,floatend,intwidth,intheight,floatdensity,intbodyColor,inttrackColor,intemphasisColor,intdetailBuilt,floatinitialMorph)' in source and
            'lastMorph=Float.NaN;longid=handle;intkind=paint(id,morph,amplitudes);' in source and
            'if(id==0||handle!=id||kind<1||kind>amplitudes.length+2)returnfalse;painter.prepare(kind,amplitudes);lastMorph=morph;' in source and
            'painter.draw(canvas,destination,morph,coarseFront,detailFront);returnhandle==id;' in source and
            not any(old in source for old in ('Bitmap', 'ByteBuffer', 'copyPixelsFromBuffer')) and
            'if(id!=0)drop(id);' in source, 'disconnected Home body lease')
    directory = root / RENDERER_SRC
    require('modhome_back_body;' in compact((directory / 'range.rs').read_text()), 'missing renderer body module')
    rust = (directory / 'range/home_back_body.rs').read_text()
    check_rust_signatures(rust, HOME_BODY, HOME_BODY_ABI, 'open|paint|drop')
    require('coarse_built<0||detail_built<0' in compact(rust) and
            'coarse_builtasusize>n||detail_builtasusize>m' in compact(rust) and
            '(!detail_available&&detail_built!=0)' in compact(rust) and
            'ProgressiveWaveformData::new(a,coarse_built,b,detail_built,detail_available)' in compact(rust) and
            'visible_coarse_fraction:coarse_front,visible_detail_fraction:detail_front,' in compact(rust) and
            'wobble_phase_seconds:phase' in compact(rust),
            'disconnected Home body accepted progressive frame')
    native = compact(rust)
    require('ifoutput.len(env)?!=512{returnOk(0);}' in native and
            'letkind={letOk(mutfrozen)=owner.try_borrow_mut()else{returnOk(0)};frozen.prepare(morph,&mutamplitudes)};' in native and
            'ifkind>2{output.set_region(env,0,&amplitudes[..(kind-2)asusize])?;}' in native and
            'map.get(&id).is_some_and(|v|Rc::ptr_eq(v,&owner))' in native and
            'Ok(ifcurrent{kind}else{0})' in native and
            'PreparedWaveform::Empty=>1,PreparedWaveform::Blob=>2,' in native and
            'out[..n].copy_from_slice(amplitudes);nasi32+2' in native and
            not any(old in native for old in ('Surface', 'NewDirectByteBuffer', 'self.body.draw(')),
            'disconnected Home contour copy-out')
    painter = java.with_name('HomeRangeBodyPainter.java')
    require({p for p in selected if p.stem == painter.stem} == {painter},
            'missing or shadowed HomeRangeBodyPainter.java')
    paint = compact(painter.read_text())
    require(declared_package(painter.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'finalclassHomeRangeBodyPainter' in paint and
            'privatefinalPaintpaint=newPaint(Paint.ANTI_ALIAS_FLAG|Paint.DITHER_FLAG|Paint.FILTER_BITMAP_FLAG);' in paint and
            'privatefinalPathpath=newPath();' in paint and
            'path.rewind();for(inti=0;i<n;++i){floatx=width*i/denominator,y=center-amplitudes[offset+i];' in paint and
            'for(inti=n-1;i>=0;--i)path.lineTo(width*i/denominator,center+amplitudes[offset+i]);path.close();' in paint and
            'if(kind==1)return;' in paint and 'canvas.drawOval(0f,0f,width,height,paint);' in paint and
            not any(old in paint for old in ('Bitmap', 'ByteBuffer', 'Choreographer', 'ValueAnimator')),
            'disconnected Home Android contour painter')
    require('newint[]{alpha(body,.24f),alpha(body,.32f),alpha(body,.24f)}' in paint and
            'newint[]{alpha(body,.94f),body,alpha(body,.94f)}' in paint and
            'newint[]{alpha(Color.WHITE,.18f),Color.TRANSPARENT,alpha(body,.10f)}' in paint and
            'floatcoarse=frozenCoarse(morph,coarseFront);' in paint and 'returnfront*smooth((morph-.56f)/.16f);' in paint and
            'floatdetail=frozenDetail(morph,coarseFront,detailFront,coarse);' in paint and 'returnMath.min(Math.min(detailFront,coarseFront)*smooth((morph-.86f)/.12f),coarse);' in paint and
            'floatfinalAlpha=fromBlob?smooth((morph-.78f)/.22f):1f;' in paint and
            'alpha(track,fromBlob?.10f*smooth((morph-.06f)/.82f):.10f)' in paint and
            'canvas.clipRect(Math.max(builtRight,0f),0f,width,height);if(fromBlob){solid(body);canvas.drawPath(path,paint);}elseshader(canvas,unresolved,1f);' in paint and
            'if(builtRight>0f&&finalAlpha>.01f)' in paint and
            'canvas.clipRect(width*start,0f,width*end,height);shader(canvas,selected,finalAlpha);shader(canvas,light,finalAlpha);' in paint and
            'paint.setAlpha(shaderAlpha(alpha));' in paint and
            'return(int)Math.rint(fraction*255f);' in paint and
            '(color&0x00ffffff)|(Math.round(fraction*255f)<<24)' in paint,
            'disconnected Home Android material')
    require('finally{restore(canvas,selectedSave,selectedFailure);}' in paint and
            paint.count('finally{restore(canvas,save,failure);}') == 4 and
            'if(primary==null)throwcleanup;if(primary!=cleanup)primary.addSuppressed(cleanup);' in paint,
            'disconnected Home Canvas failure restoration')
    require('if(!validLive(next,words))returnfalse;' in paint and
            'next<1||next>514||words==null||words.length!=519' in paint and
            'for(inti=0;i<7;++i)if(!Float.isFinite(words[i]))returnfalse;' in paint and
            'for(inti=0;i<count;++i)if(!Float.isFinite(words[i+7]))returnfalse;' in paint and
            'preparePath(next,words,7);visibleCoarse=words[0];visibleDetail=words[1];frameMorph=words[2];frameFromBlob=words[3]!=0f;' in paint and
            'newint[]{alpha(body,.08f),alpha(body,.14f),alpha(body,.08f)}' in paint and
            'stroke(canvas,fromBlob?Color.TRANSPARENT:alpha(body,.08f),density);' in paint and
            'if(kind!=1)drawLocal(canvas,frameMorph,visibleCoarse,visibleDetail,frameFromBlob);' in paint and
            'Picturepicture=newPicture();Canvascanvas=picture.beginRecording((int)width,(int)height);' in paint and
            'try{drawLive(canvas);}' in paint and 'picture.endRecording();' in paint and
            'if(failure==null)throwcleanup;if(failure!=cleanup)failure.addSuppressed(cleanup);' in paint and
            'picture.draw(canvas);' in paint and
            'if(kind<3||fromBlob||density>height)returnfalse;' in paint and
            'if(coarse>=.002f&&coarse<=.998f)returnfalse;' in paint and
            'return!(detailAvailable&&detail>=.002f&&detail<=.998f&&coarse>.95f);' in paint,
            'disconnected live waveform Android material or recording')


def check_home_transition_sources(inputs, root, window):
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    opening, motion = (supplier / (n + '.kt') for n in ('NativeHomeRangeOpening', 'NativeHomeRangeBackMotion'))
    back = supplier / 'NativeHomeRangeBack.kt'
    geometry = supplier / 'HomeRangeRootGeometry.kt'
    measured = supplier / 'NativeMeasuredBlob.kt'
    blob, home, content = (window.with_name(n + '.kt') for n in
        ('NativeBlobBinding', 'NativeHomeScreen', 'NativeHomeRangeContent'))
    activity = root / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt'
    view = range_view_source(root)
    for path in (opening, motion, back, geometry, measured, blob, home, content, view, window, activity):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def edges(path, *expected):
        text = code(path)
        for edge in expected:
            require(edge in text, f'missing transition edge in {path.name}: {edge}')

    for path in (opening, motion, back, geometry):
        require(declared_package(path.read_text()) == 'app.smallthingz.nativecomponents.reverb', f'wrong transition package {path.name}')
    edges(opening, 'dataclassNativeHomeRangeSource(', 'classNativeHomeRangeOpening(', 'host.overlay.add(shape)',
          'host?.overlay?.remove(shape)')
    edges(blob, 'importapp.smallthingz.nativecomponents.reverb.NativeHomeRangeSource',
          'valradius=blob.measuredBaseRadius()', 'returnNativeHomeRangeSource(cx,cy,radius,blob.windowToken,geometry)')
    edges(home, 'valopeningSource=if(full)nullelseblob.captureOpeningSource()', 'end,full,openingSource)',
          'if(!full)openRangeContent(next)', 'content.openFrom(d.openingSource)', 'returncontent.prepareRangeBack()')
    edges(content, 'importapp.smallthingz.nativecomponents.reverb.NativeHomeRangeOpening',
          'valopening=NativeHomeRangeOpening(view,::readIfMeasured,view::homeOpeningMorph)', 'openingSource=sourceopening.prepare(source)',
          'if(!opening.readyToSample())return', 'if(current()){coarse=first')
    require(re.search(r'^import app\.smallthingz\.nativecomponents\.reverb\.NativeHomeRangeBack\s*$', activity.read_text(), re.M), 'missing transition edge: MainActivity Back owner')
    edges(activity, 'homeRangeBack=NativeHomeRangeBack(root,renderer::mountedHomeRange,home::beginRangeBack,'
          'home::cancelRangeBack,home::commitRangeBack,home::closeRangeWithoutMotion,home::acquireRangeBackBody)', 'release{homeRangeBack?.clear()}')
    edges(window, 'funmountedHomeRange():Pair<String,NativeLibraryRangeView>?', 'view.parent!==fieldsHost',
          'items.none{it.kind=="library-range"&&it.id==id&&it.enabled})returnnullreturnidtoview')
    edges(back, 'classNativeHomeRangeBack(',
          'valmotion=NativeHomeRangeBackMotion(host)', 'if(active!=null)motion.progress(raw)',
          'motion.cancel{rollingBack=null}', 'valcommitted=motion.commit{', 'if(!committed&&active===expected)revoke()')
    edges(motion, 'classNativeHomeRangeBackMotion(', 'host.overlay.add(next)', 'host.overlay.remove(current)',
          'current.body.layer.close()')

    edges(activity, 'privatevarrangeGeometryRoot:FrameLayout?=null',
          'NativeBlobBinding(this){rangeGeometryRoot}', 'rangeGeometryRoot=outersetContentView(outer)')
    edges(blob, 'valroot=geometryRoot()valcapturedGeometry=root?.let{HomeRangeRootGeometry.Capture.from(blob,it)}',
          'valgeometry=capturedGeometry.takeIf{geometryRoot()===root&&it?.window==blob.windowToken}')
    edges(measured, 'funmeasuredBaseRadiusFraction():Float{ReverbNativeLibraries.loadRenderer()'
          'returnNativeMeasuredBlobRust.baseRadius(1f,compact,visuallyEnabled,activity)}')
    edges(geometry, 'valfraction=blob.measuredBaseRadiusFraction()',
          'valdiameter=minOf(bounds.width(),bounds.height())*2f*fraction',
          'node.matrix.mapRect(bounds)bounds.offset(node.left.toFloat()-parent.scrollX.toFloat(),'
          'node.top.toFloat()-parent.scrollY.toFloat())',
          'if(!descendant(host,root)||!mapBounds(view,root,target)||!toRoot(view,host,localToHost)||!localToHost.invert(inverse))returnfalse',
          'localToHost.postTranslate(host.scrollX.toFloat(),host.scrollY.toFloat())',
          'returnHomeRangePose.write(pose,source.diameter,source.x,source.y,target.left,target.top,target.right,target.bottom,morph)',
          'canvas.concat(localToHost)canvas.translate(pose[2],pose[3])canvas.scale(pose[0],pose[1],localBounds.width()*.5f,localBounds.height()*.5f)')
    require(not any(x in code(geometry) for x in ('getGlobalVisibleRect', 'getLocationInWindow', 'Choreographer', 'ValueAnimator', 'Bitmap', 'clipRect')),
            'missing transition edge: root geometry invents window/clip/frame/pixel owner')
    edges(motion, 'if(lease.rootPose&&(!next.prepareFrozen(homeRangeBackMorph(next.visual))||!attached()||frame!=null))',
          'valcaptured=source.rootGeometry?:returnfalsereturnfrozenPose?.prepare(view,host,captured,morph)==true',
          'if(frame!==this||bodyEpoch!=epoch)return'
          'if(!available()){bodyFailed(this,epoch);return}valpose=checkNotNull(frozenPose)',
          'pose.apply(canvas)body.layer.draw(canvas,pose.localBounds,morph,0f,0f,view.width*.5f,view.height.toFloat(),liveAlpha)',
          'homeBackCleanup(primary){canvas.restoreToCount(saved)}?.let{throwit}', 'if(!drawn)bodyFailed(this,epoch)return')

    # A Picture fallback still exists for ordinary Views. Check the actual Home branch,
    # not a class-wide ban or a synthetic caller that can acquire an unrelated lease.
    def method(path, name, depth=4):
        indent = ' ' * depth
        source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text())
        block = re.search('^' + indent + r'(?:(?:internal|private|override) )*fun ' + name +
                          r'\(.*?^' + indent + r'\}', source, re.S | re.M)
        require(block, f'missing Home body method {path.name}:{name}')
        return re.sub(r'\s+', '', block[0])

    def body_edges(path, name, *required, depth=4):
        body = method(path, name, depth)
        for edge in required:
            require(edge in body, f'missing Home body edge {path.name}:{name}: {edge}')
        return body

    route = body_edges(back, 'acquire', 'valsource=beginRangeBack(id)', 'if(!current())returnAcquisition.REVOKED',
        'started=if(viewisNativeLibraryRangeView){motion.startBody(view,id,source,raw,::current){initial->'
        'acquireRangeBody?.invoke(id,view,source,initial)}}elsemotion.start(view,source,raw)'
        'if(!started)returnAcquisition.UNAVAILABLE')
    body_edges(home, 'acquireRangeBackBody', 'd.openingSource!==source)returnnull',
               'returncontent.acquireRangeBackBody(view,source,raw){draft===d&&d.content===content&&d.closingInteractively}')
    take = body_edges(content, 'acquireRangeBackBody', 'valinterrupted=opening.takeBodyForBack(source)',
        'if(interrupted==null&&view.alpha!=1f)returnnull',
        'vallease=interrupted?:run{valbody=view.acquireHomeRangeBackBody(homeRangeBackMorph(1f-raw))?:returnnull',
        'HomeRangeBackLease(1f,object:HomeRangeBackLayer', '=body.draw(canvas,bounds,morph)', 'funclose()=body.close()',
        'if(!delivered)closePreservingPrimaryFailure(primary){lease.layer.close()}')
    edges(view, 'internalfunacquireHomeRangeBackBody(initialMorph:Float):HomeRangeBackBody?=acquireDrawnBody(null,initialMorph)')
    body_edges(view, 'acquireDrawnBody', 'if(closed||libraryDisplayBound||width<=0||height<=0)returnnull',
        'valheld=HomeRangeBackBody.acquireFrame(drawn.coarse,drawn.detail,drawn.start,drawn.end,drawn.width,drawn.height,drawn.density,drawn.primary,drawn.track,drawn.emphasis,drawn.coarseBuilt,drawn.detailBuilt,drawn.available,drawn.coarseFront,drawn.detailFront,drawn.phase,initialMorph)?:returnnull')
    body_edges(view, 'acquireDrawnBody', 'if(!drawn.valid||drawn.opening!==expectedOpening||',
        '!closed&&drawn.valid&&homeDrawn===drawn&&drawn.serial==serial')
    body_edges(view, 'paintBody', 'if(drawn!=null&&drawn.opening===owner)drawn.valid=false',
        'if(picture!=null)HomeRangeBodyPainter.replay(canvas,picture)elsepainter.drawLive(canvas)')
    body_edges(view, 'recordHomeDraw',
        'if(libraryDisplayBound||openingOwner!=null||alpha!=1f||(homeProgress&&homeMorph!=1f))return',
        'recordDrawnBody(w,h,density,null,1f,1f)')
    body_edges(view, 'recordDrawnBody',
        'drawn.primary=libraryPrimarydrawn.track=libraryTrackdrawn.emphasis=libraryEmphasisdrawn.valid=true')
    ready = body_edges(opening, 'readyToSample',
        'valview=targetas?NativeLibraryRangeView?:returntrue',
        'valcaptured=source.rootGeometry?:returntruevalhost=captured.rootas?ViewGroup?:returntrue',
        'valshape=Material(source,host,view)',
        'next.duration=760Lnext.interpolator=PathInterpolator(.4f,0f,.2f,1f)',
        'shape.visual=visualpublishMorph(homeRangeBackMorph(visual))',
        'if(!ready&&visual>=.96f){ready=truerequestSamples()}',
        'if(body===shape)homeBackCleanup(failure){cancel()}throwfailure')
    require(not any(x in code(opening) for x in ('drawShape', 'openingVisual', 'FloatArray(', 'Color.WHITE', 'colorAccent', 'samplesAvailable')),
            'obsolete Home body standalone contour or palette')
    edges(opening, 'valblockingget()=pending!=null||(body?.visual?:1f)<.98f')
    transferred = body_edges(opening, 'takeBodyForBack', 'valshape=body?:returnnull',
        'vallease=shape.view.takeHomeOpeningBody(shape)?:returnnull',
        'cancel()delivered=truereturnlease',
        'if(!delivered)homeBackCleanup(primary){lease.layer.close()}')
    body_edges(opening, 'cancel', 'valshape=body?:return', 'shape.view.releaseHomeOpening(shape)',
        'animation=nullbody=nulllayer=null', 'host?.overlay?.remove(shape)')
    body_edges(opening, 'decline', 'if(body!==shape)returnvalhandBack=!readyready=truecancel()if(handBack)requestSamples()')
    overlay = body_edges(opening, 'draw', 'if(!pose.prepare(view,host,captured,morph)){if(body===this&&visual==a)decline(this)return}',
        'pose.apply(canvas)view.drawHomeOpeningBody(canvas,this,a,morph,w,h,density)',
        'canvas.restoreToCount(saved)',
        'if(body!==this||visual!=a||stamp==-2L)returnif(stamp<0)decline(this)elseview.commitHomeOpeningDraw(this,a,morph,stamp,w,h,density)',
        'if(body!==this||drawing)return', 'finally{drawing=false}', depth=8)
    require(overlay.index('canvas.restoreToCount(saved)') < overlay.index('commitHomeOpeningDraw('),
            'Home body receipt precedes Canvas restore')
    body_edges(view, 'drawHomeOpeningBody', 'openingOwner!==owner||!homeProgress||homeMorph!=morph',
        'valpainted=paintBody(canvas,w,h,density,pass,owner)',
        'if(drawingBody)return-2L', 'if(!currentBody(pass,w,h,density))return-2L', 'homeMorph!=morph)return-2Lreturnif(painted)passelse-1L', 'finally{drawingBody=false}')
    body_edges(view, 'commitHomeOpeningDraw', 'openingOwner!==owner||!currentBody(pass,w,h,density)',
        'recordDrawnBody(w,h,density,owner,visual,morph)')
    body_edges(view, 'takeHomeOpeningBody', 'if(!drawn.valid||drawn.opening!==owner||openingOwner!==owner)returnnull',
        'valvisual=drawn.visualvalmorph=drawn.morphvalheld=acquireDrawnBody(owner,morph)?:returnnull',
        'returnHomeRangeBackLease(visual,object:HomeRangeBackLayer', '},morph,rootPose=true)')
    start = body_edges(motion, 'startBody', 'old?.body!=null&&old.view===view&&old.draft==draft&&old.source===source',
        'heldVisual=old.visualopenVisual=maxOf(old.body.visual,heldVisual)heldLiveAlpha=old.liveAlphareturntrue', 'vallease=acquire(nextAnchor)?:returnfalse',
        'Waveform(view,source,null,lease,draft)', 'next.applyVisual(lease.visual*(1f-nextAnchor))')
    edges(motion, 'funhomeRangeBackMorph(visual:Float):Float=((visual-.07f)/(1f-.07f)).coerceIn(0f,1f)')
    body_edges(motion, 'settleBody', 'homeBackCleanup(failure){reportBodyFailure(epoch)}throwfailure}',
               'if(bodyEpoch==epoch&&frame==null)complete()')
    draw = body_edges(motion, 'draw', 'view.getLocationInWindow(target)',
        'valmorph=if(body.isMaterial&&visual==body.visual)body.materialMorphelsehomeRangeBackMorph(visual)',
        'if(!body.layer.draw(canvas,rect,morph,cx,cy,w,height,liveAlpha)){bodyFailed(this,epoch)}', depth=8)
    branch, separator, _ = draw.partition('canvas.drawPicture(')
    require(separator and 'if(body!=null){' in branch and 'throwfailure}return}host.getLocationInWindow(origin)view.getLocationInWindow(target)' in branch and
            all('Picture(' not in body and 'drawPicture(' not in body for body in (route, take, transferred, start)),
            'Home body must not substitute Picture')



def check_onboarding_back_sources(inputs, root, *, java=False):
    supplier = root / SUPPLIER_ROOT
    pkg = SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    back = supplier / 'kotlin' / pkg / 'NativeOnboardingBack.kt'
    text, layers = (supplier / 'java' / pkg / (name + '.java') for name in
                    ('NativeOnboardingPreviewText', 'NativeOnboardingPreviewLayers'))
    def origins(path):
        return {p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')}
    def selected(path, *edges):
        require(origins(path) == {path}, f'missing or shadowed back-preview source: {path.name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
        for edge in edges:
            require(edge in code, f'disconnected back-preview edge in {path.name}: {edge}')
        return code
    for path in (back, text, layers):
        require(origins(path) <= {path}, f'retired or shadowed back-preview owner: {path.name}')
    if java:
        selected(text, 'packageapp.smallthingz.nativecomponents.reverb;', 'publicvoidbind(FrameLayoutcontent){bindChildren(content);}',
                 'if(child.getClass()==TextView.class)child.setAccessibilityDelegate(this);',
                 'super.onInitializeAccessibilityNodeInfo(host,info);NativeOnboardingPreviewLayerslayers=projection.current();'
                 'if(layers==null)return;Rectexposed=visibleParagraph((TextView)host,layers);info.setBoundsInScreen(exposed);')
        selected(layers, 'packageapp.smallthingz.nativecomponents.reverb;', 'publicfinalViewpreview,viewport,foreground;',
                 'this.preview=Objects.requireNonNull(preview,"preview");this.viewport=Objects.requireNonNull(viewport,"viewport");'
                 'this.foreground=Objects.requireNonNull(foreground,"foreground");')
        return
    selected(back, 'packageapp.smallthingz.nativecomponents.reverb', 'classNativeOnboardingBack(',
             'gesture.viewport.showBackPhase(gesture.phase,value)', 'gesture.viewport.endBackPhase(gesture.phase,page)')
    selected(main / 'MainActivity.kt', 'onboardingBack=NativeOnboardingBack(screen,renderer::mountedOnboardingPager)',
             'BackTarget.ONBOARDING->onboardingBack?.progress(backEvent)', 'release{onboardingBack?.clear()}')
    # Inspect the mounted provider body, not the concrete (covariant) return descriptor.
    window = selected(app / 'NativeReverbWindow.kt')
    provider = window.partition('funmountedOnboardingPager()')[2].partition('=')[2]
    require(provider.startswith('onboardingHost?.takeIf{started&&!closed&&!awaitingPage&&!showingAbout&&route=="onboarding"&&sheet==null&&'
                                'hasHostArea()&&it.isAttachedToWindow&&it.isShown&&it.hasWindowFocus()&&it.pager.width>0&&it.pager.height>0}'),
            'disconnected back-preview edge in mounted host provider')
    selected(app / 'NativeOnboardingScreen.kt', ':NativeScreen<NativePage>,NativeOnboardingBackOwner{',
             'backPhase===phase&&backSource()==phase.source', 'if(commit&&ownsBackPhase(phase))phase.previouselsephase.source')
    selected(back.parent / 'NativeOnboardingPagerHost.kt', 'packageapp.smallthingz.nativecomponents.reverb',
             'NativeOnboardingBackViewport,NativeOnboardingRowAccessibility.PagerHost{', 'valpreview=previous.viewportvalforeground=bodies.getOrNull(phase.source)?.viewport?:returnfalse',
             'previewLayers=NativeOnboardingPreviewLayers(preview,pager,foreground)previous.bindPreviewText()',
             'previewText=NativeOnboardingPreviewText{previewLayers?.takeIf{it.preview===viewport&&viewport.parent===pager&&viewport.isAttachedToWindow}}',
             'funbindPreviewText()=previewText.bind(content)', 'if(previewLayers?.preview===viewport)bindPreviewText()',
             'backPhase=nullpreviewLayers=null')


def check_wav_header_sources(inputs, root, *, java=False):
    owner = root / SUPPLIER_ROOT / 'java' / (SUPPLIER[1:] + 'WavEncoding.java')
    payload = owner.with_name('WavPayloadWriter.java')
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    def origins(path):
        return {p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')}
    def source(path):
        require(origins(path) == {path}, f'missing or shadowed WAV input: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def edges(code, *required):
        for edge in required:
            require(edge in code, f'disconnected WAV header edge: {edge}')

    require(origins(owner) <= {owner}, 'shadowed WAV encoding owner')
    require(origins(payload) <= {payload}, 'shadowed WAV payload owner')
    if java:
        code = source(owner)
        edges(code, 'packageapp.smallthingz.nativecomponents.reverb;', 'publicenumWavEncoding{',
              'checkedChunkSize(sampleRate,channelCount,dataSize,align,(long)sampleRate*align);returnheaderSize;',
              'longchunk=checkedChunkSize(sampleRate,channelCount,dataSize,align,byteRate);byte[]out=newbyte[headerSize];',
              'put32(out,headerSize-4,(int)dataSize);returnout;')
        body = source(payload)
        edges(body, 'packageapp.smallthingz.nativecomponents.reverb;', 'publicabstractclassWavPayloadWriter{',
              'protectedfinalvoidwritePcm(byte[]bytes,intoffset,intcount)', 'protectedfinalvoidfinishWav()',
              'writeHeader(0);', 'privatesynchronizedvoidwriteHeader(longsize)throwsIOException{'
              'ByteBufferheader=ByteBuffer.wrap(encoding.header(rate,channels,size));output.position(0);writeFully(header,',
              'while(buffer.hasRemaining()){if(output.write(buffer)<=0)thrownewIOException(failure);',
              'try{writeFully(buffer,"FailedtowriteWAVdata");}catch(Throwableprimary){'
              'if(payloadWriteFailure==null)payloadWriteFailure=primary;throwprimary;}digest.update(bytes,offset,count);',
              'if(payloadWriteFailure!=null)thrownewIOException("WAVpayloadwritefailed;preservingunverifiedstagingbyteswithoutfinalization",'
              'payloadWriteFailure);longsize=padded(totalSampleBytesWritten);',
              'writeHeader(totalSampleBytesWritten);output.truncate(encoding.headerSize+size);output.force(true);'
              '}catch(Throwableprimary){closeAfterFailure(primary);throwprimary;}output.close();}finally{closed=true;}finalizedDigest=digest.digest();')
        return
    prefs = source(main / 'RecorderPreferences.kt')
    writer = source(main / 'WavAudioFileWriter.kt')
    durable = source(main / 'DurableSaveCoordinator.kt')
    proof, _, prefix = durable.partition('privatefunmatchesPinnedWavPrefix(')
    proof = proof.partition('privatefunproveInterruptedWrite(')[2]
    # Check each use separately: the size witnesses are not interchangeable with
    # validating the bytes actually read, including the zero-declared case.
    edges(prefs, 'importapp.smallthingz.nativecomponents.reverb.WavEncoding',
          *(f'{fmt}(R.string.{label},WavEncoding.{fmt},' for fmt, label in
            [('PCM_8', 'sample_format_pcm_8'), ('PCM_16', 'sample_format_pcm_16'), ('PCM_FLOAT', 'sample_format_float_32')]))
    edges(writer, 'importapp.smallthingz.nativecomponents.reverb.WavPayloadWriter',
          'interfaceWavSeekableOutput:WavPayloadWriter.Output{overridefunposition(position:Long)'
          'overridefunwrite(buffer:ByteBuffer):Intoverridefuntruncate(size:Long)overridefunforce(metadata:Boolean)}',
          'funwrite(buffer:ByteBuffer):Int=channel.write(buffer)', '):WavSeekableOutput=openAfterWavConfigurationValidation(',
          'openWritableParcelFileDescriptor(context,target),){descriptor->ParcelFileDescriptor.AutoCloseOutputStream(descriptor)}ParcelWavSeekableOutput(stream)',
          '):WavPayloadWriter(sampleRate,channelCount,sampleFormat.wavEncoding,output,maximumFrameCount),RecordingAudioWriter{',
          'output=openWavSeekableOutput(context=context,target=target,', 'get()=expectedHeader()',
          '@Synchronizedoverridefunwrite(bytes:ByteArray,offset:Int,count:Int)=writePcm(bytes,offset,count)',
          '@Synchronizedoverridefunclose()=finishWav()',
          '=verifyWavOutputTargetAndDigest(context,target,totalFileBytesWritten,expectedHeaderBytes,payloadOffsetBytes,'
          'totalSampleBytesWritten,payloadSha256,checkCancelled=checkCancelled,)')

    checked = 'wavEncoding.validatedHeaderSize(request.sampleRate,request.channelCount,0L)'
    edges(proof, 'valheaderSize=request.sampleFormat.' + checked + 'valbodySize=proof.digest.byteCount-headerSize')
    edges(prefix, 'valheaderSize=format.' + checked + 'valbodySize=observed.byteCount-headerSize',
          'valheader=ByteArray(headerSize)', 'DataInputStream(it).readFully(header)}valdeclared=ByteBuffer.wrap(header)',
          '||!header.contentEquals(format.wavEncoding.header(request.sampleRate,request.channelCount,declared)))returnfalse')


def check_library_row_intent(inputs, root, *, java=False):
    owner = root / SUPPLIER_ROOT / 'java' / (SUPPLIER[1:] + 'LibraryRowGesture.java')
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeLibraryScreen.kt'
    matches = {p for p in inputs if p.suffix in ('.kt', '.java') and p.stem in ('LibraryRowGesture', 'NativeLibraryRowGesture')}
    require(matches <= {owner} and (not java or matches == {owner}), 'missing or shadowed row intent owner')
    path = owner if java else app
    require(path in inputs, 'missing row intent caller')
    source = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    if java:
        require('packageapp.smallthingz.nativecomponents.reverb;' in source and
                'publicenumLibraryRowGesture{' in source and
                'publicstaticLibraryRowGestureresolve(Stringvalue,booleanselecting){switch(value)' in source,
                'wrong row intent source')
        return
    # A call elsewhere (e.g. in preview or a test helper) is not the live recording handler.
    row = source.partition('isLibraryListItem.Recording->{valitem=byId.getValue(entry.recording.id)')[2].partition('if(menuKey==item.key){')[0]
    require('importapp.smallthingz.nativecomponents.reverb.LibraryRowGesture' in source and
            'add(id,record.displayName,caption,' in row and
            '{gesture->valintent=LibraryRowGesture.resolve(gesture,marked.isNotEmpty())'
            'vallive=current(menuDuringSave=intent==LibraryRowGesture.Menu)?:return@addwhen(intent){'
            'LibraryRowGesture.Toggle->toggle()LibraryRowGesture.Menu->{detailBackTarget=null;menuKey=live.key;changed()}'
            'LibraryRowGesture.Open->{openManually(live)}null->Unit' in row and
            'if(run!=null&&enabled)handlers[id]=run' in source and
            'else->handlers}returnNativePage(' in source.partition('actions=when{')[2] and
            'if(foreground())actions[id]?.let{handle->cancelOpening();handle(value)}' in source,
            'disconnected live row intent')


def check_home_timeline_sources(inputs, root):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    def selected(path, *edges):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed Home timeline source: {path.name}')
        source = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        for edge in edges:
            require(edge in code, f'missing Home timeline edge in {path.name}: {edge}')

    selected(supplier / 'NativeHomeTimelineControls.kt', 'packageapp.smallthingz.nativecomponents.reverb',
             'dataclassNativeHomeTimelineAppearance(', 'classNativeHomeTimelineControls(privatevalview:View,',
             'valwave=appearance.waveformBounds(timeline,density)place(view,wave.left,wave.top,wave.width(),wave.height())',
             'HomeRangeMath.limits(durationSeconds,editingEnd,it)', 'ReverbMaterialBinding.cachedGrain()',
             'view.removeOnAttachStateChangeListener(attachment)', 'endpoint.retire()parent.removeView(endpoint.target)parent.removeView(endpoint.label)')
    selected(app / 'NativeHomeRangeContent.kt', 'importapp.smallthingz.nativecomponents.reverb.NativeHomeTimelineControls',
             'privatevalview:NativeLibraryRangeView=NativeLibraryRangeView(context,', 'valcontrols=NativeHomeTimelineControls(view,durationSeconds,',
             'startLabelId=R.string.range_start_accessibility,endLabelId=R.string.range_end_accessibility,'
             'earlierLabelId=R.string.range_endpoint_earlier,laterLabelId=R.string.range_endpoint_later,'
             'position={end->if(end)input.endelseinput.start},selectedEnd={input.editingEnd},'
             'ready={menu->if(menu)menuInputReadyelsefineInputReady},edit=input::editEndpoint)',
             'view.setTag(R.id.native_home_timeline_controls,controls)', 'view.setTag(R.id.native_home_timeline_controls,null)', 'controls.close()')
    selected(range_view_source(root), 'classNativeLibraryRangeView')
    selected(app / 'NativeReverbWindow.kt', 'importapp.smallthingz.nativecomponents.reverb.NativeHomeTimelineAppearance',
             'if(route=="home"&&item.kind=="library-range"&&sheet==null&&!showingAbout){bindHomeRange(item,geometry,offset)',
             'valview=publishedRangeView(item.id)?:returndetachHomeRange()valcontrols=nativeHomeTimelineControls(view)',
             'valappearance=controls?.appearance?:NativeHomeTimelineAppearance()valwave=appearance.waveformBounds(timeline,parent.resources.displayMetrics.density)'
             'RangeViewSlots.mount(parent,item.id,wave.left,wave.top,wave.width(),wave.height())',
             'homeRange=viewhomeTimeline=controlscontrols?.mount(parent,timeline){target->', 'homeRange===view&&homeTimeline===controls',
             '(nativeHomeTimelineControls(viewasNativeLibraryRangeView)?.appearance?:NativeHomeTimelineAppearance()).waveformBounds(slot,view.resources.displayMetrics.density)',
             'valcontrols=homeTimelinehomeTimeline=nullcontrols?.unmount()')


def check_onboarding_pager_sources(inputs, root, *, java=False):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT
    pkg = SUPPLIER[1:-1]
    motion = supplier / 'java' / pkg / 'NativeOnboardingPagerMotion.java'
    def origins(path):
        return {p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')}
    def selected(path, *edges):
        require(origins(path) == {path}, f'missing or shadowed pager source: {path.name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
        for edge in edges:
            require(edge in code, f'missing pager edge in {path.name}: {edge}')

    require(origins(motion) <= {motion}, 'retired or shadowed pager motion')
    if java:
        selected(motion.with_name('ReverbDurationScale.java'), 'packageapp.smallthingz.nativecomponents.reverb;',
                 'staticfloatread(Contextcontext){if(Build.VERSION.SDK_INT>=33)returnValueAnimator.getDurationScale();'
                 'returnSettings.Global.getFloat(context.getContentResolver(),Settings.Global.ANIMATOR_DURATION_SCALE,1f);}')
        selected(motion.with_name('OnboardingPagerPointer.java'), 'classOnboardingPagerPointer{',
                 'if(liftedId!=id||count<2)return-1;', 'floatdelta=x-lastX;', 'returnupX-downX;')
        selected(motion.with_name('OnboardingPagerTouchInput.java'),
                 'returnusesFramework(event.getActionMasked(),event.getSource(),mouseTool);',
                 'event.getToolType(i)==MotionEvent.TOOL_TYPE_MOUSE', 'velocity.atOrigin(originX,starting);', 'event.getHistoricalX(index,h)', 'velocity.add(event.getEventTime(),point[0]);')
        selected(motion.with_name('OnboardingPagerVelocity.java'),
                 'positions[next]=rootX+offset;', 'if(age>100f||Math.abs(time-previous)>40L)break;',
                 'floatvelocity=1000f*fit.slope(used);')
        selected(motion.with_name('OnboardingPagerEdges.java'),
                 'classOnboardingPagerEdges{', 'floatused=scrollPage.consume(available);',
                 'if(owner!=generation)returnpre+used;', 'if(!fromFling&&Math.abs(remainder)>.5f)',
                 'elseif(!canvas.isHardwareAccelerated())', 'canvas.drawRenderNode(node);')
        selected(motion, 'packageapp.smallthingz.nativecomponents.reverb;', 'interfaceDeltaConsumer{floatconsume(float',
                 'publicFloatframe(longframeTimeNanos,floatdurationScale,DeltaConsumerconsumeLogicalDelta)',
                 'used=consumeLogicalDelta.consume(delta);')
        return
    kt = supplier / 'kotlin' / pkg
    selected(kt / 'NativeOnboardingPagerViewport.kt', 'packageapp.smallthingz.nativecomponents.reverb',
             'NativeOnboardingPagerReveal(this,', 'reveal.focusChanged(focused)', 'OnboardingViewport.geometry(px,w)',
             'touch.estimate(ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat())',
             'if(frameworkPointerDispatch)super.dispatchTouchEvent(event)elsedispatchPagerTouch(event)',
             'if(frameworkPointerDispatch)returnsuper.onInterceptTouchEvent(event)',
             'if(frameworkPointerDispatch)returnsuper.onTouchEvent(event)', 'touch.sample(event,index,true)', 'elseif(pointer.moved()){touch.sample(event,index,false)}',
             'if(next>=0)pointer.handOff(event.getPointerId(next),touch.x,touch.y)',
             'valphysicalVelocity=if(cancel||!pointer.canFlingAt(event.eventTime))0felse{',
             'if(rejected||abs(dx)<slop||abs(dx)<=abs(dy))returnfalse',
             'vardelta=pointer.move(touch.x,touch.y,event.eventTime)', 'elsepointer.upDistanceX(touch.x)',
             'FlingFrame(NativeOnboardingPagerMotion(delta,admitted,sign<0),edgeStart)',
             'returndirection*edges.scroll(direction*deltaPx,true)', 'if(dragging&&delta!=0f&&childCount>1)edges.scroll(delta,false)',
             'returndirection*consumeLogicalDelta(direction*delta)', 'overridefundraw(canvas:Canvas)=edges.draw(canvas)',
             'if(fling!==this)returnvalresidual=motion.frame(frameTimeNanos,ReverbDurationScale.read(this@NativeOnboardingPagerViewport.context),this)if(fling!==this)return',
             'position=(before+applied).toFloat()/widthupdate()', 'if(residual==null)schedule()else{fling=nulledges.finishFling(edgeStart,residual)publishPosition()}',
             'current.onPosition(nextPage,offset,nextMoving,nextVisible,target)', 'model=nullpointer.end()reveal.cancel()stopAnimation()',
             'current.onPosition(page,position-page,false,false,page)')
    selected(kt / 'NativeOnboardingLoading.kt', 'internalclassNativeOnboardingLoading{',
             'privatevarindicator:ProgressBar?=null', 'valmounted:Booleanget()=indicator!=null',
             'valspinner=indicator?:ProgressBar(layer.context).apply{',
             'tag="onboarding.loading"isIndeterminate=trueisFocusable=false',
             'importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES',
             'indeterminateTintList=ColorStateList.valueOf(NativeSurfaceMaterial.color(context,dark,NativeSurfaceMaterial.FILLED_FILL))',
             '}.also{indicator=it}ViewCompat.setStateDescription(spinner,label)',
             'if(old?.width==width&&old.height==height&&old.leftMargin==left&&old.topMargin==top)return',
             'if(spinner.parent==null)layer.addView(spinner,params)elsespinner.layoutParams=params',
             'valview=indicator?:returnindicator=null(view.parentas?ViewGroup)?.removeView(view)')
    selected(app / 'NativeReverbWindow.kt', 'privatevaronboardingLoading:NativeOnboardingLoading?=null',
             'route=="onboarding"&&onboardingLoading?.mounted!=true&&',
             'valowner=onboardingLoading?:NativeOnboardingLoading().also{onboardingLoading=it}owner.place(layer,item.label,bounds,offset,dark)',
             'valowner=onboardingLoading?:returnonboardingLoading=nullowner.clear()')
    selected(kt / 'NativeOnboardingPagerReveal.kt', 'packageapp.smallthingz.nativecomponents.reverb',
             'classNativeOnboardingPagerReveal(', 'valdistance=onboardingRevealDistance(')
    selected(kt / 'NativeOnboardingPagerModel.kt', 'classNativeOnboardingPagerModel<P:Any,I:PhysicalActionItem>', 'valpages:List<P>', 'valfooter:List<I>', 'NativeOnboardingPagerViewportModel{', 'get()=pages.lastIndex')
    selected(kt / 'NativeOnboardingPagerHost.kt', 'valpager=NativeOnboardingPagerViewport(context)',
             'pager.bind(next.copy(onPosition={page,offset,moving,visible,target->bodies.forEach{it.bindSlotInput()}'
             'next.onPosition(page,offset,moving,visible,target)}))', 'pager.retire()')
    selected(kt / 'NativeFormEntries.kt', 'classNativeFormEntries<I:ConfirmationAction,P:Any>',
             'valhandlers=if(collectActions)mutableMapOf<String,(String)->Unit>()elsenull')
    selected(app / 'NativeOnboardingScreen.kt', 'reportPage()valpublicationStep=step',
             'body(index,activity.getString(title),current,state,collectActions=index==publicationStep)',
             'returnNativeFormEntries(title,NativePage,collectActions).apply{',
             'valpager=NativeOnboardingPagerModel(bodies,footer.items,currentPage,offsetFraction,publicationStep,',
             'onPosition=position@{page,offset,inMotion,shown,target->', 'motionTarget=targetmoving=inMotion',
             'valtarget=if(visible&&moving)motionTargetelsetargetPage?:settledreturnminOf(settled,target)',
             'publishedStep=publicationStepbodyForm=forms[publicationStep]',
             'returnfooter.copy(items=bodies[publicationStep].items+footer.items,onboardingPager=pager)')
    selected(app / 'NativeReverbWindow.kt', 'NativeOnboardingPagerHost(context,dark=dark,rows=ReverbCompressionRows,'
             'typography={reverbTypography},createSlot=::createReverbOnboardingSlot,', 'mounted.bind(model,dark)')
    selected(kt / 'NativeOnboardingBodySlots.kt', 'classNativeOnboardingBodySlots<I:CompressionActionItem>',
             'valnext=items.firstOrNull{it.kind==entry.item.kind&&key(it)==key(entry.item)}',
             'if(entry.token===token&&entry.item==item&&item.enabled&&entry.mountedIn(layer)&&ownsInput())action(item.id,value)')
    selected(kt / 'NativeOnboardingPagerHost.kt', 'slots.retain(rows.items(compression?.visualPage(page)?:page))',
             'slots.place(rows.items(page),geometry,', 'placedRevision==sceneRevision&&matchesViewport()&&restore==null')


def check_onboarding_accessibility_sources(inputs, root, *, java=False):
    name = 'NativeOnboardingRowAccessibility'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    owner = root / SUPPLIER_ROOT / 'java' / (SUPPLIER[1:] + name + '.java')
    def matching(path):
        return {p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')}
    def source(path, *edges):
        require(matching(path) == {path}, f'missing or shadowed onboarding accessibility source: {path.name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
        for edge in edges:
            require(edge in code, f'missing onboarding accessibility edge in {path.name}: {edge}')
        return code

    require(matching(owner) <= {owner}, 'retired or shadowed onboarding accessibility owner')
    if java:
        source(owner, 'packageapp.smallthingz.nativecomponents.reverb;', 'extendsView.AccessibilityDelegate',
               '@OverridepublicvoidonInitializeAccessibilityNodeInfo(Viewhost,AccessibilityNodeInfoinfo){'
               'super.onInitializeAccessibilityNodeInfo(host,info);',
               'publicstaticfinalNativeOnboardingRowAccessibilityINSTANCE=newNativeOnboardingRowAccessibility();',
               'if(layerinstanceofScrollView||layerinstanceofPagerViewport)', 'if(parentinstanceofPagerHost)',
               'info.setVisibleToUser(!area.isEmpty()&&host.getLocalVisibleRect(newRect()));info.setBoundsInScreen(area.getBounds());')
        return
    window = source(app / 'NativeReverbWindow.kt', 'importapp.smallthingz.nativecomponents.reverb.' + name,
                    'NativeOnboardingPagerHost(context,dark=dark,', 'onboardingKeys=keystry{RendererBridge.presentWithCapture(',
                    '}finally{onboardingKeys=null}', 'privatefunbindActionKeys(view:View,id:String){'
                    'if(viewisandroid.widget.Button)onboardingKeys?.let{it.bind(view,"onboarding",id)'
                    'view.accessibilityDelegate=NativeOnboardingRowAccessibility.INSTANCEreturn}')
    require(window.count(name + '.INSTANCE') == 1, 'onboarding accessibility delegate outside onboarding branch')
    source(root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeOnboardingPagerHost.kt'), 'packageapp.smallthingz.nativecomponents.reverb',
           '):LinearLayout(context),NativeOnboardingBackViewport,NativeOnboardingRowAccessibility.PagerHost{',
           'valpager=NativeOnboardingPagerViewport(context)', 'addView(pager,LayoutParams(-1,0,1f))')
    source(root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeOnboardingPagerViewport.kt'),
           'classNativeOnboardingPagerViewport(context:Context):FrameLayout(context),NativeOnboardingRowAccessibility.PagerViewport{')


def check_incident_gesture_sources(inputs, root):
    pkg = 'app.smallthingz.nativecomponents.reverb'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    owner = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeIncidentGestures.kt')
    def source(path):
        require({p for p in inputs if p.suffix in ('.kt', '.java') and p.stem == path.stem} == {path},
                f'missing or shadowed incident gesture source: {path.name}')
        return re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text())

    compact = lambda s: re.sub(r'\s+', '', s)
    physical = source(owner)
    leaf = compact(physical)
    screen = app / 'NativeScreen.kt'
    model = source(screen)
    window = compact(source(app / 'NativeReverbWindow.kt'))
    require(declared_package(physical) == pkg and 'internalobjectNativeIncidentGestures{' in leaf and
            'internalinterfaceIncidentGestureItem{valid:Stringvalenabled:Boolean}' in leaf and
            'items:List<IncidentGestureItem>' in leaf and 'if(!item.enabled||(!topic&&(selecting||!item.id.startsWith("row."))))' in leaf and 'valview=root.getChildAt(first+index)' in leaf and
            'onMenuAnchor(view,item.id,if(contact.hasOrigin)PointF(contact.x,contact.y)elsenull)onAction(item.id,"context.open")' in leaf,
            'missing physical incident gesture implementation')
    require('import' + pkg + '.IncidentGestureItem' in compact(model) and
            re.search(r'data class NativeItem\([^)]*\)\s*:[^\n]*\bIncidentGestureItem\b', model),
            'missing direct incident gesture item port')
    clear = 'incidentFrame?.let(NativeIncidentGestures::clear)incidentFrame=null'
    require('import' + pkg + '.NativeIncidentGestures' in window and
            'valscene=contentHost?.getChildAt(0)as?ViewGroupvalcontrols=scene?.getChildAt(1)as?ViewGroupbindIncidentGestures(controls)' in window and
            'if(incidentFrame!==controls||incidentsViewport==null){' + clear + '}' in window and
            'if(incidentsViewport==null||controls==null)returnvalpublished=itemsfuncurrentPublication()=incidentsViewport!=null&&incidentFrame===controls&&items===published'
            'NativeIncidentGestures.bind(controls,published,incidentSelecting,onMenuAnchor={view,id,origin->'
            'if(currentPublication()&&incidentOccurrenceMenuAllowed())rememberMenuAnchor(view,id,origin)'
            '}){id,value->if(currentPublication()&&(value!="context.open"||incidentOccurrenceMenuAllowed()))dispatch(id,value)}incidentFrame=controls' in window and
            clear + 'blobBinding.unmount()' in window.partition('privatefunrelease(lostSize:Boolean=false){')[2],
            'disconnected incident gesture window route')


def check_action_focus_sources(inputs, root, *, java=False):
    name = 'NativeWindowActionFocus'
    owner = root / SUPPLIER_ROOT / 'java' / (SUPPLIER[1:] + name + '.java')
    candidates = {p for p in inputs if p.stem == name and p.suffix in ('.java', '.kt')}
    # Kotlin can report Java source inputs too; only javac must report the owner.
    require(candidates <= {owner} and (not java or candidates == {owner}), 'missing or shadowed action-focus owner')
    window = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt'
    path = owner if java else window
    require(path in inputs, f'missing action-focus source {path.name}')
    source = path.read_text()
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    if java:
        require(declared_package(source) == 'app.smallthingz.nativecomponents.reverb', 'wrong action-focus package')
        edges = ('publicfinalclassNativeWindowActionFocus{', 'button.setOnKeyListener(next);',
                 'button.onKeyDown(KeyEvent.KEYCODE_DPAD_CENTER,event)', 'button.onKeyUp(KeyEvent.KEYCODE_DPAD_CENTER,event)')
    else:
        edges = ('importapp.smallthingz.nativecomponents.reverb.NativeWindowActionFocus',
                 'privatevalactionFocus=NativeWindowActionFocus()', 'actionFocus.begin(host.findFocus())', 'actionFocus.end()',
                 'if(viewisandroid.widget.Button)onboardingKeys?.let{it.bind(view,"onboarding",id)',
                 'if(updating&&!drawingPreview&&viewisandroid.widget.Button)actionFocus.bind(view,route,id)',
                 'if(!updating||button.parent!==fieldsHost)returnnullactionFocus.bind(button,route,id)', 'actionFocus.clear()')
    for edge in edges:
        require(edge in code, f'missing action-focus edge in {path.name}: {edge}')


def check_catalog_sources(inputs, root, *, java=False):
    package = 'app.smallthingz.nativecomponents.reverb'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT / ('java' if java else 'kotlin') / SUPPLIER[1:-1]

    def selected(directory, name, *edges):
        path = directory / name
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed Catalog source: {name}')
        source = path.read_text()
        require(declared_package(source) == (package if directory == supplier else 'app.smallthingz.reverb'),
                f'wrong Catalog package: {name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        for edge in edges:
            require(edge in code, f'missing Catalog edge in {name}: {edge}')

    if java:
        selected(supplier, 'NativeCatalogScrollMotion.java', 'CatalogScrollMotionJni.sample(target,duration,playNanos,s)')
        selected(supplier, 'CatalogScrollMotionJni.java', 'staticnativefloatsample(')
        selected(supplier, 'DetailRevealGeometry.java', 'publicstaticnativeintlibrary(')
        return
    selected(supplier, 'NativeCatalogScrollView.kt', ':ScrollView(context){',
             'valmotion=NativeCatalogScrollMotion(density,clock::post,clock::remove,',
             '::dispatchPhysicalScroll,::flingAtEdge)', 'valdetailReveal=NativeLibraryReveal()',
             'detailReveal.cancel()onUserScroll?.invoke()')
    selected(supplier, 'NativeLibraryReveal.kt', 'items:List<LibraryRevealItem>', 'valitem=items[geometry[offset]]',
             'OneShotPreDrawListener.add(view){', '(viewas?NativeCatalogScrollView)?.pinnedHeaderHeight',
             'if(!canPlace())return@addvaldelta=DetailRevealGeometry.library(view.scrollY+inset,available,header.top,header.bottom,',
             'if(delta!=0)view.scrollBy(0,delta)')
    selected(supplier, 'NativeLibraryPanelViewport.kt', ':NativeCatalogScrollView(context){')
    selected(supplier, 'NativeLibraryRefreshViewport.kt', ':NativeLibraryPanelViewport(context,admitsDismiss,dismiss){')
    selected(app, 'NativeScreen.kt', 'import' + package + '.LibraryRevealItem', '):ConfirmationAction,LibraryRenameItem,LibraryRevealItem')
    selected(app, 'NativeReverbWindow.kt', 'import' + package + '.NativeCatalogScrollView',
             'valviewport=object:NativeLibraryRefreshViewport(context,', 'scroll=viewporthost.addView(viewport,0,',
             'catalogThumb=route=="library"||route=="incidents"', 'catalog.model?.onUserScroll?.invoke()',
             'viewport.detailReveal.update(detail)viewport.detailReveal.bind(viewport,items,geometry,editor){'
             '!explicitPlacement&&scroll===viewport&&started&&!closed&&pendingPosition==null&&!showingAbout&&sheet==null}')


def check_waveform_input_sources(inputs, root, window):
    owner = root / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeLibraryWaveformInput.kt')
    view = range_view_source(root)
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
    require(declared_package(view.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'HomeRangeEndpointGeometry,WaveformTrimHost,RangeViewSlots.TrimInsetSink{' in host and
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
            'if(pixels==-1)trimCardInsetPx=nullelseif(trimCardInsetPx!=pixels)trimCardInsetPx=pixels' in body(physical, 'applyTrimCardInset') and
            'trimButtons.place(placedItems,geometry)bindTrimPalette()' in compact(geometry),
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
    require(declared_package(view.read_text()) == 'app.smallthingz.nativecomponents.reverb' and
            'importapp.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCEaslayers' in host and
            re.search(r'valmotion=waveformMotion\?:NativeLibraryWaveformMotion\(DisplayWaveformClock\(\),'
                      r'WaveformDurationScale\{ReverbDurationScale\.read\(this@NativeLibraryRangeView\.context\)\},?\)\{(\w+),(\w+),(\w+),(\w+)->'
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


def check_trim_heading_sources(inputs, root, *, java=False):
    supplier = root / SUPPLIER_ROOT
    pkg = SUPPLIER[1:-1]
    def compact(text):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', text))
    def selected(path):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed trim heading input: {path.name}')
        return path.read_text()
    def edges(code, *expected):
        for edge in expected:
            require(edge in code, f'disconnected trim heading edge: {edge}')
    if java:
        bridge = selected(supplier / 'java' / pkg / 'LibraryWindowBridge.java')
        check_supplier_source(bridge, LIBRARY_WINDOW)
        edges(compact(bridge), 'publicinterfaceTrimMetrics{int[]metrics();}')
        rust = root / RENDERER_SRC
        entry = (rust / 'lib.rs').read_text()
        check_rust_signatures((rust / 'catalog_state/bridge.rs').read_text() + entry, LIBRARY_WINDOW, CURRENT_EXPORTS[LIBRARY_WINDOW])
        local = compact(entry).partition('LibraryWindowBridge_presentWithTrim')[2].partition('.resolve::<')[0]
        edges(local, 'trim_metrics:JObject')
        check_presentation_metrics(compact(entry))
        window = compact((rust / 'window.rs').read_text())
        guard = ('ifletSome(catalog)=&mutself.catalog{lettrim=ifself.page.items.iter().any(|item|item.id.ends_with(".trim-heading")||'
                 '(self.page.route=="library"&&item.kind=="library-range")){')
        lazy, end, _ = window.partition(guard)[2].partition('}else{None};library_retry_index=catalog.layout(')
        require(end, 'disconnected trim heading catalog guard')
        edges(lazy, 'letmetrics=library_sample.as_ref().map(|(_,_,_,port)|*port).filter(|port|!port.is_null())',
              'letarray=env.call_method(metrics,jni_str!("metrics"),jni_sig!("()[I"),&[])?.l()?;',
              'letarray=env.cast_local::<jni::objects::JIntArray>(array)?;letmutvalues=[0;5];'
              'env.get_int_array_region(&array,0,&mutvalues)?;let[inset,wave_height,control_gap,heading_height,heading_gap]=values;'
              'Some(crate::library::TrimGeometry{inset,wave_height,control_gap,heading_height,heading_gap})')
        require(window.count('jni_str!("metrics")') == 1 and 'jni_str!("libraryTrimMetrics")' not in window,
                'obsolete or duplicate trim heading lookup')
        rules = compact(re.sub(r'#[^\n]*', '', (root / 'native-components/platform/android/consumer-rules.pro').read_text()))
        check_supplier_source(selected(supplier / 'java' / (SELECTION_COLORS[1:-1] + '.java')), SELECTION_COLORS)
        edges(compact(entry), 'modrecording_selection_colors;')
        check_rust_signatures((rust / 'recording_selection_colors.rs').read_text(), SELECTION_COLORS, CURRENT_EXPORTS[SELECTION_COLORS])
        edges(rules, '-keep,allowoptimizationclass' + SELECTION_COLORS[1:-1].replace('/', '.') + '{staticnativevoidsample(int[]);}')
        sampler = compact(selected(supplier / 'java' / (ROW_SAMPLER[1:-1] + '.java')))
        edges(sampler, 'if(port.deliver(v,4,0,0,0)!=0){info.addAction(newAccessibilityNodeInfo.AccessibilityAction(actionId,label));',
              'if(vinstanceofButton&&parentinstanceofActionLabels){((ActionLabels)parent).applyActionLabels((Button)v,info);')
        ripple = compact(selected(supplier / 'java' / (ROW_RIPPLE[1:-1] + '.java')))
        edges(ripple, 'classRecordingRowRippleextendsRippleDrawable{',
              'publicRecordingRowRipple(Buttonowner,ColorStateListtint){super(tint,null,newColorDrawable(Color.WHITE));')
        edges(rules, '-keep,allowoptimizationclass' + ROW_RIPPLE[1:-1].replace('/', '.') +
              '{public<init>(android.widget.Button,android.content.res.ColorStateList);}')
        apply_row = compact((rust / 'recording_row.rs').read_text()).partition('fnapply<F>(')[2].partition('fn')[0]
        edges(apply_row, 'e.call_method(r.as_obj(),jni_str!("setColor"),jni_sig!("(Landroid/content/res/ColorStateList;)V"),&[(&tint).into()])?',
              'letr=e.new_object(jni_str!("' + ROW_RIPPLE[1:-1] + '"),jni_sig!("' +
              CURRENT_MANAGED[ROW_RIPPLE]['<init>'] + '"),&[v.into(),(&tint).into()])?;',
              'e.call_method(v,jni_str!("setBackground"),jni_sig!("(Landroid/graphics/drawable/Drawable;)V"),&[(&r).into()])?;')
        edges(rules, '-keep,allowoptimizationinterfaceapp.smallthingz.nativecomponents.reverb.LibraryWindowBridge$TrimMetrics{publicint[]metrics();}',
              '-keepclassmembers,allowoptimizationclassapp.smallthingz.nativecomponents.reverb.NativeLibraryTrimHeading{publicint[]metrics();}')
        edges(compact((rust / 'catalog.rs').read_text()), 'rects[heading].bottom=rects[heading].top+trim.heading_height;',
              'letshift=rects[heading].bottom+trim.heading_gap-rects[next].top;')
        return
    heading = compact(selected(supplier / 'kotlin' / pkg / 'NativeLibraryTrimAppearance.kt'))
    window_path = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt'
    window = compact(selected(window_path))
    edges(heading, 'packageapp.smallthingz.nativecomponents.reverb', '):LibraryWindowBridge.TrimMetrics{overridefunmetrics():IntArray=style.metrics(measuredHeight)',
          'appearance.metrics(host.resources.displayMetrics.density,headingHeightPx)',
          'intArrayOf((sideInsetDp*density).roundToInt(),(waveformHeightDp*density).roundToInt().coerceAtLeast(1),'
          '(controlGapDp*density).roundToInt(),headingHeightPx,(headingBottomGapDp*density).roundToInt())',
          'measuredHeight=maxOf(glyph?.bounds?.height()?:0,title.measuredHeight,interval.measuredHeight)',
          'if(refit!=null&&measuredHeight!=height){returnplace(content,items,refit(),appearance,dark,rtl)}')
    edges(window, 'valtrimStyle=NativeLibraryTrimStyle(host)privatevaltrimHeading=NativeLibraryTrimHeading(R.drawable.reverb_icon_content_cut,trimStyle)',
          'get()=trimStyle.appearanceset(value){checkMain()if(trimStyle.appearance==value)returntrimStyle.appearance=value'
          'if(route=="library"&&items.any{it.kind=="library-range"||it.id.endsWith(".trim-heading")})render(true)}',
          'valpreviewHeading=if(previewTrim!=null)NativeLibraryTrimHeading(R.drawable.reverb_icon_content_cut,trimStyle)elsenull',
          'elsefields.presentRecordingSummaries(if(route=="library")visual.itemselseemptyList()){LibraryWindowBridge.presentWithTrim(temporary,bytes,width,height,previewDensity,previewDark,rtl,fontScale,'
          'settingsGeometry.clearanceWidthDp,settingsGeometry.tileGutterDp,compressionHeightPx,0,height,previewHeading)',
          'previewHeading.place(content,visual.items,geometry,trimAppearance,dark,layers.layoutDirection==View.LAYOUT_DIRECTION_RTL,'
          'previewCatalog.model?.itemRows){presentPreview(null)}',
          'elsecheckNotNull(fieldsHost).presentRecordingSummaries(if(route=="library")placedItemselseemptyList()){LibraryWindowBridge.presentWithTrim(sceneHandle,bytes,width,height,density,sceneDark,rtl,fontScale,settingsGeometry.clearanceWidthDp,'
          'settingsGeometry.tileGutterDp,compressionHeightPx,viewport.scrollY,viewport.height,trimHeading)',
          'trimHeading.place(checkNotNull(contentHost),placedItems,packet,trimAppearance,dark,rtl,catalog.model?.itemRows){presentScene(null)}')
    plane = compact(selected(supplier / 'kotlin' / pkg / 'RecordingSummaryPlane.kt'))
    keep = compact((root / 'native-components/platform/android/consumer-rules.pro').read_text())
    members = keep.partition('class' + SUMMARY_PLANE[1:-1].replace('/', '.') + '{')[2].partition('}')[0]
    edges(members, 'publicstaticintmeasure(android.widget.FrameLayout,int,java.lang.String,int,boolean,boolean);',
          'publicstaticvoidplace(android.widget.FrameLayout,int,java.lang.String,android.widget.Button,int,int,int,int,int,boolean,android.graphics.drawable.Drawable);',
          'publicstaticvoidrelease(android.widget.FrameLayout,android.widget.Button);')
    edges(plane, 'ordinaryTargets.clear()selectedTargets.clear()rows=items',
          'valrow=rows.getOrNull(index)valdata=row?.recordingSummary',
          'if(closed||width<=0||row==null||row.id!=id||data==null||'
          '(row.kind!="library-recording"&&row.kind!="library-recording-selected"))'
          '{ordinaryTargets.delete(index)selectedTargets.delete(index)return0}',
          'targets(!selected).delete(index)targets(selected).append(index,next)returnnext.height',
          'valroster=targets(selected)valnext=checkNotNull(roster.get(index))roster.delete(index)',
          'require(edgesin0..3)', 'valretained=!inert&&current===previous&&current.installed&&face.parent===this',
          'current.installed=truevalretainedLive=retained&&button.isAttachedToWindow&&face.isAttachedToWindow&&'
          'button.isShown&&face.isShown&&windowVisibility==VISIBLE'
          'face.bindSurface(next.dark,selected,(edgesand1)!=0,(edgesand2)!=0,retainedLive)',
          'vallease=byButton.remove(button)?:returnif(!replacing&&lease.selectionActionLabelId>=0)actionLabelsDirty=truemutate{try{lease.sample.face.stopSelectionMotion()}finally{',
          'inert!=interactiveMount&&button.parent===this', 'interactiveMount==(originalMarker!=null)',
          '(planeas?RecordingSummaryPlane)?.let{it.operation++;it.drop(button)}')
    face = compact(selected(supplier / 'kotlin' / pkg / 'NativeRecordingSummary.kt'))
    edges(face, 'if(retainedLive&&prior>=0&&((priorxorkey)and4)!=0&&canAnimate()&&',
          'RecordingSelectionColors.sample(packet)publishPaint(packet[12],packet[13],packet[14],packet[15])')
    library = compact(selected(window_path.with_name('NativeLibraryScreen.kt')))
    edges(library, 'valrecordingSelectionActive=marked.isNotEmpty()',
          'kind=if(item.keyinmarked)"library-recording-selected"else"library-recording",',
          'recordingSummary=summary,recordingSelectionActive=recordingSelectionActive){gesture->',
          'recordingSummary=recordingSummary,recordingSelectionActive=recordingSelectionActive,trimReadoutBoundaries=trimReadoutBoundaries)')
    edges(plane, 'vallabels=if(inert||!button.isEnabled)-1elseif(!row.recordingSelectionActive)0elseif(selected)deselectLabelIdelseselectLabelId',
          'if(priorLabels!=labels)actionLabelsDirty=truecurrent.selectionActionLabelId=labelscurrent.installed=true',
          'if(!actionLabelsDirty||inert||closed||mutations!=0||rows.isNotEmpty())returnif(!isAttachedToWindow)returnvalrecipient=parent?:returnactionLabelsDirty=falserecipient.notifySubtreeAccessibilityStateChanged(this,this,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE)',
          'if(!lease.installed||byId[lease.sample.id]!==lease||lease.sample.face.parent!==this)return',
          'AccessibilityAction.ACTION_CLICK,if(selection!=0)selectionelseopenPlayerLabelId)',
          'AccessibilityAction.ACTION_LONG_CLICK,if(selection!=0)selectionelseopenOptionsLabelId)',
          'if(info.removeAction(action)){info.addAction(AccessibilityAction(action.id,button.context.getString(labelId)))')
    disc_ids = ('audioFileId=R.drawable.reverb_icon_audio_file,playId=R.drawable.reverb_icon_play,'
                'openPlayerLabelId=R.string.recording_open_player,openOptionsLabelId=R.string.open_options,'
                'selectLabelId=R.string.recording_select,deselectLabelId=R.string.recording_deselect,){reverbTypography}')
    edges(window, 'RecordingSummaryPlane(previewContext,inert=true,' + disc_ids,
          'RecordingSummaryPlane(context,inert=false,' + disc_ids,
          'importapp.smallthingz.nativecomponents.reverb.presentRecordingSummaries',
          'importapp.smallthingz.nativecomponents.reverb.closeRecordingSummaryScene',
          'fields.closeRecordingSummaryScene{RendererBridge.nativeClose(temporary)}',
          'fieldsHost.closeRecordingSummaryScene{if(handle!=0L)RendererBridge.nativeClose(handle)handle=0}')
    require('funRecordingSummaryPlane.presentRecordingSummaries(' not in window and
            'funRecordingSummaryPlane?.closeRecordingSummaryScene(' not in window, 'obsolete trim heading app transaction')
    edges(plane, 'internalinlinefunRecordingSummaryPlane.presentRecordingSummaries(publication:List<RecordingSummaryItem>,present:()->IntArray,):IntArray{',
          'internalinlinefunRecordingSummaryPlane?.closeRecordingSummaryScene(closeScene:()->Unit){valfailure=closePreservingPrimaryFailure(null,closeScene)closePreservingPrimaryFailure(failure){this?.close()}?.let{throwit}}',
          'valgeometry=try{stage(publication)present()}catch(error:Throwable){failure=errorclosePreservingPrimaryFailure(error){abort()}throwerror}finally{',
          'valcleanup=closePreservingPrimaryFailure(failure){stage(emptyList())}if(failure==null&&cleanup!=null)throwcleanup}publishActionLabelChanges()returngeometry')
    rust = root / RENDERER_SRC
    scene = compact((rust / 'window.rs').read_text())
    row = compact((rust / 'recording_row.rs').read_text())
    for name, args in (
            ('measure', 'self.fields_host.as_obj().into(),index.into(),(&id).into(),width.into(),dark.into(),rtl.into()'),
            ('place', 'self.fields_host.as_obj().into(),(indexasi32).into(),(&key).into(),row.mount.view().into(),'
             'bounds.left.into(),bounds.top.into(),bounds.right.into(),bounds.bottom.into(),i32::from(edges).into(),interactive_mount.into(),marker.into()'),
            ('release', 'plane.into(),self.mount.view().into()')):
        edges(row if name == 'release' else scene,
              f'call_static_method(jni_str!("{SUMMARY_PLANE[1:-1]}"),jni_str!("{name}"),'
              f'jni_sig!("{CURRENT_MANAGED[SUMMARY_PLANE][name]}"),&[{args}])')
    edges(row, 'letstart=drawn.get_element(e,0)?;self.marker=Some((selected,e.new_global_ref(start)?));')
    edges(scene, 'letno_marker=JObject::null();letmarker=ifinteractive_mount{row.marker_view().ok_or(',
          '}else{&no_marker};env.call_static_method(')
    catalog = compact((rust / 'catalog.rs').read_text()).partition('pubfnlayout(')[2].partition('#[cfg(test)]')[0]
    edges(catalog, 'self.frame.as_ref().map(|frame|&frame.page.rows).filter(|rows|rows.is_finished_recording(slot)',
          'letfirst=!slot.checked_sub(1).is_some_and(|s|rows.is_finished_recording(s));',
          'letlast=!slot.checked_add(1).is_some_and(|s|rows.is_finished_recording(s));',
          'letedges=u8::from(first)|(u8::from(last)<<1);let(w,h)=measure(MeasuredParts::RecordingSummary(*index,edges),width)?;')
    edges(scene, 'ifh==0{returnOk((0,0));}if!(1..=0x00ff_ffff).contains(&h)||edges>3',
          'measured_summaries.push((index,edges));returnOk((width,h));',
          'ifsummaries.next_if(|&(i,_)|i==index).is_some(){split_group=true;continue;}',
          'rows.push((index,bounds,summaries.next_if(|&(i,_)|i==index).map(|(_,edges)|edges)))',
          'letinteractive_mount=!label.is_null();', 'ifsummary_edges.is_none(){row.release_summary(env,self.fields_host.as_obj())?;}')
    require('libraryTrimMetrics(' not in window and 'measuringTrimHeading' not in window, 'obsolete trim heading callback')



def check_recording_title_sources(inputs, root):
    base = root / SUPPLIER_ROOT
    java = base / 'java' / SUPPLIER[1:-1]
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    def edges(code, *values):
        for edge in values:
            require(edge in code, 'disconnected Recording title: ' + edge)
    path = java / 'TextViewTypography.java'
    require({p for p in inputs if p.stem == path.stem and p.suffix in ('.java', '.kt')} == {path},
            'missing or shadowed Recording title source')
    font = compact(path)
    edges(font, 'PLAYER_TIMESTAMP=7,RECORDING_TITLE=17;',
          'booleanrecording=token==RECORDING_TITLE||paragraphDirection!=0;',
          'booleanparagraph=loading||token==LIBRARY_DATE_HEADER||recording;',
          '(priorParagraphinstanceofRecordingParagraphBinding)!=recording',
          'binding=recording?newRecordingParagraphBinding(binding,',
          '((ParagraphBinding)binding).install(view);',
          'current.setSpan(binding.leading,0,text.length(),Spanned.SPAN_INCLUSIVE_INCLUSIVE);')
    paragraph = font.partition('classRecordingParagraphBindingextendsParagraphBinding')[2].partition('//')[0]
    edges(paragraph, 'super.install(view);', 'gravity=view.getGravity();',
          'view.setGravity(android.view.Gravity.TOP|android.view.Gravity.START);', 'view.setTextAlignment(View.TEXT_ALIGNMENT_TEXT_START);',
          'installedDirection=direction;',
          'view.setTextDirection(installedDirection);',
          'if(view.getGravity()==(android.view.Gravity.TOP|android.view.Gravity.START))view.setGravity(gravity);',
          'if(view.getTextAlignment()==View.TEXT_ALIGNMENT_TEXT_START)view.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);',
          'if(view.getTextDirection()==installedDirection)view.setTextDirection(View.TEXT_DIRECTION_INHERIT);')
    edges(font, 'publicvoidbindRecordingTitle(TextViewview,booleanrtl){bind(view,RECORDING_TITLE,null,rtl?View.TEXT_DIRECTION_RTL:View.TEXT_DIRECTION_LTR);}',
          'if(recording)((RecordingParagraphBinding)binding).install(view,paragraphDirection);')
    edges(compact(root / 'native-components/platform/android/consumer-rules.pro'), 'publicvoidbindRecordingTitle(android.widget.TextView,boolean);')
    rust = root / RENDERER_SRC
    edges(compact(rust / 'typography.rs'), 'RecordingTitle=17,', '17=>Self::RecordingTitle,',
          'Self::RecordingTitle=>Recipe::new(19.,26.,500,0.,Default,true),')
    edges(compact(rust / 'appearance.rs'), 'ifkind=="settings-recording-heading"{crate::typography::Role::RecordingTitleasi32}')
    check_port_lookup((rust / 'appearance.rs').read_text(), 'typography', 'bindRecordingTitle')
    edges(compact(rust / 'appearance.rs'), '&[JValue::Object(view),rtl.into()])?;')
    native = compact(rust / 'window.rs')
    edges(native, 'self.recording_heading.take().filter(|_|self.callbacks.rows_committed.get())',
          'letrecording_index=ifself.page.route=="settings"', 'iftitles.next().is_some(){None}',
          'first.filter(|(i,item)|item.kind=="heading"&&self.page.items.get(i+1).is_some_and(recording_start))',
          'iftile_rows.is_some(){ifletSome(index)=recording_index{',
          'prior_recording.as_ref().ok_or(WindowError::Invalid("Recordingrefitrequiresapreparedtitle"))?',
          'witness.index!=index', '!Rc::ptr_eq(&self.page,&window.page)',
          'window.tokens.get(self.index)!=Some(&self.token)', 'self.metrics!=metrics',
          'env.is_same_object(root,self.root.as_obj())?', 'env.is_same_object(&parent,window.content_host.as_obj())?',
          'env.is_same_object(&controls,self.controls.as_obj())?', 'env.is_same_object(&controls_parent,root)?',
          'env.is_same_object(&child,self.view.as_obj())?', 'env.is_same_object(&child_parent,&controls)?',
          '&[(i32::MIN|witness.cap).into(),0.into()])?',
          '!(0..=witness.cap).contains(&w)||!(0..=0x00ff_ffff).contains(&h)',
          'witness.check(env,self,metrics)?;natural_recording=Some((index,w,h));',
          'letcap=(width-scene.dp(16.).saturating_mul(2)).max(0);',
          'ifnatural_recording.is_some(){prior_recording.as_ref().ok_or(WindowError::Invalid("LostRecordingwitness"))?.check(env,self,metrics)?;}',
          'self.recording_heading=prepared_recording;',
          'letstyle=ifrecording_title{"settings-recording-heading"}',
          'matches!(kind,"settings-recording-heading"|"settings-recording-warning"|"library-date-header"')
    require(native.count('self.recording_heading=None;') == 2 and
            native.index('output.set_region(env,0,&geometry)?;') < native.index('self.recording_heading=prepared_recording;') < native.index('self.callbacks.rows_committed.set(true);'),
            'disconnected Recording title commit/retirement')
    edges(compact(rust / 'scenes.rs'),
          'recording_heading:Option<(usize,i32,i32)>', 'at==index&&item.id=="audio.title"&&item.kind=="heading"',
          'row.top=scaled_y(row.top-inset)+inset+offset;', 'row.bottom=row.top+height;',
          'letside=scene.dp(16.);row.left=ifscene.rtl{scene.width-side-width}else{side};row.right=row.left+width;',
          'measured_offset+=row.bottom+inset-(scaled_y(body_row_bottom+scene.dp(4.))+offset);')
    edges(compact(rust / 'settings_selectors.rs'),
          'letfollowing=bottom+sizes[3]+ifpage.items[rows[end].0].id=="audio.title"{title_inset}else{0};',
          'shift(&mutrows[end..],delta,intrinsic);')


def check_settings_section_draw_source(raw):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    body = ('overridefundispatchDraw(canvas:Canvas){'
            'valsave=if(canvas.isHardwareAccelerated)-1elsecanvas.save()'
            'vardrawFailure:Throwable?=nulltry{'
            'if(save>=0)canvas.clipPath(softwareClip)super.dispatchDraw(canvas)'
            'for(yindividers)canvas.drawLine(0f,y+.5f,width.toFloat(),y+.5f,divider)'
            '}catch(failure:Throwable){drawFailure=failurethrowfailure}'
            'finally{valterminalFailure=closePreservingPrimaryFailure(drawFailure){'
            'if(save>=0)canvas.restoreToCount(save)}'
            'if(drawFailure==null&&terminalFailure!=null)throwterminalFailure}}')
    require(code.count(body) == 1, 'Settings section draw cleanup disconnected')


def check_physical_action_sources(inputs, root, *, java=False):
    pkg = SUPPLIER[1:-1]
    supplier = root / SUPPLIER_ROOT
    kt = supplier / 'kotlin' / pkg
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def compact(text):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', text))
    def edges(code, *values):
        for edge in values:
            require(edge in code, f'disconnected physical action: {edge}')
    def selected(path, *values):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed physical action source: {path.name}')
        raw = path.read_text()
        require(declared_package(raw) == ('app.smallthingz.reverb' if path.parent == app else pkg.replace('/', '.')),
                f'wrong physical action package: {path.name}')
        edges(compact(raw), *values)
        return raw

    parser = supplier / 'java' / pkg / 'TileActionId.java'
    require({p for p in inputs if p.stem == parser.stem and p.suffix in ('.kt', '.java')} <= {parser},
            'shadowed physical action source: TileActionId')
    if java:
        port = selected(supplier / 'java' / pkg / 'ReverbQuickTileLayout.java',
                        'interfaceReceiver{longmeasure(intslot,intwidthMode,intwidthSize,intheightMode,intheightSize);}')
        check_supplier_source(port, QUICK_LAYOUT)
        rust = root / RENDERER_SRC
        kernel = (rust / 'quick_tile_layout.rs').read_text()
        check_rust_signatures(kernel, QUICK_LAYOUT, CURRENT_EXPORTS[QUICK_LAYOUT])
        edges(compact((rust / 'lib.rs').read_text()),
              '#[cfg(any(target_os="android",all(target_os="linux",feature="linux-jvm-host")))]modquick_tile_layout;')
        edges(compact(kernel), 'QuickTileRow::new(slot(),slot(),slot(),slot(),slot())',
              'if!pin_visible{row.set_pin_visibility(SlotVisibility::Gone,',
              'letmeasured=row.measure(MeasureSpecs{width:MeasureSpec::exactly(width),height:MeasureSpec::Unspecified(0)},QuickTileRowStyle::default()',
              'letsig=||jni_sig!("(IIIII)J");letclass=env.get_object_class(&receiver)?;'
              'letmethod=env.get_method_id(&class,jni_str!("measure"),sig())?;letmutfailed=None;letmeasured=row.measure(',
              'iffailed.is_some(){returnISize::empty();}',
              'letargs=[index,mode(w),w.size(),mode(h),h.size()].map(|i|JValue::Int(i).as_jni());'
              'letresult=unsafe{env.call_method_unchecked(&receiver,method,sig().ret(),&args)};',
              'matchresult.and_then(|value|value.j())', 'Err(err)=>{failed=Some(err);ISize::empty()}',
              'Ok(bits)=>ISize::new((bits>>32)asi32,bitsasi32)', 'ifletSome(err)=failed{returnErr(err);}',
              'letsize=measured.size();letdirection=ifrtl{LayoutDirection::RightToLeft}else{LayoutDirection::LeftToRight}',
              'words[0]=size.height;', 'words[1..].chunks_exact_mut(4).zip(measured.slot_bounds(size,direction))',
              'dst.copy_from_slice(&[b.left,b.top,b.right,b.bottom])', 'out.set_region(env,0,&words)')
        dispatch = compact(kernel)
        require(dispatch.count('env.get_method_id(') == dispatch.count('out.set_region(') == 1 and
                dispatch.index('ifletSome(err)=failed{returnErr(err);}') < dispatch.index('out.set_region('),
                'disconnected physical action callback failure or publication')
        edges(compact((root/'native-components/platform/android/consumer-rules.pro').read_text()),
              '-keepclassmembersclass*implementsapp.smallthingz.nativecomponents.reverb.ReverbQuickTileLayout$Receiver{publiclongmeasure(int,int,int,int,int);}')
        check_supplier_source(selected(supplier / 'java' / pkg / 'RendererBridge.java'), RENDERER)
        check_recording_title_sources(inputs, root)
        entry = (rust / 'lib.rs').read_text()
        edges(compact(entry), 'window.attach_tile_section(env,&shell,&pane)')
        check_rust_signatures(entry, RENDERER, CURRENT_METHODS)
        check_presentation_metrics(compact(entry))
        scene = compact((rust / 'window.rs').read_text())
        edges(scene, 'iftile_rows.is_some()&&(self.page.route!="settings"||self.catalog.is_some())',
              'layout_form_with_titles(&self.page,&mutscene,settings_geometry,capture.as_ref(),tile_rows.is_some(),natural_heading,natural_recording,&mutstorage_lead)',
              'iftile_word_count>80||tile_word_count%10!=0', 'iftile_word_count==0&&self.page.items.iter().any(',
              'tile_rows.filter(|_|tile_word_count!=0)', 'letwords=&mutstorage[..tile_word_count];inputs.get_region(env,0,words)?;',
              'crate::settings::fit_tiles(&self.page,&mutscene,intrinsic_bottom.as_mut().ok_or(')
        edges(scene, 'self.tile_heading.take().filter(|_|self.callbacks.rows_committed.get())',
              'ifwitness.metrics!=metrics', 'child_at(env,&controls,witness.slot)?',
              'if!env.is_same_object(&child,witness.view.as_obj())?', 'env.call_method(&child,jni_str!("measure"),jni_sig!("(II)V"),'
              '&[(i32::MIN|witness.inner_width).into(),0.into()])?', 'natural_heading=Some((w,h))',
              '!env.is_same_object(parent,&controls)?', 'view:env.new_global_ref(&child)?,slot,inner_width,metrics,',
              'self.tile_heading=prepared_heading;', 'crate::scenes::finish_tile_heading(&self.page,&mutscene,')
        form = compact((rust / 'scenes.rs').read_text())
        edges(form, 'item.id=="tiles.title"&&item.kind=="heading"', 'row.bottom=row.top+height;',
              'ifscene.rtl{row.left=row.right-width;}else{row.right=row.left+width;}')
        fit = compact((rust / 'settings.rs').read_text()).partition('fnfit_tiles(')[2].partition('Ok(())')[0]
        edges(fit, 'letrows=&mutscene.placements;', 'letmutrecords=words.chunks_exact(10);',
              'letitem=&page.items[index];', 'item.kind!="settings-tile-label"', 'usize::try_from(w[0]).ok()!=Some(index)',
              'item.kind=="settings-tile-action"&&item.id.strip_prefix(prefix)==Some(key)',
              'letpin=action(at+1,"tile.pin.");', 'if!action(end,"tile.delete.")||(!pin&&w[2..6]!=[0;4])',
              'letnew_end=coord(i64::from(top)+i64::from(w[1]))?;',
              'rows[at].1=IRect::new(old.left,top,old.right,new_end);',
              'ifpin{rows[at+1].1=face(&w[2..6])?;}rows[end].1=face(&w[6..10])?;',
              '*bottom=coord(i64::from(*bottom)+shift)?;')
        selected(supplier / 'java' / pkg / 'ButtonPresentation.java',
                 'publicinttileCreate(Buttonbutton,intwidth,booleandark,booleanrtl)',
                 'return(int)tileAction(button,width,dark,rtl,TextAction.SETTINGS_CREATE);',
                 'publiclongtileRetry(Buttonbutton,intmaxWidth,booleandark,booleanrtl){returntileAction(button,maxWidth,dark,rtl,TextAction.SETTINGS_RETRY);}',
                 'publicintlibraryRetry(Buttonbutton,intwidth,booleandark,booleanrtl){return(int)tileAction(button,width,dark,rtl,TextAction.LIBRARY_RETRY);}',
                 'return((long)width<<32)|(outer&0xffffffffL);',
                 'button.setSingleLine(false)', 'button.setAllCaps(false)',
                 'typography.bindRole(button,TextViewTypography.TILE_CREATE)', 'returntile.place(button,width,dark,rtl,action)',
                 'b.getContext().getDrawable(owner.addId)', 'labelH=b.getLayout().getHeight()')
        rules = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
        member = re.search(r'-keepclassmembers\s+class\s+app\.smallthingz\.nativecomponents\.reverb\.ButtonPresentation\s*\{([^}]*)}', rules)
        require(member and 'publicinttileCreate(android.widget.Button,int,boolean,boolean);' in compact(member[1]) and
                'publiclongtileRetry(android.widget.Button,int,boolean,boolean);' in compact(member[1]) and
                'publicintlibraryRetry(android.widget.Button,int,boolean,boolean);' in compact(member[1]),
                'missing physical action Create/Retry member keep')
        edges(scene, 'ifself.page.route=="settings"&&kind=="button"&&item.is_some_and(|i|i.id=="tile.create")',
              'Some(action.0)!=create_token||!env.is_same_object(parent,tile_controls)?',
              'Some((action.0,width))}elseifretry||library_retry.is_some()||(footer.is_some()&&rename.is_some()){None}else{letrole=home_fit.as_ref().and_then(',
              'ifletSome((token,width))=create{letheight=env.call_method(self.buttons.as_obj(),jni_str!("tileCreate"),'
              'jni_sig!("(Landroid/widget/Button;IZZ)I"),&[(&child).into(),width.into(),dark.into(),rtl.into()])?.i()?',
              'view:env.new_global_ref(&child)?,slot,token,width,height,metrics,',
              'child_at(env,pane,witness.slot)?', '!env.is_same_object(&current,witness.view.as_obj())?',
              'witness.width,witness.height)?;',
              'letretry=exterior_face.is_some_and(|i|self.page.items[i].id=="tile.retry");',
              'matches!(&node.content,Content::Button{action,..}ifaction.0==self.tokens[index])',
              'if!typed||!env.is_same_object(parent,&controls)?',
              'ifretry{letsize=env.call_method(self.buttons.as_obj(),jni_str!("tileRetry"),jni_sig!("(Landroid/widget/Button;IZZ)J"),'
              '&[(&child).into(),cap.into(),dark.into(),rtl.into()])?.j()?;letsize=((size>>32)asi32,sizeasi32);',
              'face.retry_size=size;')
        edges(compact((rust / 'catalog.rs').read_text()),
              'iflet[index]=children.as_slice(){letitem=&page.items[*index];',
              'item.id=="save-jobs-retry"&&page.route=="library"&&item.kind=="button"&&item.value.is_empty()',
              'rows.is_prefix_button(slot)&&item.id.encode_utf16().eq(rows.id(slot).iter().copied())',
              'ambiguous_retry|=retry.replace(*index).is_some();', 'Ok(retry.filter(|_|!ambiguous_retry))')
        edges(scene, 'library_retry_index=catalog.layout(&self.page,&mutscene,',
              'library_retry_index.filter(|&index|item.is_some_and(|i|std::ptr::eq(i,&self.page.items[index])))',
              'ifletSome(index)=library_retry{if!matches!(&node.content,Content::Button{action,enabled:bound_enabled,..}'
              'ifaction.0==self.tokens[index]&&*bound_enabled==enabled)||!env.is_same_object(parent,&controls)?||'
              '!env.is_instance_of(&child,jni_str!("android/widget/Button"))?',
              'env.call_method(self.buttons.as_obj(),jni_str!("libraryRetry"),jni_sig!("(Landroid/widget/Button;IZZ)I"),'
              '&[(&child).into(),width.into(),dark.into(),rtl.into()])?.i()?;}',
              'letkey=env.new_string(&item.id)?;env.call_method(self.callbacks.owner.as_obj(),jni_str!("bindActionKeys")')
        geometry = compact((rust / 'settings.rs').read_text())
        for name, variant in (('create', 'Create'), ('loading', 'Loading')):
            wrapper = geometry.partition('fnfit_' + name + '(')[2].partition('}')[0]
            edges(wrapper, 'fit_tile_bounds(page,&mutscene.placements,intrinsic,width,height,MeasuredTile::' + variant + ')')
        fit = geometry.partition('fnfit_tile_bounds(')[2].partition('pub(crate)fn')[0].partition('#[cfg(test)]')[0]
        edges(fit, 'MeasuredTile::Create=>("tile.create","button",', 'MeasuredTile::Loading=>("tile.loading","text",',
              'filter(|(_,item)|item.id==id)', 'candidates.next().is_some()||item.kind!=kind||index!=at',
              'old.right.checked_sub(old.left)!=Some(width)', 'old.top.checked_add(height)',
              'rows[at].1.bottom=bottom;', 'letend=shift(*intrinsic)?;', '*intrinsic=end;')
        selected(parser, 'finalclassTileActionId{',
                 'staticintkeyStart(Stringid){', 'intstart=id.startsWith("pin.",5)?9:id.startsWith("delete.",5)?12:5;', 'returnstart;')
        require(not any(p.stem in ('ReverbAndroidTypography', 'ReverbSwitchPorts') for p in inputs),
                'obsolete physical action facade bind')
        return
    selected(kt / 'PhysicalActionItem.kt', 'interfacePhysicalActionItem{valid:Stringvallabel:Stringvalkind:String'
             'valvalue:Stringvalchecked:Booleanvalenabled:Boolean}')
    model = selected(app / 'NativeScreen.kt', 'importapp.smallthingz.nativecomponents.reverb.PhysicalActionItem')
    require(re.search(r'data class NativeItem\([^)]*\)\s*:[^\n]*\bPhysicalActionItem\b', model),
            'missing physical action NativeItem implementation')
    selected(app / 'NativeReverbWindow.kt',
             'valtileRows=settingsTileRows(::dispatch)', 'NativeSettingsTileRows(reverbTypography,QUICK_SAVE_TILE_COUNT,settingsTileBitmapFactory,'
             'R.drawable.reverb_icon_add,R.drawable.reverb_icon_settings,R.drawable.reverb_icon_delete,dispatch,)',
             'NativeLibraryTrimButtons(reverbTypography,::dispatch)',
             'if(route=="library")NativeLibraryTrimButtons(reverbTypography,null).also{ownedPreviewTrim=it}elsenull',
             'trimButtons.prepare(checkNotNull(fieldsHost),items,dark,!showingAbout&&sheet==null&&!anchoredMenu.active)',
             'trimButtons.place(placedItems,geometry)', 'previewTrim?.prepare(fields,visual.items,dark,true)',
             'previewTrim?.place(visual.items,geometry)', 'ownedPreviewTrim?.clear()',
             'valrows=tileRows.prepare(tileSection.fieldPane,placedItems,packet,interactive=sheet==null&&!anchoredMenu.active,dark=dark)?:headingOnlyTileRefit(placedItems,packet)',
             'if(rows==null)packetelseRendererBridge.refitSettingsTiles(handle,width,height,density,dark,rtl,fontScale,'
             'settingsGeometry.clearanceWidthDp,settingsGeometry.tileGutterDp,compressionHeightPx,rows)',
             'tileRows.bind(tileSection.fieldPane,placedItems,geometry,originX=tileOriginX,originY=tileOriginY)', 'importapp.smallthingz.nativecomponents.reverb.encodeReverbPage',
             'packet=encodeReverbPage(route,page.title,page.items,live=true)', 'packet=encodeReverbPage(route,title,items,live=true)',
             'funencodePage(route:String,page:NativePage)=encodeReverbPage(route,page.title,page.items,live=false)',
             'valpreviewTiles=if(route=="settings"&&visual.items.any{it.tileRow!=null})settingsTileRows(null)elsenull',
             'valpreviewTileSection=if(route=="settings"){fields.layoutDirection=layers.layoutDirectionnewTileSection(fields,layers.layoutDirection)',
             'if(previewTileSection!=null){valrows=previewTiles?.prepare(previewTileSection.fieldPane,visual.items,geometry,interactive=false,dark=dark)?:headingOnlyTileRefit(visual.items,geometry)'
             'if(rows!=null)geometry=RendererBridge.refitSettingsTiles(temporary,width,height,host.resources.displayMetrics.density,dark,rtl,fontScale,'
             'settingsGeometry.clearanceWidthDp,settingsGeometry.tileGutterDp,compressionHeightPx,rows)',
             'previewTiles?.bind(previewTileSection.fieldPane,visual.items,geometry,originX=position.leftMargin,originY=position.topMargin)', 'failure=closePreservingPrimaryFailure(failure){previewTiles?.clear()}')
    selected(kt / 'NativeSettingsSectionSurface.kt', 'internalabstractclassNativeSettingsSectionSurface(',
             'content.addView(nativePane,LayoutParams(-1,-1))content.addView(fieldPane,LayoutParams(-1,-1))',
             'addView(content,LayoutParams(-1,-1))',
             'radius=minOf(cornerRadiusDp*density,minOf(width,height)*.5f)')
    selected(kt / 'NativeSettingsTileSection.kt', 'NativeSettingsSectionSurface(context,20f)',
             'placeSection(left,top,right,bottom,dividerGlobalTops,0,dark)',
             'check(geometry.size-at>=2&&geometry[at]==-2)',
             'check(geometry.size-suffix>=6&&geometry[suffix]==-8)',
             'check(count>=0&&count==geometry.size-suffix-6)')
    section_raw = (kt / 'NativeSettingsSectionSurface.kt').read_text()
    check_settings_section_draw_source(section_raw)
    section = compact(section_raw)
    edges(section, 'valnativePane=pane()valfieldPane=pane()',
          'overridefundispatchDraw(canvas:Canvas){valsave=if(canvas.isHardwareAccelerated)-1elsecanvas.save()',
          'if(save>=0)canvas.clipPath(softwareClip)super.dispatchDraw(canvas)',
          'for(yindividers)canvas.drawLine(0f,y+.5f,width.toFloat(),y+.5f,divider)',
          'if(save>=0)canvas.restoreToCount(save)',
          'overridefundraw(canvas:Canvas){super.draw(canvas)drawStandaloneRim(canvas,border,width,height,radius,density)}',
          'words[offset+i]-top', 'event.getToolType(0)!=MotionEvent.TOOL_TYPE_FINGER')
    window = compact((app / 'NativeReverbWindow.kt').read_text())
    admission = window.partition('funheadingOnlyTileRefit(')[2].partition('privatefun')[0]
    edges(admission, 'if(item.id=="tiles.title"){if(item.kind!="heading"||heading>=0)returnnullheading=i',
          'elseif(NativeSettingsTileRows.kind(item)!=null)returnnull', 'if(heading<0)returnnull',
          'while(geometry.size-at>=5&&geometry[at]>=0){if(geometry[at]==heading)returnemptyTileWordsat+=5')
    edges(window, 'valemptyTileWords=IntArray(0)', 'vallayer=checkNotNull(fieldsHost)liveTileSection(layer,host.layoutDirection)',
          'layer.addView(section,FrameLayout.LayoutParams(', 'RendererBridge.attachSettingsTileSection(handle,section,section.nativePane)',
          'RendererBridge.attachSettingsTileSection(temporary,previewTileSection,previewTileSection.nativePane)',
          'previewTileSection.placeFromGeometry(visual.items,geometry,dark)',
             'valsettingsTail=if(tileSection!=null)tileSection.placeFromGeometry(placedItems,geometry,dark)else-1',
          'oldTileControls=tileSection?.nativePane?.getChildAt(0)as?ViewGroup',
          'add(oldTileControls.getChildAt(i))')
    edges(compact((root / RENDERER_SRC / 'window.rs').read_text()),
          'is_same_object(&outer,self.fields_host.as_obj())?', 'is_same_object(&first,pane)?',
          'iftarget.rows_committed.get(){target.send(token,None);}', 'AndroidAppWindow::new(env,pane,&loader,sink)?',
          'tile_section.as_ref().filter(|s|s.owns(index))','Content::Frame{children:&tile_children}',
          'main.chain(tiles)', 'child_at(env,parent,slot)?')
    selected(kt / 'ReverbPageWire.kt', 'funencodeReverbPage(route:String,title:String,items:List<PhysicalActionItem>,live:Boolean=false):ByteArray',
             'string(route)string(title)stream.writeInt(items.size)',
             'valheader=live&&route=="library"&&NativeLibraryPinnedToolbar.hasHeader(items)',
             'string(item.id)string(item.label)string(item.value)string(when{header&&index<3->"library-header-slot"'
             'item.kind=="library-header-slot"->"button"route=="settings"->NativeSettingsTileRows.kind(item)?:item.kind'
             'else->item.kind})stream.writeBoolean(item.enabled)stream.writeBoolean(item.checked)')
    selected(kt / 'SettingsTileRowItem.kt', 'interfaceSettingsTileRowItem:PhysicalActionItem{valtileRow:NativeSettingsTileRowModel?}')
    edges(compact(model), 'overridevaltileRow:NativeSettingsTileRowModel?=null',
          'companionobject:NativeFormEntries.Models<NativeItem,NativePage>{',
          'validationError=validationError,tileRow=tileRow)', 'NativePage=NativePage(title,items,editorsReady,sheet)')
    factory = selected(app / 'ReverbWindowBootstrap.kt')
    args = compact(factory).partition('valbuttons=ButtonPresentation(')[2].partition('valselectors=')[0]
    edges(args, 'R.color.reverb_brand_outline,R.drawable.reverb_icon_add,)')
    selected(kt / 'NativeFormEntries.kt', 'items+=models.item(id,label,kind="text",tileRow=row)',
             'models.page(title,items.toList(),editorsReady,sheet)')
    selected(app / 'NativeSettingsScreen.kt', 'NativeFormEntries(activity.getString(R.string.settings_title),NativePage)',
             'tileCaption("tile.$id",bufferLabel(option.buffer),NativeSettingsTileRowModel(',
             'duration=formatDurationInput(option.seconds)', 'button("tile.pin.$id",activity.getString(label),enabled=rowEnabled){t.add(option)}',
             'button("tile.delete.$id",activity.getString(R.string.tiles_ui_delete),enabled=rowEnabled){t.requestDelete(option)}')
    selected(kt / 'NativeOnboardingPagerHost.kt',
             'NativeOnboardingFooter(context,dark,typography()){id->',
             'footer.bind(next.footer,next.settledPage,next.pages.size,next.forwardPaint,this.dark)', 'footer.retire()')
    selected(kt / 'NativeOnboardingFooter.kt', 'funbind(next:List<PhysicalActionItem>', 'typography.bindKind(this,"onboarding-footer")',
             'if(button.canActivate())activate(id)')
    selected(kt / 'NativeSettingsTileRows.kt', 'when(TileActionId.keyStart(item.id)){', '5->"settings-tile-label"',
             "valstart=TileActionId.keyStart(id)if(start>=0){require(id.length-33==start+1&&id[start]in'0'..'7')", "valslot=id[start]-'0'",
             'valindex=when(start){9->1;12->2;else->0}', 'parts[index]=offset', 'valfaces=arrayOf<View>(icon,title,duration,pin,remove)',
             'valface=faces[slot]face.measure(View.MeasureSpec.makeMeasureSpec(widthSize,widthMode),View.MeasureSpec.makeMeasureSpec(heightSize,heightMode))'
             'return(face.measuredWidth.toLong()shl32)orface.measuredHeight.toLong()',
             'row.icon.bitmap=bitmapFactory.create(model.looping,model.amount,model.unit)',
             'typography.bindRole(row.title,TextViewTypography.BODY_LARGE)typography.bindRole(row.duration,TextViewTypography.BODY_SMALL)',
             'face.tag=action.idface.contentDescription=action.label',
             'ReverbQuickTileLayout.measure(geometry[at+3]-geometry[at+1],layer.resources.displayMetrics.density,'
             'layer.layoutDirection==View.LAYOUT_DIRECTION_RTL,parts[1]!=0,row,row.bounds)'
             'packet[dst]=geometry[at]packet[dst+1]=row.bounds[0]row.bounds.copyInto(packet,dst+2,13,21)',
             'check(layer===preparedLayer&&items===preparedItems)', 'require(items[geometry[p]].id==prefix+key)',
             'if(button.isEnabled&&button.isShown&&button.isAttachedToWindow&&rows[key]===row)dispatch.invoke(button.tagasString,"")',
             'keys.bind(button,"settings",item.id)', 'valx=geometry[at+1]-originX+row.bounds[b]valy=geometry[at+2]-originY+row.bounds[b+1]')
    selected(kt / 'NativeLibraryTrimButtons.kt', 'items:List<PhysicalActionItem>', 'typography.bindKind(this,"button")',
             '@JvmStaticfunmeasureParts(layer:FrameLayout,width:Int):Long{', 'returnface.measuredHeight.coerceAtLeast(1)',
             'valfirst=height(leading,if(stacked)availableelsehalf)valsecond=height(trailing,if(stacked)availableelsepair-half)',
             'return((if(stacked)-firstelsefirst).toLong()shl32)orsecond.toLong()')
    renderer = compact((root / RENDERER_SRC / 'window.rs').read_text())
    layout = renderer.partition('catalog.layout(&self.page,&mutscene,trim,|kind,width|{')[2].partition('})?;None}else{')[0]
    edges(layout, 'MeasuredParts::TrimFooter=>jni_str!("' + TRIM_BUTTONS[1:-1] + '"),',
          'letparts=env.call_static_method(class,jni_str!("measureParts"),jni_sig!("(Landroid/widget/FrameLayout;I)J"),'
          '&[JValue::Object(self.fields_host.as_obj()),width.into()])?.j()?;Ok(((parts>>32)asi32,partsasi32))')
    require(OLD_TRIM_BUTTONS[1:-1] not in renderer, 'obsolete trim footer renderer lookup')
    edges(compact((root / RENDERER_SRC / 'catalog.rs').read_text()),
          'letparts=measure(MeasuredParts::TrimFooter,width-2*inset)?;', 'delta+=trim.place(&mutrects,wave,cancel,save,parts,px(6.));')
    rules = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
    edges(compact(re.sub(r'#[^\n]*', '', rules)),
          '-keep,allowoptimizationclassapp.smallthingz.nativecomponents.reverb.NativeLibraryTrimButtons'
          '{publicstaticlongmeasureParts(android.widget.FrameLayout,int);}')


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
            'valfield=retained?:NativeLibraryRenameField(layer.context,item)' in view and
            'if(retained==null)layer.addView(field,FrameLayout.LayoutParams(0,0))' in view and
            'importapp.smallthingz.nativecomponents.reverb.LibraryRenameItem' in model and
            re.search(r'data\s+class\s+NativeItem\s*\([^{}]*?\)\s*:\s*ConfirmationAction\s*,\s*LibraryRenameItem\b', screen.read_text()),
            'missing supplier rename ViewGroup or NativeItem implementation')
    for edge in ('importapp.smallthingz.nativecomponents.reverb.NativeLibraryRenameField',
                 'NativeLibraryRenameField.prepare(fields,visual.items,previewCatalog.model!=null,dark,null,reverbTypography)',
                 'rename?.place(visual.items,geometry)',
                 'NativeLibraryRenameField.prepare(checkNotNull(fieldsHost),items,catalog.model!=null,dark,::dispatch,reverbTypography,liveMount=renameLiveMount,submit=renameEditorSubmit)',
                 'rename?.place(placedItems,geometry)', 'fieldsHost?.let(NativeLibraryRenameField::retire)'):
        require(edge in host, 'missing rename window edge: ' + edge)
    require('field.bind(item,message,dark,typography)' in view and
            'typography.bindRole(support,TextViewTypography.BODY_SMALL)' in view,
            'missing rename support typography')
    require('@JvmStaticfunmeasureParts(layer:FrameLayout,width:Int):Long{' in view and
            'valfield=checkNotNull(layer.findViewWithTag<NativeLibraryRenameField>(groupTag))'
            'field.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))'
            'valoutline=field.editor.measuredHeightreturn(outline.toLong()shl32)or(field.measuredHeight-outline).toLong()' in view,
            'missing packed rename outline/support')
    require('field.submit=if(grant!=null)submitelsenull' in view and
            'submit?.invoke(owner,editor.text.toString())' in view,
            'disconnected live rename editor submit')
    layout = compact(renderer).partition('catalog.layout(&self.page,&mutscene,trim,|kind,width|{')[2].partition('})?;None}else{')[0]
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
    check_port_lookup(code, 'self.clearance.as_obj()', 'measureCalibrationRow', CLEARANCE_PORT)
    require(SETTINGS_DIAL[1:-1] not in code and
            'self.fields_host.as_obj().into(), fit_width.into(), action_width.into(), rtl.into(), (self.page.route == "onboarding").into()' in code,
            'wrong clearance measurement host')


def check_visualization_mailbox(inputs, root, *, java=False):
    supplier = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1]
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'wrong selected visualization mailbox input: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    if java:
        box, owners = (selected(supplier / (n + '.java')) for n in ('IdentityFrameMailbox', 'IdentityOwnerRegistry'))
        registration = box.partition('classRegistration<T,F>{')[2].partition('privateRegistration(')[0]
        require('privatefinalAtomicReference<F>pending=newAtomicReference<>();' in registration and
                'privatefinalIdentityOwnerRegistry<T>owners=newIdentityOwnerRegistry<>();' in box and
                'returnactive=newRegistration<>(owner,++lastEpoch);' in box and 'newRegistration<>(next,++lastEpoch)' in box and
                'registration.pending.set(frame);returnisCurrent(registration);' in box and 'returnactive==registration;' in box and
                'Fframe=r.pending.getAndSet(null);if(frame!=null&&isCurrent(r))consume.accept(r.owner,frame);' in box,
                'disconnected visualization registration or pending slot')
        require('if(owners.get(i)==owner){owners.remove(i);' in owners and
                'removeIdentity(owner);owners.add(owner);active=owner;' in owners and
                'active=last==0?null:owners.get(last-1);' in owners, 'disconnected visualization owner identity')
        return
    service = selected(main / 'ReverbService.kt')
    identity = selected(main / 'CaptureReadIdentity.kt')
    names = {'IdentityFrameMailbox', 'IdentityOwnerRegistry'}
    retained = (root / 'scripts/native-core.gradle').read_text().partition("def retained = '''")[2].split("'''", 1)[0].splitlines()
    require({'ReverbService', 'CaptureReadIdentity'} <= set(retained) and names.isdisjoint(retained) and
            all(p == supplier / (p.stem + '.java') for p in inputs if p.stem in names) and
            'classIdentityOwnerRegistry' not in service and not (main / 'IdentityFrameMailbox.kt').exists(),
            'retired visualization mailbox owner')
    require('importapp.smallthingz.nativecomponents.reverb.IdentityFrameMailbox' in service and
            'visualizationCallbacks=IdentityFrameMailbox<VisualizationCallback,VisualizationFrame>()' in service and
            'valvisualizationEpoch=visualizationCallbacks.currentEpoch()' in service and
            'System.nanoTime(),visualizationEpoch),requested)' in service and
            'funbelongsToVisualizationEpoch(epoch:Long):Boolean=visualizationEpoch==epoch' in identity and
            'valid=packet.lease.identity' in service.partition('funconsumeQueuedCapture(')[2].partition('publishVisualization(bytes,0,packet.byteCount,slot,id)')[0] and
            'publishVisualization(bytes,0,packet.byteCount,slot,id)' in service and
            'valregistration=visualizationCallbacks.currentRegistration()?:return'
            'if(!read.belongsToVisualizationEpoch(registration.epoch))return' in service,
            'disconnected capture read or visualization epoch')
    schedule = 'visualizationDispatchScheduled.compareAndSet(false,true)'
    require('deliverVisualizationFrame:BiConsumer<VisualizationCallback,VisualizationFrame>=BiConsumer{' in service and
            'if(visualizationFrameMayDeliver(frame.captureCommandGeneration,frame.captureContinuityGeneration,' in service and
            'captureContinuityGeneration.get(),serviceDestroying)){callback.frame(frame)}' in service and
            'if(!visualizationCallbacks.publish(registration,frame))returnif(' + schedule +
            '){mainHandler.post(visualizationDispatcher)}' in service and
            'visualizationCallbacks.dispatchPending(deliverVisualizationFrame)visualizationDispatchScheduled.set(false)'
            'if(visualizationCallbacks.hasPending()&&' + schedule + '){mainHandler.post(this)}' in service and
            'visualizationCallbacks.clearAll()mainHandler.removeCallbacks(visualizationDispatcher)' in service,
            'disconnected visualization mailbox delivery or coalescing')


def check_library_window_owners(inputs, root, window):
    lib = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    model, host = lib / 'NativeLibraryWindow.kt', lib / 'NativeLibraryWindowHost.kt'
    require({p for p in inputs if p.name in {model.name, host.name}} == {model, host},
            'missing selected Library window model/host (or shadowed)')
    for path, calls in ((model, ('open','close','publish','request','retainPage','releasePage')),
                        (host, ('poll','inspect','completePlacement')), (window, ('presentWithTrim',))):
        code = path.read_text()
        require(all('LibraryWindowBridge.' + m + '(' in code for m in calls),
                f'missing selected Library window calls in {path.name}')
    require(declared_package(host.read_text()) == declared_package(model.read_text()) == SUPPLIER[1:-1].replace('/', '.'),
            'wrong Library window owner')
    code = re.sub(r'\s+', '', host.read_text())
    require('funpacket(base:ByteArray,items:List<PhysicalActionItem>)' in code and
            'if(count==buf.size)bufelsetoByteArray()' in code and
            'out.write(base);out.writeByte(4);out.writeLong(page(m).token)' in code and
            'out.writeInt(m.itemRows[item.id]?.plus(1)?:0)' in code and 'returnbytes.finish()' in code,
            'disconnected Library packet writer')
    require('import ' + SUPPLIER[1:-1].replace('/', '.') + '.NativeLibraryWindowHost' in window.read_text() and
            'catalog = NativeLibraryWindowHost()' in window.read_text(), 'disconnected mounted Library window host')


def check_playback_transport(inputs, root, *, java=False):
    lib = root / SUPPLIER_ROOT
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def checked(path, *edges):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing or shadowed playback transport: ' + path.name)
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        pkg = 'app.smallthingz.reverb' if path.parent in (app, main) else SUPPLIER[1:-1].replace('/', '.')
        require(declared_package(raw) == pkg and all(edge in code for edge in edges),
                'disconnected playback transport: ' + path.name)
        return code
    if java:
        package = lib / 'java' / SUPPLIER[1:-1]
        checked(package / 'InlinePlaybackSeekQueue.java', 'Integerrequest(intposition,booleanresumePlayback)',
                'Integercompleted()', 'if(hasQueued)', 'voidcancel()')
        checked(package / 'RecordingPlaybackOwnership.java', 'InlinePlaybackSeekQueueseeks=newInlinePlaybackSeekQueue()',
                'returncurrent(token)&&transportIntentRevision==intentToken;', 'nextGeneration.getAsLong()')
    else:
        require(not any(p.name == 'RecordingPlaybackOwnership.kt' for p in inputs), 'retired playback transport')
        checked(lib / 'kotlin' / SUPPLIER[1:-1] / 'RecordingPlaybackPresentation.kt',
                'playing->RecordingPlaybackPhase.PLAYING', 'wantsPlayback->RecordingPlaybackPhase.PREPARING')
        source = checked(app / 'PlaybackMediaSource.kt', 'funopenInlinePlayerMediaSource(')
        require('classInlinePlaybackSeekQueue' not in source, 'app still owns the seek queue')
        checked(main / 'RecordingPlaybackService.kt', 'RecordingPlaybackOwnership(RecordingPlayback::nextGeneration)',
                'if(currentPlayer(token,current)&&ownership.seeks.pending)', 'valqueued=ownership.seeks.completed()',
                'if(queued!=null)current.seekTo(queued)', 'recordingPlaybackPhase(playing,ownership.wantsPlayback)')
        checked(app / 'NativeLibraryRange.kt', 'recordingPlaybackPhase(service.playing,service.wantsPlayback)==RecordingPlaybackPhase.PREPARING')


def check_curve_text_geometry(inputs, root, *, java=False):
    lib = root / SUPPLIER_ROOT
    name = 'FrequencyCurveLabels.java' if java else 'NativeFrequencyCurveSurface.kt'
    owner = lib / ('java' if java else 'kotlin') / SUPPLIER[1:-1] / name
    require({p for p in inputs if p.stem == owner.stem} == {owner}, 'missing or shadowed graph label geometry')
    raw = owner.read_text()
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    edges = ('DB=8,HZ=13,COUNT=18', 'm[i]=l-8*dp-m[i]', 'm[HZ]=l;m[HZ+4]=last;',
             'x>=previous+gap&&x+w<=last-gap', 'm[HZ+i]=Float.NaN') if java else (
             'FloatArray(FrequencyCurveLabels.COUNT)', 'FrequencyCurveLabels.preferredHeight(',
             'plotMetrics[FrequencyCurveLabels.DB+i]=paint.measureText(DB_LABELS[i])',
             'plotMetrics[FrequencyCurveLabels.HZ+i]=paint.measureText(HZ_LABELS[i])',
             'FrequencyCurveLabels.place(plotMetrics,w,plotDensity,valueHeight,hzHeader,dbHeader)')
    require(declared_package(raw) == SUPPLIER[1:-1].replace('/', '.') and all(x in code for x in edges),
            'disconnected graph label geometry: ' + name)
    if not java:
        cpp = (lib / 'cpp/settings_curve.cpp').read_text()
        require('dbLabelsAt=8, hzLabelsAt=13, labelEnd=18' in cpp and 'measured=metricCount==labelEnd' in cpp,
                'inconsistent graph measurement packet')
        current = cpp.partition('if (measured) {')[2].partition('} else {')[0]
        require(all(edge in current for edge in ('std::max(0.f,width-labelWidth),m[6]+m[7]', 'm[dbLabelsAt+i]', 'V(paint,size,ticks); V(paint,color,muted);',
                    'm[hzLabelsAt+i]; if (!std::isfinite(x)) continue;', 'V(canvas,text,label,x,height-m[4],paint)'))
                and 'MEASURE(' not in current, 'missing measured graph labels')


def check_playback_observation(inputs, root, *, java=False):
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def selected(path, *edges):
        require({p for p in inputs if p.stem == path.stem} == {path},
                'missing or shadowed playback observer: ' + path.name)
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        pkg = SUPPLIER[1:-1].replace('/', '.') if java else 'app.smallthingz.reverb'
        require(declared_package(raw) == pkg and all(x in code for x in edges),
                'disconnected playback observer: ' + path.name)
    if java:
        selected(root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'PlaybackPositionObservers.java',
                 'returnfirst!=null||(owners!=null&&!owners.isEmpty());', 'if(owner==first)return;',
                 'table.put(first,Boolean.TRUE);table.put(owner,Boolean.TRUE);owners=table;first=null;',
                 'if(owner!=first)return;first=null;}onChanged.run();')
    else:
        require(not any(p.name == 'PlaybackPositionObservers.kt' for p in inputs), 'retired playback observer selected')
        selected(main / 'RecordingPlayback.kt', 'importapp.smallthingz.nativecomponents.reverb.PlaybackPositionObservers',
                 'PlaybackPositionObservers{service?.positionObservationChanged()}', 'positionObservers.observe(token,visible)',
                 'funpositionObserved():Boolean=positionObservers.observed')
        selected(main / 'RecordingPlaybackService.kt', 'if(playing&&RecordingPlayback.positionObserved())main.postDelayed(this,250L)',
                 'main.removeCallbacks(progress)if(playing&&RecordingPlayback.positionObserved())main.post(progress)')
        selected(app / 'NativeLibraryScreen.kt', 'RecordingPlayback.observePosition(this,resumed&&attached&&range!=null)',
                 'RecordingPlayback.observePosition(this,false)')


def check_frequency_stream(inputs, root, *, java=False):
    lib = root / SUPPLIER_ROOT
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def owns(p, *edges):
        require({f for f in inputs if f.stem == p.stem} == {p}, 'missing or shadowed curve input: ' + p.name)
        raw = p.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == ('app.smallthingz.reverb' if p.parent == app else SUPPLIER[1:-1].replace('/', '.'))
                and all(edge in code for edge in edges), 'disconnected curve stream: ' + p.name)
        return code
    if java:
        j = owns(lib / 'java' / SUPPLIER[1:-1] / 'FrequencyCurveInputView.java',
                 'extendsView', 'if(hasCurvePointer())releaseTo(DRAINING)',
                 'if(pointer==IDLE)returnfalse;', 'finalbooleanonTouchEvent(MotionEventevent)',
                 'booleansubmit=hasCurvePointer()&&finishCurveDrag();releaseTo(IDLE);if(submit){emitSelection();performClick();}',
                 'voidonDetachedFromWindow(){cancelCurveEdit();releaseTo(IDLE);super.onDetachedFromWindow();}')
        require('if(index<0)cancelDrag()' in j and 'event.getPointerCount()!=1))cancelDrag()' in j,
                'wrong curve pointer revocation')
    else:
        owns(lib / 'kotlin' / SUPPLIER[1:-1] / 'NativeFrequencyCurveSurface.kt', ':FrequencyCurveInputView(context)')
        actor = owns(lib / 'kotlin' / SUPPLIER[1:-1] / 'NativeSettingsCurve.kt', ':NativeFrequencyCurveSurface(context)',
                     'gesture.begin(x,y,plot,radius,slop)', 'if(model?.revision!=next.revision)cancelDrag()',
                     'if(!gesture.active&&hasCurvePointer())cancelDrag()', 'overridefunfinishCurveDrag()=gesture.finishSelection()',
                     'overridefuncancelCurveEdit()=gesture.cancel()', 'overridefunemitSelection()')
        require('funonTouchEvent' not in actor, 'app still owns curve stream')


def check_frequency_plot(inputs, root):
    """Check both consumers of the measured surface, and the native paint attached to it."""
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    lib = root / SUPPLIER_ROOT
    def selected(path, *required):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing or shadowed graph: ' + path.name)
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        package = 'app.smallthingz.reverb' if path.parent == app else SUPPLIER[1:-1].replace('/', '.')
        require(declared_package(raw) == package and all(item in code for item in required),
                'disconnected frequency plot: ' + path.name)
        return code
    selected(lib / 'kotlin' / SUPPLIER[1:-1] / 'NativeSettingsCalibrationSlots.kt', 'NativeSettingsCurve(layer.context,curveIds)', 'graph.bind(item,dark)')
    selected(app / 'ClearanceDialBinding.kt',
             'pointValue=R.string.silence_curve_accessibility_value,', 'previousId=R.id.silence_curve_previous_point_action,',
             'higherHzLabel=R.string.silence_curve_higher_frequency,')
    shared = lib / 'kotlin' / SUPPLIER[1:-1]
    selected(shared / 'NativeOnboardingCalibrationBodySlots.kt', '"settings-curve"->OnboardingCurveSlot(context,curveIds)',
             'view=NativeSettingsCurve(context,ids)', 'bind(item:FrequencyCurveItem,dark:Boolean,dispatch:((String)->Unit)?){'
             'send=dispatchview.bind(item,dark,inputAllowed=dispatch!=null)')
    selected(shared / 'SilenceCurvePoints.kt', 'dataclassSilencePoint(valhz:Int,valdb:Int)',
             'fundefaultSilenceCurvePoints():List<SilencePoint>=listOf(')
    selected(shared / 'SilenceCurveGesture.kt', 'valowner=drag?:returnfalsedrag=nullcapture(owner)acceptCurrentModel()',
             'funfinishSelection():Boolean=endDrag{}', 'if(current.hz!=hz||current.db!=db)',
             'SilenceCurveEdit(points.toList(),selected,points!=it.original)')
    selected(app / 'NativeScreen.kt', 'overridevalcurve:NativeSettingsCurveModel?', ',FrequencyCurveItem')
    selected(shared / 'NativeSettingsCurve.kt', 'funbind(item:FrequencyCurveItem', 'gesture.bind(next.points,next.selected,item.enabled&&inputAllowed)',
             'if(!isEnabled)returnsuper.performAccessibilityAction(action,arguments)', 'ids.previousId->gesture.selectPoint(gesture.selected-1)',
             'ids.higherHzId->gesture.adjustFrequency(1)!=null', 'if(event.isShiftPressed)gesture.adjustFrequency(step)!=null',
             'publish("${model?.revision}:${gesture.selected}:${p.hz}:${p.db}")', ':NativeFrequencyCurveSurface(context)',
             'bindPlot(next.peaks,next.maximumHz,dark,item.enabled)', 'packedCurvePoints()=gesture.packedPoints()',
             'plot=SilenceCurvePlot(plotMetrics[0],plotMetrics[1],plotMetrics[2],plotMetrics[3])')
    surface = selected(lib / 'kotlin' / SUPPLIER[1:-1] / 'NativeFrequencyCurveSurface.kt',
                       'NativeSurfaceMaterial.FILLED_FILL)', 'NativeSurfaceMaterial.NEUTRAL_INK)',
                       'NativeSurfaceMaterial.MUTED_INK)', 'for(vinpeaks)', 'next[i]=v',
                       'if(next!=null)bins=next', 'SettingsCurve.layout(plotMetrics,')
    draw = surface.split('overridefunonDraw(canvas:Canvas)', 1)[-1]
    require('packedCurvePoints(),bins,selectedCurvePoint,maximumHz,' in draw and
            'ink,muted,primary,paintedEnabled)' in draw and 'peaks' not in draw, 'wrong frequency plot sample')
    cmake = (lib / 'reverb-android.cmake').read_text()
    require('"${reverb_app_platform}/cpp/settings_curve.cpp"' in cmake, 'disconnected native graph target')
    cpp = (lib / 'cpp/settings_curve.cpp').read_text()
    require(all(k in cpp for k in ('V(paint,color,ink); V(paint,size,values)', 'tint(muted,38)', 'tint(muted,32)',
                                   'tint(muted,66)', 'tint(muted,35)', 'tint(muted,100)', 'enabled?accent:muted'))
            and cpp.count('V(paint,color,muted); V(canvas,text,label,') == 2, 'wrong native graph palette')


def check_home_buffer_readouts(inputs, root, *, java=False):
    pkg = SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def selected(path, package, *edges):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing or shadowed Home readout: ' + path.name)
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == package and all(edge in code for edge in edges), 'disconnected Home readout: ' + path.name)
    if java:
        selected(root / SUPPLIER_ROOT / 'java' / pkg / 'NativeHomeReadouts.java', pkg.replace('/', '.'),
                 'intbits=Float.floatToIntBits(seconds)', '&&this.bytes==bytes&&label.equals(disabledLabel)',
                 'Objects.requireNonNull(rows.render(mode,disabled,seconds,bytes,disabledLabel))',
                 'cached=result;returnresult;')
    else:
        require(not any(p.name == 'NativeHomeReadouts.kt' for p in inputs), 'retired Home readout source')
        selected(app / 'NativeHomeScreen.kt', 'app.smallthingz.reverb', 'NativeHomeReadouts(ReverbBufferReadoutRows)',
                 'readouts.invalidate()lastPage=null', 'vals=statevaldisplayed=if(started)blob.renderedBufferelseslot',
                 'valb=s?.buffer(displayed)valrecording=b?.enabled==true&&s?.listening==true&&s.active==displayed',
                 'if(s!=null&&b!=null){valreadout=readouts.items(s.retention,!b.enabled,b.seconds,b.bytes,text(R.string.buffer_disabled))'
                 'add(readout.primary)if(recording||b.full)readout.secondary?.let{add(it)}}')
        selected(app / 'CaptureExportDelivery.kt', 'app.smallthingz.reverb',
                 'classCaptureBufferReadoutItems(valprimary:NativeItem,valsecondary:NativeItem?)',
                 'NativeHomeReadouts.Rows<RetentionMode,CaptureBufferReadoutItems>',
                 'withCaptureBufferReadout(mode,disabled,seconds,bytes,disabledLabel){primary,secondary->'
                 'CaptureBufferReadoutItems(NativeItem("home.primary",primary,kind="text"),'
                 'secondary?.let{NativeItem("home.secondary",it,kind="text")},)', 'if(disabled)returnoutput(disabledLabel,null)',
                 'if(retentionMode==null)returnoutput("—",null)')


def check_calibration_label_typography_sources(app, owner, java, rust):
    def compact(s):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', s))
    app, owner, java, rust = map(compact, (app, owner, java, rust))
    require('NativeCalibrationPressButton.Ids(R.drawable.reverb_icon_close,R.string.silence_sampling,'
            'R.string.silence_calibration_hint,reverbTypography,)' in app,
            'disconnected calibration label typography app port')
    require('privatevaltypography:TextViewTypography?' in owner and
            'constructor(closeGlyph:Int,sampling:Int,hint:Int):this(closeGlyph,sampling,hint,null)' in owner and
            'internalfunbindLabel(button:NativeCalibrationPressButton){'
            'typography?.bindRole(button,TextViewTypography.LABEL)}' in owner,
            'disconnected calibration label typography resource ownership')
    require('if(!TextUtils.equals(text,item.label))text=item.labelif(!current(pass))returnfalse'
            'ids.bindLabel(this)if(!current(pass))returnfalsebindCancelGlyph()' in owner,
            'disconnected calibration label typography live text')
    require('overridefunonMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){'
            'if(!retired)ids.bindLabel(this)textDirection=if(layoutDirection==LAYOUT_DIRECTION_RTL)TEXT_DIRECTION_RTLelseTEXT_DIRECTION_LTRsizeActionContent(' in owner and
            'super.onMeasure(widthMeasureSpec,heightMeasureSpec)' in owner,
            'disconnected calibration label typography measurement')
    require('staticfinalintLABEL=8;' in java and
            'publicvoidbindRole(TextViewview,inttoken)' in java and
            'intparagraphDirection=token==LIBRARY_DATE_HEADER?' in java and
            'bind(view,token,null,paragraphDirection);' in java and
            'Label=8,' in rust and 'Self::Label=>Recipe::new(14.,20.,600,0.1,Default,false),' in rust,
            'disconnected calibration label typography canonical metric-only role')


def check_calibration_pulse_sources(inputs, root):
    lib = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def edges(path, *parts):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing or shadowed calibration pulse: ' + path.name)
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == ('app.smallthingz.reverb' if path.parent == app else SUPPLIER[1:-1].replace('/', '.'))
                and all(part in code for part in parts), 'disconnected calibration pulse: ' + path.name)
        return code
    owner = edges(lib / 'NativeCalibrationPressButton.kt', 'item:CalibrationActionItem',
          'privatefuncurrent(pass:Long)=!retired&&publication==pass', 'valpass=++publication',
          'if(!isEnabled||!live){cancelSample()if(!current(pass))returnfalse}',
          'valactive=(timed||holding)&&!retired&&live&&isAttachedToWindow&&isShown&&windowVisibility==VISIBLE',
          'if(active&&target!=null)fill.retarget(target)elsefill.snap(target?:0f)',
          'if(!active||target!=null||!ValueAnimator.areAnimatorsEnabled()){stopPulse()}elseif(heldPulse==null)',
          'ValueAnimator.ofFloat(.45f,1f)', 'heldPulse=pulsepulse.duration=900L',
          'pulse.repeatMode=ValueAnimator.REVERSEpulse.repeatCount=ValueAnimator.INFINITE',
          'pulse.interpolator=AccelerateDecelerateInterpolator()',
          'if(heldPulse===pulse){heldOpacity=it.animatedValueasFloatinvalidate()}',
          'progressPaint.alpha=(Color.alpha(progressColor)*heldOpacity).roundToInt()',
          'heldPulse=nullheldOpacity=.7fif(pulse!=null){pulse.removeAllUpdateListeners()pulse.cancel()}',
          'funretire(){retired=truesettleColors()stopPulse()', 'funonDetachedFromWindow(){settleColors()stopPulse()',
          'ViewCompat.setStateDescription(this,if(holding||timed)progress?.let',
          'cancelButtonPress=timedsampledPointer=event.getPointerId(0)')
    draw = owner.partition('overridefunonDraw(canvas:Canvas)')[2].partition('overridefun')[0]
    require(draw and all(edge not in draw for edge in ('SystemClock','cos(','postInvalidateOnAnimation','ValueAnimator')),
            'draw owns a second calibration pulse')
    edges(app / 'ClearanceDialBinding.kt', 'NativeCalibrationPressButton.Ids(R.drawable.reverb_icon_close,'
          'R.string.silence_sampling,R.string.silence_calibration_hint,reverbTypography,)')
    # The actual Java provider remains selected by the independent Javac receipt.
    check_calibration_label_typography_sources((app / 'ClearanceDialBinding.kt').read_text(),
            (lib / 'NativeCalibrationPressButton.kt').read_text(),
            (root / SUPPLIER_ROOT / 'java' / (TEXT_PORT[1:-1] + '.java')).read_text(),
            (root / RENDERER_SRC / 'typography.rs').read_text())
    edges(lib / 'NativeSettingsCalibrationSlots.kt','NativeCalibrationPressButton(layer.context,pressIds,progressClock)', 'valparent=press.parentif(!press.bindCurrent(item,dark,preview=preview)||button!==press||press.parent!==parent)returnnullpress')
    edges(lib / 'NativeOnboardingCalibrationBodySlots.kt', '"settings-calibration"->OnboardingPressSlot(context,pressIds)',
          'view=NativeCalibrationPressButton(context,ids)', 'bind(item:CalibrationActionItem,dark:Boolean,dispatch:((String)->Unit)?){'
          'send=dispatchif(view.bindCurrent(item,dark,inputAllowed=dispatch!=null))view.exposeInput(dispatch!=null)')
    edges(app / 'NativeScreen.kt', 'overridevalcalibrationProgress:Float?', 'overridevalcalibrationSampleId:Long?',
          'CompressionActionItem,CalibrationActionItem', 'overridevalclearanceSession:', 'SettingsTileRowItem,ClearanceDialItem')
    edges(app / 'NativeReverbWindow.kt', 'NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve,ReverbCalibrationFaceIds.press,clearanceDialResources,dispatch=::dispatch,)',
          'valdialAllowed=if(item.kind=="settings-clearance"){clearanceMounted=true!showingAbout&&sheet==null&&!anchoredMenu.active}elsetrue',
          'calibrationSlots.bind(checkNotNull(fieldsHost),item,dark,geometry,offset,dialAllowed=dialAllowed)')


def check_compression_expansion_sources(inputs, root, *, java=False):
    base = root / SUPPLIER_ROOT
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    pkg = SUPPLIER[1:-1]
    def edges(path, *tokens):
        require({p for p in inputs if p.stem == path.stem} == {path},
                'missing or shadowed compression motion input: ' + path.name)
        raw = path.read_text()
        text = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == ('app.smallthingz.reverb' if path.parent == app else pkg.replace('/', '.')) and
                all(token in text for token in tokens), 'disconnected compression motion: ' + path.name)
    if java:
        edges(base / 'java' / pkg / 'CompressionRevealSpring.java',
              'displacement=(double)(value-next);','doubledecay=Math.exp(-20*t);',
              'value=(float)(goal+position*decay);velocity=(float)((slope-20*position)*decay);')
        return
    edges(base / 'kotlin' / pkg / 'NativeCompressionExpansion.kt',
          'privatevalsize=CompressionRevealSpring(1.0)', 'privatevalfade=CompressionRevealSpring(.01)',
          'if(!targetVisible)retained=retained?.let{rows.disable(it)}',
          'returnrows.withItems(page,rows.items(page).toMutableList().apply{add(index+1,item)})',
          'if(pending!==callback)returnpending=null',
          'size.frame(playTime,scale<=0f)fade.frame(playTime,scale<=0f)')
    edges(app / 'NativeScreen.kt','objectReverbCompressionRows:NativeCompressionExpansion.Rows<NativePage,NativeItem>',
          'funitems(page:NativePage)=page.items','fundisable(item:NativeItem)=item.copy(enabled=false)',
          'funwithItems(page:NativePage,items:List<NativeItem>)=page.copy(items=items)')
    edges(app / 'NativeReverbWindow.kt','NativeCompressionExpansion(host,ReverbCompressionRows)',
          'compressionExpansion.bind(page,"flac")','compressionExpansion.visualPage(page)')
    edges(base / 'kotlin' / pkg / 'NativeOnboardingPagerHost.kt','if(index==2)NativeCompressionExpansion(viewport,rows)',
          'compression?.bind(page,"compression")','compression?.previewHeight(natural)','compression?.close()')


def check_about_repository_sources(inputs, root, *, java=False):
    base = root / SUPPLIER_ROOT
    package = 'app.smallthingz.nativecomponents.reverb'
    def compact(text):
        return re.sub(r'\s+', '', re.sub(r'^\s*//[^\n]*|/\*[\s\S]*?\*/', '', text, flags=re.M))
    def selected(path, pkg):
        require({p for p in inputs if p.name == path.name} == {path}, f'missing or shadowed About repository input: {path.name}')
        raw = path.read_text()
        require(declared_package(raw) == pkg, f'wrong About repository package: {path.name}')
        return raw

    if not java:
        app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
        lib = base / 'kotlin' / SUPPLIER[1:-1]
        def edges(path, owner, *tokens):
            code = compact(selected(path, owner))
            require(all(token in code for token in tokens), 'disconnected About repository caller: ' + path.name)
            return code
        bindings = edges(app / 'ReverbAboutBindings.kt', 'app.smallthingz.reverb',
              'launchIntent:(Intent)->Unit=host.activity::startActivity',
              'NativeAboutScreen({host.activity},{host.effectiveDark},aboutIds,{reverbTypography}',
              'NativeItem("identity",host.activity.getString(R.string.app_name),version.value,kind="heading")',
              'NativeItem("repository",host.activity.getString(R.string.github_repo),"SmallThingz/reverb")',
              'NativeItem("nav:back",host.activity.getString(R.string.close))',
              'NativeAboutBackdrop.restore(state,{id,label,value,kind,enabled,checked->NativeItem(id,label,value,kind,enabled,checked)},'
              '{title,items->NativePage(title,items)}')
        require('NativeAboutScreen.Ids(R.style.NativeAboutLight,R.style.NativeAboutDark,R.id.about_scroll,R.id.about_name,'
                'R.id.about_version,R.id.about_error,R.id.about_repository,R.id.about_handle,R.string.about_version,'
                'R.layout.native_about_sheet,R.drawable.ic_github,R.string.native_about_title,R.string.github_repo,' in bindings,
                'disconnected About repository resource bindings')
        edges(lib / 'NativeAboutScreen.kt', package, '):NativeScreen<P>,AboutRoute.Host',
              'overridefunpage():P=publish(version)', 'privatevalversion=lazy{',
              'dialogFactory?.let{returnit(theme)}ReverbNativeLibraries.loadRenderer()'
              'returnDialogFeedbackJni.createAboutRepositoryDialog(click,activity,theme,ids.layout,ids.repository,'
              'ids.githubIcon,activity.getString(ids.title),activity.getString(ids.repositoryTitle),"SmallThingz/reverb",typography())',
              'route.start(dark())','route.theme(dark())','versionLabel.text=version.value',
              'port.bindRole(name,TextViewTypography.HEADLINE)port.bindRole(versionLabel,TextViewTypography.BODY_MEDIUM)',
              'onBackPressedDispatcher.addCallback(callback)returnRunnable(callback::remove)')
        edges(lib / 'NativeAboutBackdrop.kt', package,
              'valplan=AboutBackdrop.replay(bytes,state.getInt("scroll"))?:returnnull',
              'valitems=List((plan.size-3)/4)', 'returnNativeAboutBackdrop(route,page(title,items),plan[0])')
        edges(app / 'NativeReverbWindow.kt','app.smallthingz.reverb',
              'if(route=="about"&&packet==null)restoreNativeAboutBackdrop(restoredBackdrop)elsenull',
              'present(backdrop.route,backdrop.page.copy(editorsReady=false))',
              'if(showingAbout&&scroll===viewport)viewport.scrollTo(0,backdrop.scroll)')
        edges(root / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt','app.smallthingz.reverb',
              '"about"->createNativeAboutScreen(host)', 'as?NativeAboutScreen<*>)?.mountedCloseControl()')
        return
    directory = base / 'java' / SUPPLIER[1:-1]
    bridge = selected(directory / 'DialogFeedbackJni.java', package)
    check_supplier_source(bridge, MIGRATED[ABOUT])
    require('@KeeppublicfinalclassDialogFeedbackJni' in compact(bridge), 'unkept About repository bridge')
    row = compact(selected(directory / 'AboutRepositoryRow.java', package))
    route = compact(selected(directory / 'AboutRoute.java', package))
    port = compact(selected(directory / 'TextViewTypography.java', package))
    rules = compact((root / 'native-components/platform/android/consumer-rules.pro').read_text())
    renderer = compact((root / RENDERER_SRC / 'about.rs').read_text())
    paint = compact((root / RENDERER_SRC / 'typography.rs').read_text())
    core = compact((base / 'cpp/about_route.cpp').read_text())
    old, sep, current = renderer.partition('fnJava_app_smallthingz_nativecomponents_reverb_DialogFeedbackJni_' + ABOUT_CREATE + '<')
    require(sep and 'letscene=ui!{button(' in old and 'fnrow_text' in old and
            'letlabel=text.try_to_string(env)?;letnode=ui!{text(IRect::new(0,0,1,1),None,&label)};'
            'AndroidTarget::new(env,row).with_actions(|_|None).render(&node)' in old and
            'let(dialog,host)=dialog_and_slot(env,&activity,&title,theme,layout,link_slot)?;' in current and
            'letcontext=env.call_method(&host,jni_str!("getContext")' in current and
            'env.new_object(jni_str!("' + ABOUT_ROW[1:-1] + '"),jni_sig!("' + CURRENT_MANAGED[ABOUT_ROW]['<init>'] +
            '"),&[(&context).into(),github_icon.into()])?' in current and
            'letheading=row_text(env,&row,&repository_title)?;letsubtitle=row_text(env,&row,&slug)?;' in current and
            'env.call_method(&row,jni_str!("bind"),jni_sig!("' + CURRENT_MANAGED[ABOUT_ROW]['bind'] +
            '"),&[(&heading).into(),(&subtitle).into(),(&typography).into(),(&listener).into()])?;' in current and
            'env.call_method(&host,jni_str!("addView"),jni_sig!("(Landroid/view/View;II)V"),&[(&row).into(),(-1).into(),(-2).into()])?' in current,
            'disconnected About repository mount')
    require('intTITLE_SMALL=4;' in port and 'intBODY_SMALL=10;' in port and
            '4=>Self::Choice' in paint and '10=>Self::BodySmall' in paint and
            'Self::Choice=>Recipe::new(14.,20.,500,0.1,Sans,true)' in paint and
            'Self::BodySmall=>Recipe::new(12.,16.,400,0.,Default,false)' in paint,
            'disconnected About repository typography')
    require(all(edge in row for edge in (
        'getChildAt(1)!=title||getChildAt(2)!=slug', 'prepare(title);prepare(slug);',
        'typography.bindRole(title,TextViewTypography.TITLE_SMALL);typography.bindRole(slug,TextViewTypography.BODY_SMALL);setOnClickListener(listener);',
        'text.setClickable(false);', 'text.setFocusable(false);', 'setFocusable(true);',
        'width-2*dp(18)', 'intglyph=dp(24);', 'Math.min(glyph,inner)', 'inner-icon.getMeasuredWidth()-dp(14)',
        'MeasureSpec.AT_MOST', 'MeasureSpec.UNSPECIFIED', 'title.measure(textSpec,freeHeight);slug.measure(textSpec,freeHeight);',
        'Math.max(dp(48),content+2*dp(15))', 'rtl?getWidth()-pad-w:pad', 'rtl?x-gap:icon.getRight()+gap',
        'place(title,start,y,rtl);place(slug,start,title.getBottom(),rtl);', 'x=rtl?start-width:start',
        'title.setTextColor(ink);slug.setTextColor(secondary!=null?secondary:defaultSlug);', '20f*getResources().getDisplayMetrics().density',
        'ReverbMaterialBinding.foregroundGrain(this)', 'newDrawable[]{fill,grain}')),
        'disconnected About repository row')
    host = (root / 'scripts/build_native_core_host.sh').read_text()
    require('classes+=(AboutRoute)' in host and 'sources+=("$java/$cls.java")' in host and
            '"$JAVA_HOME/bin/javac" -classpath "$ANDROID_JAR" -proc:none -h "$tmp" -d "$tmp" "${sources[@]}"' in host and
            'AboutRepositoryRow' not in host and 'AboutRepositoryRow' not in route and
            'interfaceRepositoryPalette{voidpalette(ColorStateListprimary,ColorStateListmuted,booleandark);}' in route and
            'if(!(childinstanceofRepositoryPalette))return;' in route and
            'classAboutRepositoryRowextendsFrameLayoutimplementsAboutRoute.RepositoryPalette{' in row and
            '@Overridepublicvoidpalette(ColorStateListprimary,ColorStateListsecondary,booleandark)' in row,
            'disconnected About repository header closure')
    implementers = {p for p in inputs if p.parent == directory and
                    re.search(r'\bimplements\s+[^{};]*\bRepositoryPalette\b', p.read_text())}
    require(implementers == {directory / 'AboutRepositoryRow.java'}, 'unexpected About repository palette implementer')
    require('elsec.call(self,id.repositoryPalette,link,dark);' in core and
            'Contextcontext=child.getContext();' in route and
            'primary=context.getColor(dark?android.R.color.system_on_surface_dark:android.R.color.system_on_surface_light)' in route and
            'muted=context.getColor(dark?android.R.color.system_on_surface_variant_dark:android.R.color.system_on_surface_variant_light)' in route and
            '((RepositoryPalette)child).palette(ColorStateList.valueOf(primary),ColorStateList.valueOf(muted),dark);' in route,
            'disconnected About repository ink')
    require('-keep,allowoptimizationclass'+package+'.AboutRepositoryRow{public<init>(android.content.Context,int);'
            'publicvoidbind(android.widget.TextView,android.widget.TextView,'+package+'.TextViewTypography,android.view.View$OnClickListener);}' in rules and
            '-keepclass'+package+'.TextViewTypography' in rules, 'unkept About repository row')
    require('publicvoidonClick(Viewv){emit(14,v,0);}' in route and 'owner!=null&&owner.event(this,kind,v,value)' in route and
            '!c.same(m,c.f(self,id.current)))returnfalse;' in core and
            'c.same(c.obj(target,id.root),c.obj(window,id.decor)))launch(c,self,m)' in core and
            'c.text("https://github.com/SmallThingz/reverb")' in core and
            'M(self,repositoryPalette,"repositoryPalette","("V"Z)V")' in core and
            '-keepclassapp.smallthingz.nativecomponents.reverb.AboutRoute{*;}' in rules,
            'disconnected About repository authority')


def check_saved_ui_sources(inputs, root, *, java=False):
    package = 'app.smallthingz.nativecomponents.reverb'
    if java:
        path = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'SettingsReadingPosition.java'
        require({p for p in inputs if p.stem == 'SettingsReadingPosition'} == {path}, 'missing or shadowed saved UI subject input')
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == package and all(p in code for p in (
            'if(subject==null)returnMath.max(0,Math.min(previous,rows.size()-1));',
            'if(!subject.equals(key(rows.get(i))))continue;', 'if(found>=0)return-1;', 'returnfound;',
            'case"restart.warning":return"background-reliability";', 'case"choice.mode":return"retention";',
            'returnsubject!=null||previous==index?pixels:0;')), 'disconnected saved UI subject')
        entry = path.with_name('ReverbEntryWindow.java')
        require({p for p in inputs if p.stem == 'ReverbEntryWindow'} == {entry}, 'missing or shadowed saved UI Activity entry')
        entry_code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', entry.read_text()))
        require('protectedfinalvoidonCreate(BundlesavedState)' in entry_code and
                entry_code.count('mountRecorderWindow(savedState);') == 1 and
                entry_code.index('super.onCreate(savedState);') < entry_code.index('mountRecorderWindow(savedState);'),
                'disconnected saved UI Activity registry ordering')
        return
    platform = root / 'native-components/platform/android'
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    variant = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    core = (root / 'scripts/native-core.gradle').read_text()
    retained = set(core.partition("def retained = '''")[2].split("'''", 1)[0].split())
    choices = re.search(r'def choiceSources = \[([^\]]+)\]', core)
    require(choices and "'NativeListViewportPosition.kt'" in choices[1] and not retained.intersection(
            ('NativeMainScreenSavedState', 'nativeui/NativeLibrarySavedScrollPosition',
             'LegacyReverbSavedState', 'LegacyReverbSavedStateRegistry')), 'incorrect saved UI retention')
    require(not any(p.stem in ('SavedScrollModels', 'NativeListSavedPosition') for p in inputs), 'obsolete saved UI model selected')

    def edges(directory, name, *parts):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'missing or shadowed saved UI input: {name}')
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        expected = 'org.smallthingz.ui' if directory == platform else package if directory == supplier else 'app.smallthingz.reverb'
        require(declared_package(raw) == expected and all(part in code for part in parts), f'disconnected saved UI source: {name}')
        return code

    edges(platform, 'NativeListViewportPosition', 'dataclassNativeListSavedPosition(valfirstVisibleItemIndex:Int,valfirstVisibleItemScrollOffset:Int)')
    edges(supplier, 'SavedNavigationModels', 'dataclassNativeMainSavedNavigation(', 'dataclassNativeOnboardingViewportSavedState(',
          'typealiasSettingsListSavedPosition=org.smallthingz.ui.NativeListSavedPosition')
    edges(supplier, 'NativeLibrarySavedScrollPosition', 'valpendingRecordingRevealId:String?=null', 'valcancelledPlaybackRevealToken:String?=null')
    edges(supplier, 'NativeMainScreenSavedState', 'importorg.smallthingz.ui.NativeListSavedPosition',
          'putBundle("library_position",Bundle().apply{', 'position.emptyScrollPosition?.let{putInt("empty",it)}',
          'position.pendingRecordingRevealId?.let{putString("pending_reveal",it)}',
          'position.cancelledPlaybackRevealToken?.let{putString("cancelled_reveal_token",it)}',
          'NativeMainSavedNavigation(bundle.getBoolean("settings"),bundle.getInt("buffer_target",-1),'
          'bundle.getBoolean("about"),bundle.getBoolean("incidents"),bundle.getBoolean("library"))',
          'vallibrary=bundle.getBundle("library_position")', 'library?.let{NativeLibrarySavedScrollPosition(listPosition(it.getIntArray("list")),'
          'if(it.containsKey("empty"))it.getInt("empty")elsenull,it.getString("pending_reveal")',
          'it.getString("cancelled_reveal_token")')
    activity = edges(main, 'MainActivity',
          'classMainActivity:ReverbEntryWindow()',
          'overridefunmountRecorderWindow(savedInstanceState:Bundle?)',
          'pendingState=migratedNativeScreenStates(savedStateRegistry,savedInstanceState)?:Bundle()',
          'routes=restoreRoutes(', 'resultHost=NativeScreenResultHost(activityResultRegistry,routes,',
          'privatefunowner(name:String=routes.current):NativeScreen<NativePage>=owners.getOrPut(name){',
          '"settings"->NativeSettingsScreen(host)', '"onboarding"->NativeOnboardingScreen(host).also{screen->',
          'pendingState.getBundle(name)?.let(screen::restoreState)pendingState.remove(name)screen',
          'valpage=screen.page()if(page!=presented){renderer.present(routes.current,page)',
          'outState.putBundle(NATIVE_SCREEN_STATES,Bundle(pendingState).apply{owners.forEach{(route,screen)->screen.saveState()?.let{putBundle(route,it)}}})')
    require(activity.index('pendingState=migratedNativeScreenStates(') < activity.index('routes=restoreRoutes(') <
            activity.index('resultHost=NativeScreenResultHost('), 'disconnected saved UI production entry order')
    import xml.etree.ElementTree as ET
    manifest = ET.fromstring((root / 'app/src/main/AndroidManifest.xml').read_text())
    android = '{http://schemas.android.com/apk/res/android}'
    entries = [a for a in manifest.findall('./application/activity') if a.get(android + 'name') == '.MainActivity']
    require(len(entries) == 1 and any(
        any(a.get(android + 'name') == 'android.intent.action.MAIN' for a in f.findall('action')) and
        any(c.get(android + 'name') == 'android.intent.category.LAUNCHER' for c in f.findall('category'))
        for f in entries[0].findall('intent-filter')), 'disconnected saved UI launcher')
    edges(supplier, 'NativeMainScreenSavedState',
          'internalfunonboardingViewportSnapshot(page:Int,offset:Float,verticalSnapshot:IntArray):Bundle=Bundle().apply{putInt("page",page)putFloat("offset",offset)putIntArray("vertical",verticalSnapshot)}')
    onboarding = edges(variant, 'NativeOnboardingScreen',
          'importapp.smallthingz.nativecomponents.reverb.onboardingViewportSnapshot',
          'putBundle("native_onboarding_viewport",onboardingViewportSnapshot(currentPage,offsetFraction,vertical.copyOf()))',
          'valviewport=state.getBundle("native_onboarding_viewport")',
          'step=state.getInt("step",viewport?.getInt("page")?:0).coerceIn(0,2)',
          'currentPage=viewport?.getInt("page",step)?.coerceIn(0,2)?:step',
          'offsetFraction=clampOffset(currentPage,viewport?.getFloat("offset")?:0f)',
          'viewport?.getIntArray("vertical")?.let{saved->for(iinvertical.indices)vertical[i]=saved.getOrNull(i)?.coerceAtLeast(0)?:0}')
    require('putBundle("native_onboarding_viewport",Bundle().apply{' not in onboarding, 'duplicate saved UI onboarding writer')
    edges(supplier, 'NativeMainScreenSavedState', 'privateconstvalSETTINGS_READING_POSITION="settings_position"',
          'internalfunrestoredSettingsReadingPosition(saved:Bundle?):IntArray?=saved?.getIntArray(SETTINGS_READING_POSITION)?.takeIf{it.size==2}?.copyOf()',
          'privateconstvalSETTINGS_READING_SUBJECT="settings_position_subject"',
          'saved?.getIntArray(SETTINGS_READING_POSITION)?.takeIf{it.size==2}?.let{saved.getString(SETTINGS_READING_SUBJECT)}',
          'SettingsReadingPosition.subject(rows,it[0])', 'SettingsReadingPosition.index(rows,value[0],subject)',
          'SettingsReadingPosition.offset(value[0],value[1],index,subject)',
          'value?.let{into.putIntArray(SETTINGS_READING_POSITION,it)}',
          'if(value==null)into.remove(SETTINGS_READING_POSITION)',
          'if(value!=null&&subject!=null)into.putString(SETTINGS_READING_SUBJECT,subject)elseinto.remove(SETTINGS_READING_SUBJECT)',
          'internalfunsettingsReadingPositionState(value:IntArray?,subject:String?=null):Bundle?=value?.takeIf{it.size==2}?.let{Bundle().apply{writeSettingsReadingPosition(this,it.copyOf(),subject)}}',
          'settingsReadingPositionState(saved?.getIntArray(SETTINGS_READING_POSITION),restoredSettingsReadingSubject(saved))')
    edges(variant, 'NativeSettingsScreen',
          'releaseInputFocus={if(active&&!closed&&host.isCurrentRoute)activity.currentFocus?.clearFocus()}',
          'onBack={if(active&&!closed&&host.isCurrentRoute){readyToLeave=trueif(!handlingBack)host.closeAfterSettingsAction()}}',
          'o.start{discardInactiveEditorOverrides(o)t.bind(tileInputs(o))if(active)host.invalidate()}',
          'it.resetRawBackOnPause=::clearInvalidBackConfirmationdiscardInactiveEditorOverrides(it)it.setActive(true)tiles?.bind(tileInputs(it))',
          'if(raw.isEmpty&&canonical.isEmpty)returnvalcurrent=o.stateif(!current.active&&!current.persisting){raw.clear()canonical.clear()}',
          'owner?.let{discardInactiveEditorOverrides(it);syncTileDraft(it)}if(owner?.state?.active==false){remove("rawEditors")remove("editorModels")}else{putBundle("rawEditors",Bundle(raw))putBundle("editorModels",Bundle(canonical))}',
          'restorePosition=position!=nullactive=falseform=nullclearanceSession=null',
          'if(!host.isCurrentRoute)it.setActive(false)discardInactiveEditorOverrides(it)tiles?.bind(tileInputs(it))',
          'if(o==null||!o.state.hydrated){compression=nullif(active)result.text("loading",activity.getString(R.string.tiles_ui_loading))returnresult.page(editorsReady=false)}',
          'valeditable=ready&&!o.state.persisting',
          'if(ready&&pendingRetentionTarget!=null)', 'if(ready&&restorePosition)position?.let{saved->',
          'valreadOwner={if(!ready)nullelseo.notificationEditRevision()?.takeIf{',
          'valreadOwner={if(!ready)nullelseinline.wheelOwner(maximum)?.takeIf{',
          'activity.getString(R.string.background_review),enabled=ready)',
          'activity.getString(R.string.settings_notification_access),enabled=ready)',
          'button("restart.overlay",activity.getString(R.string.settings_restart_access),enabled=ready)',
          'if(o.allFilesAllowed)activity.getString(R.string.onboarding_allowed)elseactivity.getString(R.string.state_off),enabled=ready)',
          'if(o.audioReadAllowed)activity.getString(R.string.onboarding_allowed)elseactivity.getString(R.string.state_off),enabled=ready)',
          'publishCompression(this,o,ready)', 'valeditable=ready&&!state.persisting&&value.sampleFormat==PcmSampleFormat.PCM_16',
          'enabled=ready&&(allowed||sampling.running)', 'ready&&choice.loaded&&!choice.saving',
          'tiles?.let{tilePage(this,o,it,ready)}', 'valrowEnabled=ready&&t.interactive&&!t.editorState.editorOpen&&t.failure==null',
          'enabled=ready&&!t.editorState.deletingBusy', 'enabled=ready&&t.canConfirmDelete(deleting,sheetReady=true)',
          'enabled=ready&&inline.enabled,checked=inline.target.buffer==slot',
          '"settings-duration",ready&&inline.enabled&&inline.capacityReady',
          'enabled=ready&&inline.saveEnabled&&shownSeconds==inline.target.seconds', 'enabled=ready&&!inline.target.busy',
          'enabled=ready&&t.interactive,click=t::retry',
          'canMove=ready&&o.canMove&&!o.settingsCommitBlocked', 'onMove={o.moveExistingRecordings(session)},defaultEnabled=ready',
          'defaultEnabled:Boolean=true', 'enabled=defaultEnabled,click=onDefault',
          'result.page(editorsReady=ready&&!o.state.persisting&&o.quickTileEditorState.deleting==null)',
          '.copy(settingsCreationReveal=creationReveal.takeIf{ready})',
          'position=restoredSettingsReadingPosition(state)positionSubject=restoredSettingsReadingSubject(state)restorePosition=position!=null',
          'writeSettingsReadingPosition(this,reading,currentReadingSubject(reading))',
          'returnsettingsReadingPositionState(reading,currentReadingSubject(reading))',
          'positionSubject=currentReadingSubject(reading)position=readingrestorePosition=reading!=null',
          'valindex=settingsReadingIndex(sectionRows,saved,positionSubject)',
          'if(index<0){if(sectionRows.isNotEmpty()){position=nullpositionSubject=nullrestorePosition=false}return@let}',
          'valafterTiles=index>=sectionRows.indexOf("tiles.title")',
          'valoffset=settingsReadingOffset(saved,index,positionSubject)position=intArrayOf(index,offset)host.restoreViewport(sectionRows,index,offset)',
          'funreadingPositionState(saved:Bundle?):Bundle?=retainedSettingsReadingPosition(saved)')
    edges(variant, 'NativeReverbWindow',
          'if(request.route=="settings"&&request.rows.any{id->items.none{it.id==id}}){pendingPosition=nullreturn@postOnAnimation}')
    edges(main, 'MainActivity',
          'valsettingsPosition=(owners["settings"]as?NativeSettingsScreen)?.readingPositionState()?:NativeSettingsScreen.readingPositionState(pendingState.getBundle("settings"))if(!change())return',
          'owners.keys.filterNot{itinretained}.forEach{owners.remove(it)?.close()}',
          'pendingState.keySet().filterNot{itinretained}.forEach(pendingState::remove)if("settings"!inretained&&settingsPosition!=null)pendingState.putBundle("settings",settingsPosition)')
    unwrap = root / SUPPLIER_ROOT / 'legacy-parcel/kotlin/app/smallthingz/reverb'
    edges(unwrap, 'LegacyReleasedStateValue', 'isandroidx.compose.runtime.ParcelableSnapshotMutableState->raw.savedValue',
          'isandroidx.compose.runtime.ParcelableSnapshotMutableIntState->raw.savedValue', 'else->null')
    edges(main, 'ReverbService', 'enumclassBufferSlot(valstorageCode:Byte){ONE_SHOT(0),LOOPING(1)')
    edges(main, 'SettingsDraftRestoration', 'classSettingsUiDraft(', 'funrestore(saved:List<Any>):SettingsUiDraft?=')
    edges(variant, 'AndroidQuickSettingsTilesControls', 'classQuickSettingsTileEditorTarget{',
          'funrestoreDraft(saved:List<Any>):QuickSettingsTileEditorTarget?=')
    migration = edges(variant, 'NativeSavedStateMigration', 'import' + package + '.Released012UiValues',
          'import' + package + '.restoreReleased012SavedUi',
          'objectReverbReleasedUiValues:Released012UiValues<ReverbService.BufferSlot>',
          'if(saved?.containsKey(NATIVE_SCREEN_STATES)==true)returnsaved.getBundle(NATIVE_SCREEN_STATES)?.let(::Bundle)',
          'valrestored=restoreReleased012SavedUi(ReverbReleasedUiValues,registry,NativeMainScreenSavedState.fromBundle(saved?.getBundle(MAIN)),',
          'valmain=restored.main?.toBundle()', 'vallibrary=main.fields("library_position")', 'screen("library",library)',
          'importapp.smallthingz.nativecomponents.reverb.onboardingViewportSnapshot',
          'onboarding.putBundle(VIEWPORT,onboardingViewportSnapshot(it.page,it.offsetFraction,it.verticalPositions.toIntArray()))')
    require('onboarding.putBundle(VIEWPORT,Bundle().apply{' not in migration, 'duplicate saved UI migration writer')
    for signature, expression in (
            ('unwrap(raw:Any)', 'released012StateValue(raw)'), ('bufferSlot(value:Any?)', 'valueas?ReverbService.BufferSlot'),
            ('storageCode(slot:ReverbService.BufferSlot)', 'slot.storageCode.toInt()'),
            ('acceptsTile(values:List<Any>)', 'QuickSettingsTileEditorTarget.restoreDraft(values)!=null'),
            ('acceptsDraft(values:List<Any>)', 'SettingsUiDraft.restore(values)!=null')):
        require(re.search('overridefun' + re.escape(signature) + r'(?::[\w.?]+)?=' + re.escape(expression), migration),
                'disconnected saved UI app policy: ' + signature)
    edges(supplier, 'LegacyReverbSavedStateRegistry',
          'fun<B:Any>restoreReleased012SavedUi(policy:Released012UiValues<B>,registry:SavedStateRegistry,',
          'valkey="SaveableStateRegistry:Dialog:$uuid"aboutRegistryKey=keyaboutRoot=registry.consumeRestoredStateForKey(key)',
          'registry.registerSavedStateProvider(Released012SavedUiKeys.ROOT_REGISTRY){root}',
          'registry.registerSavedStateProvider(requireNotNull(aboutRegistryKey)){dialog}', 'registry.consumeRestoredStateForKey(Released012SavedUiKeys.ROOT_REGISTRY)',
          'valrestored=decodeReleased012SavedUi(policy=policy,read={key->root?.get(key)},', 'restored.remainingGroups.forEach')
    decoder = edges(supplier, 'LegacyReverbSavedState',
          'fun<B:Any>decodeReleased012SavedUi(policy:Released012UiValues<B>,',
          'tile=group.value(2){value->primitiveSavedList(value)?.takeIf{policy.acceptsTile(it)}}',
          'draft=group.value(3){value->primitiveSavedList(value)?.takeIf{policy.acceptsDraft(it)}}',
          'selectedBuffer=group.value(0){policy.bufferSlot(policy.unwrap(it))}?.let{policy.storageCode(it)}',
          'valresult=decode(raw)if(result!=null)consume(slot)elserejected+=LegacySavedUiRejection',
          'if(consumed)destination[key]=remaining.takeUnless{it.all{value->value==null}}',
          'valuuid=identity.peek(0)as?UUID', 'if(aboutScroll!=null){identity.consume(0)', 'ROOT_REGISTRY="SaveableStateRegistry:-1"', 'MAIN="12yje4gxvitua"',
          'LIBRARY_LIST="9bedv091amy9"', 'LIBRARY_EMPTY="-jqtks9ihe1uc"', 'if(!nativeMainPresent){',
          'legacyProviderGroup(Released012SavedUiKeys.MAIN,5,read,rejected)',
          'if(libraryListPosition!=null||libraryEmptyPosition!=null)NativeLibrarySavedScrollPosition(libraryListPosition,libraryEmptyPosition)elsenull',
          'if(restoredAny)main=NativeMainScreenSavedState(', 'libraryPosition=libraryPosition',
          'onboardingViewport=NativeOnboardingViewportSavedState(')
    for slot, (kind, field) in enumerate((('Boolean', 'showSettings'), ('Int', 'settingsBufferTargetCode'),
            ('Boolean', 'showAboutDialog'), ('Boolean', 'showIncidents'), ('Boolean', 'showLibrary'))):
        require(f'group.value({slot}){{policy.unwrap(it)as?{kind}}}?.let{{navigation=navigation.copy({field}=it)' in decoder,
                f'disconnected saved UI navigation slot: {field}')


def check_screen_result_sources(inputs, root, *, java=False):
    directory = root / SUPPLIER_ROOT / ('java' if java else 'kotlin') / SUPPLIER[1:-1]
    app = root / 'app/src'
    pkg = 'app.smallthingz.nativecomponents.reverb'
    def edges(path, *parts):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed screen result input: {path.name}')
        raw = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        require(declared_package(raw) == (pkg if path.parent == directory else 'app.smallthingz.reverb')
                and all(part in code for part in parts), f'disconnected screen result source: {path.name}')
        return code
    if java:
        edges(directory / 'NativeRouteStack.java', 'booleancontainsRoute(Stringroute){if(route==null)returnfalse;',
              'if(!NAMES[id].equals(route))continue;for(inti=depth-1;i>=0;i--){if(entries[i]==id)returntrue;}break;}returnfalse;',
              'StringpreviousRoute(){returndepth<2?null:NAMES[entries[depth-2]];}')
        return
    requests = edges(directory / 'NativeScreenRequests.kt',
        'vallive=routes.snapshot()for(keyinrestored.orEmpty())', 'fields[1]!inlive)continue',
        'require(routes.containsRoute(route))returncallers.getOrPut(route){Caller(route)}',
        'check(callers[caller.route]===caller&&routes.containsRoute(caller.route))',
        'valrequest=pending[key]?:returnfalseif(request.kind!=kind)returnfalsepending.remove(key)'
        'if(!routes.containsRoute(request.route))returnfalsereceive(request.route,request.code)',
        'vallive=routes.snapshot()callers.keys.retainAll(live.toSet())', 'pending.values.filter{it.route!inlive}.map{it.key}')
    require(requests.count('routes.snapshot()') == 2 and requests.count('routes.containsRoute(') == 3,
            'unexpected screen result route probes')
    edges(directory / 'NativeScreenResultHost.kt', 'privatevalowner:(String)->ScreenResultRecipient',
          'if(closed||!requests.isPending(request.key)||request.keyinlaunchers)continue',
          'screen.activityResult(code,result.resultCode,result.data)', 'screen.permissionsResult(code,names,grants)',
          'if(!closed)requests.deliver(request.key,request.kind){route,code->receive(owner(route),code,result)}',
          'launchers[key]=launcherregistering=falsereplay?.invoke()',
          'launchedCode(key)?.let{registry.dispatchResult(it,result)}finished?.unregister()deliver(result)',
          'if(inCallback)launchedCode(key)?.let{registry.dispatchResult(it,result)}finished.unregister()',
          'if(completed.size==1)main.post(unregisterCompleted)deliver(result)inCallback=false',
          'flushCompleted()returnrequests.snapshot()', 'requests.retireRemoved().forEach(::abandon)')
    edges(directory / 'NativeScreenLifecycle.kt', 'interfaceNativeScreen<outP:Any>:AutoCloseable,ScreenResultRecipient', 'funpage():P',
          'overridefunactivityResult(requestCode:Int,resultCode:Int,data:Intent?):Boolean=false',
          'overridefunpermissionsResult(requestCode:Int,permissions:Array<outString>,results:IntArray):Boolean=false')
    activity = edges(app / 'main/java/app/smallthingz/reverb/MainActivity.kt', 'import' + pkg + '.NativeScreenResultHost',
          'resultHost=NativeScreenResultHost(activityResultRegistry,routes,savedInstanceState?.getStringArrayList(STATE_REQUESTS),::owner)',
          'resultHost.restoreRegistrations()', 'resultHost.launchPicker(caller,code,intent)', 'resultHost.requestPermissions(caller,code,names)',
          'routes.previousRoute()!=null', 'resultHost.retireRemoved()', 'valretained=routes.snapshot()',
          'owners.keys.filterNot{itinretained}.forEach{owners.remove(it)?.close()}',
          'outState.putStringArrayList(NATIVE_ROUTES,routes.snapshot())outState.putStringArrayList(STATE_REQUESTS,resultHost.snapshot())')
    require(activity.count('routes.previousRoute()=="home"') == 2 and activity.count('routes.snapshot()') == 2 and
            activity.index('resultHost=NativeScreenResultHost(') < activity.index('resultHost.restoreRegistrations()') and
            activity.index('resultHost.retireRemoved()') < activity.index('owners[previous]?.takeUnless'),
            'disconnected screen result registration or back route')


def check_library_editor_sources(inputs, root, *, java=False):
    supplier = root / SUPPLIER_ROOT / ('java' if java else 'kotlin') / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def edges(path, *parts):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed library editor input: {path.name}')
        source = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        package = 'app.smallthingz.reverb' if path.parent == app else 'app.smallthingz.nativecomponents.reverb'
        require(declared_package(source) == package and all(part in code for part in parts),
                f'disconnected library editor source: {path.name}')
    if java:
        edges(supplier / 'LibraryEditorRevision.java',
              'MessageDigest.getInstance("SHA-256");ByteBufferframe=ByteBuffer.allocate(16);'
              'updateString(digest,frame,id);updateString(digest,frame,identity);digest.update(storage);'
              'frame.putLong(0,bytes);frame.putLong(8,durationMillis);digest.update(frame.array(),0,16);'
              'returnBase64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());',
              'value.getBytes(StandardCharsets.UTF_8);frame.putInt(0,utf8.length);digest.update(frame.array(),0,4);digest.update(utf8);')
        return
    edges(supplier / 'NativeLibraryEditors.kt', 'require(fieldinfields)', 'setOf("rename","start","end","seek")',
          'if(ready&&revision!=null)"library.$revision.$field"elsenull',
          'verifiedRevision?.let{revision->session?.let{"$revision.$it"}},catalogReady&&!rangeLoading',
          'if(id.isBlank()||identity.isBlank())returnnullreturnLibraryEditorRevision.digest(id,storage,identity,bytes,durationMillis)')
    edges(supplier / 'MountedEditorSnapshot.kt', 'editorRestoreKey?.let{"verified/$it"}?:"field/$id"',
          'keys[item.id]=item.savedEditorKey()', 'models.putIfAbsent(item.savedEditorKey(),item)')
    direct = 'importapp.smallthingz.nativecomponents.reverb.NativeLibraryEditors'
    edges(app / 'NativeLibraryScreen.kt', direct,
          'if(verified)NativeLibraryEditors.verifiedRevision(recording.id,recording.storageType.storageCode,'
          'recording.fileIdentity,recording.sizeBytes,recording.durationMillis)elsenull',
          'NativeLibraryEditors.forPage(selected?.editorRevision,editorOwner,catalogVerified&&restore==null,'
          'range?.let{it.loadingWaveform||(it.trimming&&!it.prepared)}==true)',
          'valrestoreKey=editorField?.let(bindings::key)', 'editorRestoreKey=restoreKey', 'editorsReady=bindings.ready',
          'if(run!=null&&enabled)handlers[id]=run')
    edges(app / 'NativeLibraryScreen.kt', 'objectReverbLibraryViewportDomain:NativeLibraryViewport.Domain<LibraryListItem>',
          'NativeLibraryViewport(host,ReverbLibraryViewportDomain)', 'viewport.bind(catalogWindow.ids,sections,catalogVerified,byId::containsKey,openingRowId)',
          'libraryListItemKey(entry)',
          'NativeLibraryEditors.verifiedRevision(it.id,it.storageType.storageCode,it.fileIdentity,it.sizeBytes,it.durationMillis)')
    edges(supplier / 'NativeLibraryViewport.kt',
          'valrequest=NativeLibraryRevealPlacement(rows[index],recordingIdToSave)placement=request',
          'host.restoreLibraryReveal(rows,index,request)',
          'domain.key(it)==key&&domain.revision(it)==position.getString("anchor_revision")',
          'valresolved=if(index>=0)indexelselist[0].coerceIn(ids.indices)', 'valproof=domain.revision(entry)',
          'position.putString("anchor_revision",proof)')
    edges(app / 'NativeReverbWindow.kt', 'importapp.smallthingz.nativecomponents.reverb.NativeLibraryRevealPlacement',
          'if(rows.isEmpty()||!ownsRoute()||reveal?.active==false){reveal?.finish()return}',
          'if(pendingPosition?.reveal!==reveal)pendingPosition?.reveal?.finish()', 'editorsReady=page.editorsReady',
          'importapp.smallthingz.nativecomponents.reverb.editorKeysById', 'importapp.smallthingz.nativecomponents.reverb.editorModelsByRestoreKey',
          'route==destination&&fieldsHost===layer&&editorsReady&&!showingAbout&&sheet==null',
          'privatefunrestoreEditors(preserveLiveFocus:Boolean=false)', 'restoreEditors(preserveLiveFocus=true)',
          'this.preserveLiveFocus==preserveLiveFocus',
          'deferredEditorRestore=EditorRestoreOwner(saved,publication,layer,destination,preserveLiveFocus)',
          'restoreEditors(EditorRestoreOwner(saved,publication,layer,destination,preserveLiveFocus),entries)',
          'valfocused=entry.getBoolean("focused")if(focused&&owner.preserveLiveFocus&&editor.isFocused)continueif(focused&&controlsSuppressed)',
          'if(!editorRestoreScene(destination,layer))returnvalentries=saved.getBundle("fields")?:returnvalpublication=items',
          'pendingEditors===owner.saved&&items===owner.publication&&started&&!closed&&!awaitingPage&&editorRestoreScene(owner.destination,owner.layer)',
          'restoreEditors(EditorRestoreOwner(saved,publication,layer,destination', 'valkeys=editorKeysById(items)', 'valmodels=editorModelsByRestoreKey(owner.publication)',
          'valitem=models[key]?:continueif(entry.getString("text")!=item.value)continue',
          'valeditor=layer.findViewWithTag<View>(item.id)as?EditText',
          'valacquired=editor.requestFocus()if(!currentEditorRestore(owner))returnvalliveText=editor.text',
          'if(layer.findViewWithTag<View>(item.id)!==editor||liveText!==originalText||!TextUtils.equals(liveText,item.value))continue')


def check_incident_viewport_sources(inputs, root, *, java=False):
    app = root / 'app/src'
    variant = app / 'nativeAndroid/java/app/smallthingz/reverb'
    pkg = 'app.smallthingz.nativecomponents.reverb'
    def edges(path, package, *parts):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed incident viewport input: {path.name}')
        source = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        require(declared_package(source) == package and all(part in code for part in parts),
                f'disconnected incident viewport source: {path.name}')
    if java:
        owner = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'NativeIncidentViewportState.java'
        edges(owner, pkg, 'int[]measured=host.viewportPosition(rows);',
              'if(measured==null||measured.length!=2||measured[0]<0||measured[0]>=rows.size()||measured[1]<0)return;',
              'index=measured[0];offset=measured[1];anchor=rows.get(index);',
              'intanchored=anchor==null?-1:rows.indexOf(anchor);if(anchored>=0){host.restoreViewport(rows,anchored,offset);'
              '}else{intlast=rows.size()-1;host.restoreViewport(rows,Math.min(index,last),index>last?0:offset);',
              'if(isCurrentRoute){capture(host);rows=Collections.emptyList();}elseclear();',
              'saved.getIntArray("incidents_position")', 'out.putIntArray("incidents_position",newint[]{index,offset})',
              'saved.getString("incident_anchor")', 'out.putString("incident_anchor",anchor)')
        return
    require(not any(p.name == 'NativeIncidentViewportState.kt' for p in inputs), 'obsolete incident viewport state selected')
    package = 'app.smallthingz.reverb'
    edges(variant / 'NativeScreen.kt', package, 'import' + pkg + '.NativeLibraryViewport',
          'NativeScreenHost:NativeLibraryViewport.Host')
    edges(root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'NativeLibraryViewport.kt', pkg,
          'interfaceHost:NativeIncidentViewportState.Host')
    edges(variant / 'NativeIncidentsScreen.kt', package, 'import' + pkg + '.NativeIncidentViewportState',
          'valviewport=NativeIncidentViewportState()', 'if(active&&!choosingDay&&deleting==null)viewport.capture(host)viewport.save(this)',
          'funrestoreState(state:Bundle){viewport.restore(state)', 'if(!choosingDay)viewport.stop(host,host.isCurrentRoute)choosingDay=!choosingDay',
          'if(active&&state.canMutate){valrows=page.items.map{it.id}.filter{it.startsWith("day.")||it.startsWith("group.")||it.startsWith("row.")}viewport.bind(rows,host)',
          'funstop(){if(!active)returnviewport.stop(host,host.isCurrentRoute)')
    edges(app / 'main/java/app/smallthingz/reverb/MainActivity.kt', package,
          '"incidents"->NativeIncidentsScreen(host,incidentHistory)', 'pendingState.getBundle(name)?.let(screen::restoreState)',
          'owners.forEach{(route,screen)->screen.saveState()?.let{putBundle(route,it)}}',
          'funviewportPosition(rows:List<String>)=renderer.viewportPosition(destination,rows)',
          'if(routes.current==destination)renderer.restoreViewport(destination,rows,index,offset){'
          '!closed&&routes.current==destination&&resultHost.caller(destination)===caller')
    edges(variant / 'NativeReverbWindow.kt', package,
          'viewport.isLayoutRequested||host.isLayoutRequested||measuredIncidentRows!=rows||',
          'if(route!=destination||rows.isEmpty())returnnull',
          'valindex=rows.indexOfLast{id->rowTop(id)?.let{it<=y}==true}.coerceAtLeast(0)',
          'returnintArrayOf(index,offset.toInt())', 'measuredIncidentRows=incidentRows',
          'if(route=="incidents"&&measuredIncidentRows!=request.rows)return@postOnAnimation',
          'valtop=rowTop(request.rows[request.index])?:return@postOnAnimation', 'viewport.scrollTo(0,target)')


def check_display_night_sources(inputs, root):
    platform = 'native-components/platform/android-coroutines'
    roots = re.search(r'main\.kotlin\.setSrcDirs\(\[([^\]]+)\]\)', (root / 'scripts/native-core.gradle').read_text())
    require(roots and f"rootProject.file('{platform}')" in {r.strip() for r in roots[1].split(',')},
            'missing ordinary display night Kotlin root')
    app = root / 'app/src'
    variant = app / 'nativeAndroid/java/app/smallthingz/reverb'
    def edges(path, package, *parts):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed display night input: {path.name}')
        source = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        require(declared_package(source) == package and all(part in code for part in parts),
                f'disconnected display night source: {path.name}')
    require(not any(p.stem in ('RecorderDisplayNightObserver', 'ReverbApplication') for p in inputs),
            'obsolete display night application or observer selected')
    package = 'app.smallthingz.reverb'
    edges(variant / 'NativeRecorderApplication.kt', package, 'importorg.smallthingz.ui.DisplayAreaNightObserver',
          'internalvardisplayNightObserver:DisplayAreaNightObserver?=nullprivateset',
          'try{displayNightObserver=DisplayAreaNightObserver.create(this)}catch(error:RuntimeException)')
    fallback = '(resources.configuration.uiModeandConfiguration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES)'
    edges(app / 'main/java/app/smallthingz/reverb/MainActivity.kt', package,
          'observer.dark.collect{publishTheme()}', 'displayNightObserver?.resample()',
          'funsystemDark():Boolean=displayNightObserver?.dark?.value?:' + fallback)
    edges(variant / 'BootCaptureResumeHost.kt', package,
          'valdisplayDark=(applicationasReverbApplication).displayNightObserver?.dark?.value?:' + fallback,
          'getConfiguredThemeMode(this).nativeIsDark(displayDark)')
    edges(root / platform / 'DisplayAreaNightObserver.kt', 'org.smallthingz.ui',
          'MutableStateFlow(displayArea.resources.configuration.isDisplayDark())', 'valdark=observed.asStateFlow()',
          'observed.value=displayArea.resources.configuration.isDisplayDark()', 'observed.value=newConfig.isDisplayDark()',
          'if(Build.VERSION.SDK_INT<Build.VERSION_CODES.S_V2)returnnull',
          'context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?:returnnull',
          'valarea=context.createWindowContext(display,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,null)',
          'returnDisplayAreaNightObserver(area).also{area.registerComponentCallbacks(it)it.resample()}',
          'uiModeandConfiguration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES')


def check_renderer_feature_contract(root):
    # Direct shipping declarations and the archive-producing Cargo command only.
    # This is not Cargo resolution, CMake execution, or a binary feature inventory.
    import shlex
    try:
        import tomllib
    except ModuleNotFoundError:  # Optional existing backport on pre-3.11 verification hosts.
        try:
            import tomli as tomllib
        except ModuleNotFoundError as error:
            raise ValueError('production renderer manifest check requires Python 3.11+ or an installed tomli') from error

    manifest = root / 'app/src/main/rust/reverb-ui/Cargo.toml'
    cargo = tomllib.loads(manifest.read_text())
    expected = {'native-ui': ('native-ui/crates/native-ui', {'raster', 'text-field-declaration'}),
                'smallthingz-native-ui': ('native-components', {'reverb'})}
    deps = cargo.get('dependencies', {})
    require(cargo.get('lib', {}).get('crate-type') == ['staticlib'] and
            cargo['lib'].get('path') == '../../../../../native-components/app/reverb/android/renderer/src/lib.rs' and
            not cargo.get('features', {}).get('default'), 'wrong production renderer crate or default features')
    for name, (location, features) in expected.items():
        dep = deps.get(name)
        require(isinstance(dep, dict) and set(dep) == {'path', 'default-features', 'features'} and
                dep['path'] == '../../../../../' + location and dep['default-features'] is False and
                isinstance(dep['features'], list) and set(dep['features']) == features,
                'wrong production renderer dependency: ' + name)
    # Fail closed on new direct production dependencies, aliases or target-specific
    # feature unions. Dev-dependencies (including target-specific ones) are not --lib inputs.
    def desktop_only(selector):
        # Recognize only these known disjoint targets; unknown cfg/target syntax
        # remains reviewable rather than trying to evaluate Rust cfg expressions.
        return (selector in {'x86_64-unknown-linux-gnu', 'aarch64-apple-darwin', 'x86_64-pc-windows-msvc'} or
                re.fullmatch(r'cfg\(\s*target_os\s*=\s*"(?:linux|windows|macos)"\s*\)', selector) is not None)
    require(set(deps) == set(expected) | {'jni', 'bytemuck', 'thiserror', 'skia-rs-core'} and
            all(isinstance(deps[n], str) for n in ('jni', 'bytemuck', 'thiserror')) and
            deps['skia-rs-core'] == {'path': '../../../../../native-ui/crates/skia-rs-core'} and
            not cargo.get('build-dependencies') and
            all(not target.get(k) for selector,target in cargo.get('target', {}).items() if not desktop_only(selector)
                for k in ('dependencies','build-dependencies')),
            'unreviewed direct production renderer dependency')
    gradle = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', (root / 'app/build.gradle').read_text())
    require(re.findall(r"""externalNativeBuild\s*\{\s*cmake\s*\{\s*path\s+file\(\s*['"]([^'"]+)['"]\s*\)""", gradle)
            == ['src/main/cpp/CMakeLists.txt'], 'wrong Android renderer CMake entry')

    def commands(path):
        # The reviewed commands here have no nested parens except inside quoted arguments.
        text = re.sub(r'#\[(=*)\[.*?\]\1\]', '', path.read_text(), flags=re.S)
        text = re.sub(r'(?m)^\s*#[^\n]*', '', text)
        return [(m[1].lower(), shlex.split(m[2], comments=True)) for m in
                re.finditer(r'(?mi)^\s*(\w+)\s*\(((?:"(?:\\.|[^"\\])*"|[^()"])*)\)', text)]
    entry = commands(root / 'app/src/main/cpp/CMakeLists.txt')
    require([v for cmd,v in entry if cmd == 'get_filename_component' and v[:1] == ['reverb_repo']] ==
            [['reverb_repo', '${CMAKE_CURRENT_LIST_DIR}/../../../..', 'ABSOLUTE']] and
            [v for cmd,v in entry if cmd == 'set' and v[:1] == ['reverb_crate']] ==
            [['reverb_crate', '${reverb_repo}/app/src/main/rust/reverb-ui']] and
            [v for cmd,v in entry if cmd == 'include'] == [['${reverb_repo}/native-components/app/reverb/android/reverb-android.cmake']],
            'wrong production renderer CMake root')
    link = commands(root / SUPPLIER_ROOT / 'reverb-android.cmake')
    jobs = [v for c,v in link if c == 'add_custom_command' and v[:2] == ['OUTPUT','${reverb_archive}']]
    argv = ['${REVERB_RUSTUP}', 'run', '${reverb_toolchain}', 'cargo', 'build', '${reverb_std_flags}', '--locked', '--release', '--lib',
            '--target', '${reverb_triple}', '--target-dir', '${reverb_cargo_dir}', '--manifest-path', '${reverb_crate}/Cargo.toml']
    require([v for c,v in link if c == 'set' and v[:1] == ['reverb_archive']] ==
            [['reverb_archive', '${reverb_cargo_dir}/${reverb_triple}/release/libreverb_ui.a']] and
            [v for c,v in link if c == 'set' and v[:1] == ['reverb_triple']] == [['reverb_triple', '${reverb_target_${ANDROID_ABI}}']] and
            len(jobs) == 1 and jobs[0].count('COMMAND') == 1 and jobs[0].count('${REVERB_RUSTUP}') == 1 and
            'WORKING_DIRECTORY' in jobs[0] and jobs[0][jobs[0].index('${REVERB_RUSTUP}'):jobs[0].index('WORKING_DIRECTORY')] == argv and
            [(c,v) for c,v in link if 'reverb_std_flags' in v] ==
            [('set',['reverb_std_flags']), ('set',['reverb_std_flags','-Zbuild-std=std,panic_abort'])] and
            ('target_link_libraries',['reverb_ui','PRIVATE','-Wl,--whole-archive','${reverb_archive}','-Wl,--no-whole-archive','dl','m','log']) in link,
            'wrong production renderer archive command')


def check_shell_surfaces(inputs, root):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    live = root / 'native-components/app/reverb/android-coroutines/kotlin' / SUPPLIER[1:-1]
    def edges(directory, name, *parts):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'missing or shadowed shell surface: {name}')
        source = path.read_text()
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        code = code.replace(',)', ')')  # Kotlin permits a trailing argument comma.
        require(declared_package(source) == ('app.smallthingz.reverb' if directory in (app, main) else 'app.smallthingz.nativecomponents.reverb')
                and all(part in code for part in parts), f'disconnected shell surface: {name}')
        return code
    require(not any(p.name == 'AppFeedback.kt' for p in inputs), 'legacy shell surface event selected')
    edges(live, 'RecordingFeedback', 'dataclassFeedbackEvent(valid:Long,valmessage:String,valtone:FeedbackTone)',
          'mutableEvents.update{pending->enqueueFeedbackEvent(pending,event)}',
          'mutableEvents.update{pending->pending.filterNot{it===event}}',
          'containsIcons=false,containsText=true,containsControls=false)',
          'waitForDuration(timeoutMillis)currentCoroutineContext().ensureActive()if(canDisplay())acknowledge(event.id)',
          'finally{display(null)}')
    owner = 'importapp.smallthingz.nativecomponents.reverb.'
    edges(main, 'MainActivity', owner + 'AppFeedbackCenter', owner + 'deliverFeedbackEvent',
          'valtimeouts=FeedbackTimeout.bind(this)', 'feedbackVisible.collectLatest{visible->if(!visible)return@collectLatest',
          'AppFeedbackCenter.events.map{it.firstOrNull()}.distinctUntilChanged().collect{event->if(event!=null)deliverFeedbackEvent(event,',
          'display=renderer::showFeedback', 'acknowledge=AppFeedbackCenter::acknowledge,accessibilityManager=timeouts)')
    edges(app, 'NativeOnboardingScreen', owner + 'AppFeedbackCenter', owner + 'FeedbackTone',
          'AppFeedbackCenter.events.map(::firstFailure).distinctUntilChanged().collect',
          'returnqueue.firstOrNull{it.tone==FeedbackTone.ERROR&&it.message.startsWith(operation)}',
          'AppFeedbackCenter.acknowledgeDisplayed(event)')
    edges(app, 'NativeReverbWindow', owner + 'FeedbackEvent', 'NativeFeedbackOverlay<FeedbackEvent>(feedbackHost,{it.message},{it.tone.name},{reverbTypography})',
          'rangeFooterIds=NativeHomeRangeFooter.Ids(R.string.close,R.string.buffer_one_shot,R.string.buffer_loop,'
          'R.drawable.ic_qs_one_shot,R.drawable.ic_qs_looping)',
          'NativeHomeRangeFooter(viewport.context,it,dark,rangeFooterIds,{reverbButtonPresentation},::dispatch)',
          'valfooter=rangeFooter?.takeIf{it.draft==id}?:returnnull', 'for(childinarrayOf<View>(viewport,footer))',
          'if(this.route=="home")returnrecordMountedRange(range)',
          '!footer.isAttachedToWindow||!footer.isLaidOut)returnnull',
          'if(rangeFooter?.draft!=key){rangeFooter?.retire()',
          'host.addView(footer,host.indexOfChild(viewport)+1,', 'footer?.bind(items,actionFocus)',
          'if(canShowFeedback)feedback.bind(feedbackEvent,feedbackPlacement?:route,dark)elsefeedback.reset()')
    edges(supplier, 'NativeHomeRangeFooter', 'funbind(items:List<PhysicalActionItem>,keys:NativeWindowActionFocus)',
          'if(isAttachedToWindow&&isEnabled&&hasWindowFocus())dispatch(id,"")',
          'buttons().bind(this,ButtonPresentation.CANCEL,24,false,ink)', 'buttons().bind(this,ButtonPresentation.SAVE,20,true,ink)',
          'keys.bind(close,"home","draft.cancel")', 'keys.bind(export,"home","range.submit")',
          'context.getString(ids.oneShotLabel)->ids.oneShotIcon', 'context.getString(ids.loopLabel)->ids.loopIcon',
          'button.cancelPendingInputEvents()button.isEnabled=falsebutton.setOnClickListener(null)')
    overlay = edges(supplier, 'NativeFeedbackOverlay', 'FrameLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT,Gravity.BOTTOMorGravity.CENTER_HORIZONTAL)',
          'valside=(18*density).roundToInt()', 'params.setMargins(side,0,side,bottom)',
          'if(event==current&&(event==null||currentDark==dark)){card?.let(::place)return}valnext=event?.let{',
          'Gravity.BOTTOMorGravity.CENTER_HORIZONTAL)}}card?.let(host::removeView)card=next',
          'privatevaltypography:()->TextViewTypography',
          'FrameLayout(host.context).apply{ReverbNativeLibraries.loadRenderer()DialogFeedbackJni.mountFeedback(this,message(it),toneName(it),dark,density)'
          'vallabel=getChildAt(0)as?TextViewcheck(childCount==1&&label!=null)',
          'if(next===card){navigationBottom=insets.getInsets(bars).bottomplace(next)}', 'if(panel)navigationBottomelse0',
          'motion.frame(timeNanos,ReverbDurationScale.read(host.context))applyPose()', 'alpha=motion.alpha',
          'if(card===view&&(!motion.composed||bottom-top!=oldBottom-oldTop))target(true,bottom-top)', 'host.addView(next)')

    require(overlay.count('typography()') == 1 and re.search(
        r'check\(childCount==1&&label!=null\)(?:\{"[^"]*"\})?typography\(\)\.bindRole'
        r'\(label,TextViewTypography\.BODY_MEDIUM\)shieldTouch\(this,label\)layoutParams=', overlay),
        'disconnected shell surface: mounted feedback typography')

    shield = overlay.partition('privatefunshieldTouch(face:FrameLayout,label:TextView){')[2].partition('funbind(')[0]
    require(all(edge in shield for edge in (
        'varaccepted=falselabel.setOnTouchListener{_,event->if(card!==face){accepted=falsereturn@setOnTouchListenerfalse}',
        'when(event.actionMasked){MotionEvent.ACTION_DOWN->{valfill=(label.backgroundas?ReverbMaterialBinding)?.getDrawable(0)as?GradientDrawable',
        'valw=label.width.toFloat()valh=label.height.toFloat()valx=event.xvaly=event.y',
        'accepted=if(fill!=null&&x>=0f&&x<w&&y>=0f&&y<h){valr=minOf(fill.cornerRadius,minOf(w,h)*.5f)',
        'valdx=maxOf(r-x,x-(w-r),0f)valdy=maxOf(r-y,y-(h-r),0f)dx*dx+dy*dy<=r*r}elsefalseaccepted}',
        'MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->{valhandled=acceptedaccepted=falsehandled}else->accepted')) and
        overlay.count('.setOnTouchListener{') == 1 and not any(token in overlay for token in (
            'performClick(', 'setOnClickListener', 'isClickable=', 'isFocusable=', 'importantForAccessibility=')),
        'disconnected shell surface: passive feedback touch shield')

    # Ordinary Android renderer, not a parallel host-only implementation.
    check_renderer_feature_contract(root)
    crate = root / 'app/src/main/rust/reverb-ui'
    cmake = (root / 'app/src/main/cpp/CMakeLists.txt').read_text()
    link = (root / SUPPLIER_ROOT / 'reverb-android.cmake').read_text()
    modules = (root / RENDERER_SRC / 'lib.rs').read_text()
    require('set(reverb_crate "${reverb_repo}/app/src/main/rust/reverb-ui")' in cmake and
            'include("${reverb_repo}/native-components/app/reverb/android/reverb-android.cmake")' in cmake and
            '--manifest-path "${reverb_crate}/Cargo.toml"' in link and '"-Wl,--whole-archive" "${reverb_archive}"' in link and
            '[lib]\npath = "../../../../../native-components/app/reverb/android/renderer/src/lib.rs"' in (crate / 'Cargo.toml').read_text() and
            'mod appearance;' in modules and 'target_os = "android", all(target_os = "linux", feature = "linux-jvm-host")))]\nmod feedback;' in modules,
            'disconnected shell surface: Android renderer sources')
    renderer = (root / RENDERER_SRC / 'feedback.rs').read_text()
    def rust(source):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    require('#[path="feedback_palette.rs"]modfeedback_palette;' in rust(renderer),
            'disconnected shell surface: palette module')
    palette = rust((root / RENDERER_SRC / 'feedback_palette.rs').read_text())
    require(all(edge in palette for edge in ('iftone=="ERROR"{returnOk(ifdark', 'letsuccess=tone=="SUCCESS";',
            'ifsdk<31{returnOk(if!success{(neutral(0),neutral(1))}', 'ifsuccess{let(fill,ink)=match(sdk>=34,dark)',
            'Ok((read(fill)?,read(ink)?))', 'Ok((neutral(0),read(ink)?))',
            'env.call_method(context,jni_str!("getColor"),jni_sig!("(I)I"),&[id.into()])')),
            'disconnected shell surface: feedback fill and ink roles')
    appearance = rust((root / RENDERER_SRC / 'appearance.rs').read_text())
    require(all(edge in appearance for edge in ('Self::Feedback(fill)=>(fill,18.0)', 'Self::Feedback(_)=>4,',
            '(true,Material::Group|Material::RecordingGroup|Material::Feedback(_))=>128', '(false,Material::Group|Material::RecordingGroup|Material::Feedback(_))=>51',
            'letgrouped=matches!(material,Material::Group|Material::RecordingGroup);', 'env.set_object_array_element(&layers,0,&base)?;',
            'env.set_object_array_element(&layers,1,&grain)?;', 'let(fill,radius)=material.geometry(theme);',
            'env.call_method(&base,jni_str!("setColor"),jni_sig!("(I)V"),&[(fillasi32).into()])')),
            'disconnected shell surface: feedback material recipe')
    mount = re.sub(r'\s+', '', renderer.partition('fn Java_app_smallthingz_nativecomponents_reverb_DialogFeedbackJni_mountFeedback')[2])
    require(all(edge in mount for edge in (
        'letlabel=mount_node(env,&parent,&node,|_|None)?;', 'lettone=tone.try_to_string(env)?;',
        'letcontext=env.call_method(&label,jni_str!("getContext"),jni_sig!("()Landroid/content/Context;"),&[])?.l()?;',
        'let(fill,ink)=feedback_palette::roles(env,&context,dark,&tone)?;',
        'appearance::background(env,&label,ReverbTheme::new(dark),Material::Feedback(fill),density)?;',
        'env.call_method(&label,jni_str!("setTextColor"),jni_sig!("(I)V"),&[(inkasi32).into()])?;', 'letstart=(16.*density).round()asi32;',
        'letinset=(8.*density).round()asi32;', 'env.call_method(&label,jni_str!("setPaddingRelative"),jni_sig!("(IIII)V"),'
        '&[start.into(),inset.into(),inset.into(),inset.into()])?;',
        'letparams=env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"),jni_sig!("(II)V"),&[(-1).into(),(-2).into()])?;',
        'env.call_method(&label,jni_str!("setLayoutParams"),jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"),&[(&params).into()])?;')),
        'disconnected shell surface: mounted feedback label geometry')


def check_playback_clock_sources(inputs, root, *, java=False):
    pkg = 'app.smallthingz.nativecomponents.reverb'
    supplier = root / SUPPLIER_ROOT / ('java' if java else 'kotlin') / SUPPLIER[1:-1]
    app = root / 'app/src'
    def body(path, package):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed playback clock input: {path.name}')
        source = path.read_text()
        require(declared_package(source) == package, f'wrong playback clock package: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))

    if java:
        code = body(supplier / 'PlaybackPositionMath.java', pkg)
        params = '(intposition,longsampled,booleanplaying,intstart,intend,longnow)'
        require('finalclassPlaybackPositionMath{' in code and 'staticintpositionAt' + params in code and
                'staticbooleanisAdvancingAt' + params in code and 'if(!playing||sampled<0||now<sampled)returnbounded;' in code and
                'returnelapsed>=remaining?upper:(int)(bounded+elapsed);' in code and
                'return(long)upper-bounded>now-sampled;' in code, 'disconnected playback clock math')
        return

    require(not any(p.name == 'RecordingPlaybackClock.kt' for p in inputs), 'legacy playback clock selected')
    code = body(supplier / 'PlaybackTransportClock.kt', pkg)
    args = '(positionMillis,sampledAtElapsedRealtimeMillis,playing,startMillis,endMillis,nowElapsedRealtimeMillis,)'
    require('dataclassPlaybackPositionAnchor(' in code and all('=PlaybackPositionMath.' + name + args in code
            for name in ('positionAt', 'isAdvancingAt')) and 'next.epoch<previous.epoch' in code and
            'next.sampledAtElapsedRealtimeMillis<previous.sampledAtElapsedRealtimeMillis)))return' in code and
            'if(displayActive)anchor?.positionAt(nowElapsedRealtimeMillis)elseheldPositionMillis' in code,
            'disconnected playback clock forwarding or stale/frozen display')
    def consumer(scope, name, *edges):
        source = body(app / scope / 'java/app/smallthingz/reverb' / (name + '.kt'), 'app.smallthingz.reverb')
        require('import' + pkg + '.PlaybackPositionAnchor' in source and all(edge in source for edge in edges),
                f'disconnected playback clock consumer: {name}')
    consumer('main', 'RecordingPlaybackService', 'PlaybackPositionAnchor(position,SystemClock.elapsedRealtime(),advancing,duration,clockEpoch,clockIdentity)',
             'playbackAnchor=anchor))')
    consumer('nativeAndroid', 'NativeHomeRangePreview',
             'if(epoch==token)show(session.sample(sample.positionSeconds,sample.sampledAtElapsedRealtimeMillis,'
             'sample.queuedUntilSeconds,token))', 'renderAnchor(next)')
    consumer('nativeAndroid', 'NativeHomeRangeContent', 'this.anchor=anchorpaintRange(input.start,input.end)',
             '(end/durationSeconds*durationMs).roundToInt(),anchor)')
    consumer('nativeAndroid', 'NativeLibraryRange', 'state.playbackAnchor?.positionAt(SystemClock.elapsedRealtime())',
             'view.bindLibrary(duration,start,end,anchor,trimming)')
    physical = body(range_view_source(root), pkg)
    require(all(edge in physical for edge in ('layers.bindDisplay(handle,duration,start,end,', 'raster.bind(handle,duration,start,end,',
            'anchor?.epoch?:0,anchor?.positionMillis?:0,anchor?.sampledAtElapsedRealtimeMillis?:0,')),
            'disconnected playback clock consumer: NativeLibraryRangeView')


def check_recording_cleanup_sources(inputs, root):
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    consumers = ('DocumentNativeIdentity', 'OptionalRecordingProbeCleanup', 'BufferedExportWork')
    owners = ('CloseableOwnership', 'RecordingReadCleanup', 'ClosePreservingPrimaryFailure')
    retained = set((root / 'scripts/native-core.gradle').read_text().partition("def retained = '''")[2].split("'''", 1)[0].split())
    require(set(consumers) <= retained and not retained.intersection(owners), 'incorrect recording cleanup retention')
    require(not any(p.stem in ('RecorderResourceCleanup', 'RecordingCleanupOracleNames') for p in inputs),
            'nonproduction recording cleanup facade selected')

    def edges(directory, name, *pieces):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'missing or shadowed recording cleanup input: {name}')
        source = path.read_text()
        body = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
        package = 'app.smallthingz.' + ('nativecomponents.reverb' if directory == supplier else 'reverb')
        require(declared_package(source) == package and all(piece in body for piece in pieces),
                f'disconnected recording cleanup: {name}')

    prefix = 'importapp.smallthingz.nativecomponents.reverb.'
    edges(main, consumers[0], 'valcleanup=optionalRecordingProbeCleanup(context,"Recordingidentitydescriptorcleanup")',
          'cleanup.use(owner=descriptor,release={it.close()},){opened->valnative=documentNativeIdentity(uri.toString(),opened.fileDescriptor)')
    edges(main, consumers[1], prefix + 'RecordingReadCleanup', 'returnRecordingReadCleanup{error->',
          'RecordingIncidentStore.recordUnexpectedErrorInBackground(appContext,source,error)')
    edges(main, consumers[2], prefix + 'runCleanupReportingException',
          'if(!handedOff&&owned!=null)runCleanupReportingException(owned::close,onReleaseFailure)')
    edges(supplier, owners[1], 'runCatching{onFailure(error)}throwerror',
          'withOwnedResource(owner=owner,release={acquired->close{release(acquired)}},block=block,)')
    edges(supplier, owners[0], 'finally{valterminalFailure=closePreservingPrimaryFailure(primaryFailure){release(owner)}',
          'if(primaryFailure==null&&terminalFailure!=null)throwterminalFailure')
    edges(supplier, owners[2], 'if(primary==null){failure=closeError}elseif(closeError!==primary){primary.addSuppressed(closeError)}')


def check_no_replace_sources(inputs, root, *, java=False):
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    platform = root / SUPPLIER_ROOT
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed no-replace input: {path.name}')
        return code(path)
    provider = platform / 'java' / SUPPLIER[1:-1] / 'NoReplaceFileMove.java'
    if java:
        adapter = selected(provider)
        selected(provider.with_name('NoReplaceMoveJni.java'))  # Existing native ABI check is independent.
        require('NO_REPLACE_MOVE_NAME_TOO_LONG=65536;' in adapter and
                'if(status==NO_REPLACE_MOVE_NAME_TOO_LONG)returnnewNoReplaceMoveNameTooLong(source,destination);' in adapter and
                'if(status<0){returnnewNoReplaceMoveUnsupported(' in adapter and
                all(adapter.count('new' + error + '(') == 1 for error in ('NoReplaceMoveNameTooLong', 'NoReplaceMoveUnsupported')) and
                'returnnewFileSystemException(source,destination,reason);' in adapter and
                'if(loadFailure!=null)thrownewIOException(' in adapter and
                'ReverbNativeLibraries.loadCore();}catch(LinkageError|SecurityExceptionfailure){loadFailure=failure;}' in adapter and
                'byte[]directory=utf8(parent.getPath());byte[]oldName=utf8(from.getName());byte[]newName=utf8(to.getName());'
                'ensureLoaded();intstatus;try{status=NoReplaceMoveJni.renameNoReplace(directory,oldName,newName);'
                '}catch(LinkageErrorfailure){thrownewIOException(' in adapter and
                'if(status!=0)thrownoReplaceMoveFailure(status,from.getPath(),to.getPath(),' in adapter and
                'StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)'
                '.onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))' in adapter,
                'disconnected no-replace adapter or uncertain failure classification')
        native = code(platform / 'cpp/no_replace_file_move.c')
        target = code(platform / 'reverb-android.cmake').partition('add_library(reverb_file_moveSHARED')[2].partition(')')[0]
        require('"${reverb_app_platform}/cpp/no_replace_file_move.c"' in target and
                '#defineREVERB_MOVE_NAME_TOO_LONG65536' in native and
                'Java_app_smallthingz_nativecomponents_reverb_NoReplaceMoveJni_renameNoReplace(' in native and
                'if(syscall(SYS_renameat2,directory,source,directory,destination,RENAME_NOREPLACE)!=0){result=errno;'
                'if(result==ENOSYS||result==EOPNOTSUPP||result==EINVAL)result=-result;}' in native and
                'done:if(result==ENAMETOOLONG)result=REVERB_MOVE_NAME_TOO_LONG;'
                'if(directory>=0&&close(directory)!=0&&result<=0)result=errno;' in native,
                'disconnected no-replace native result or close uncertainty')
        return
    retained = (root / 'scripts/native-core.gradle').read_text().partition("def retained = '''")[2].split("'''", 1)[0].splitlines()
    require('RecordingRenameConsent' in retained and 'NoReplaceFileMove' not in retained and
            not (main / 'NoReplaceFileMove.kt').exists() and all(p.stem != 'NoReplaceFileMove' or p == provider for p in inputs),
            'retired no-replace app owner')
    consent, files, repo, recovery = (selected(main / (name + '.kt')) for name in
        ('RecordingRenameConsent', 'RecordingFiles', 'RecordingRepository', 'DeletionClaimCopyRecovery'))
    ref = 'NoReplaceFileMove::moveFileWithoutOverwrite'
    require(all('importapp.smallthingz.nativecomponents.reverb.NoReplaceFileMove' in s for s in (files, repo, recovery)) and
            'catch(failure:NoReplaceMoveNameTooLong){throwRecordingRenameDefiniteFailure(' in consent and
            'attemptRecordingRenameMove{NoReplaceFileMove.moveFileWithoutOverwrite(source,target)}'
            '}catch(_:NoReplaceMoveUnsupported){returncopiedRecording(copyFileForPublication(' in files and
            'moveFile(source,destination)}catch(unsupported:NoReplaceMoveUnsupported){'
            'returncopyOnUnsupported?.invoke(destination)?:throwunsupported}' in files and
            all(name + ':(File,File)->Unit=' + ref in files for name in ('moveFile', 'rollbackMove', 'recoveryMove')) and
            'rollbackMove(target,source)' in files and 'restoreMove:(File,File)->Unit=' + ref in repo and
            'restoreMove(claim,original)' in repo and 'nativeMove:(File,File)->Unit=' + ref in recovery and
            'nativeMove(claim,destination)return}catch(_:NoReplaceMoveUnsupported){}valexpected=io.fingerprint(claim)' in recovery,
            'disconnected no-replace rename, rollback, or owned-copy admission')


def check_shuttle_worker_sources(inputs, root, *, java=False):
    platform = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1]
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'missing or shadowed shuttle input: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    if java:
        worker = selected(platform / 'ShuttlePcmWorker.java')
        selected(platform / 'ShuttlePcmJni.java')  # Existing bridge ABI is checked separately.
        require('publicShuttlePcmWorker(Supplier<float[]>kernelTable,Runnableadmission){'
                'this.kernelTable=Objects.requireNonNull(kernelTable,"kernelTable");'
                'this.admission=Objects.requireNonNull(admission,"admission");}' in worker and
                worker.count('ReverbNativeLibraries.loadCore()') == 1 and
                'if(availability==0){try{ReverbNativeLibraries.loadCore();' in worker and
                'returnShuttlePcmJni.coarsePhaseNative(window,tail,channels,reverse,nominal,first,last,grain,output,overlap,stride);' in worker and
                'admission.run();if(sourceStep<=1.0||sourceFrames>MAX_SOURCE_FRAMES||sourceStep>6.0||!available())returnnull;' in worker and
                'scratch.handle=ShuttlePcmJni.createScratchNative(kernelTable.get(),admission);' in worker and
                worker.count('kernelTable.get()') == 1 and
                'result=Objects.requireNonNull(ShuttlePcmJni.filterWithScratchNative(scratch.handle,input,firstSourceFrame,sourceFrames,channelCount,'
                'reverse,outputFrames,sampleFrames,sourceStep,admission),' in worker and
                'ShuttlePcmJni.releaseScratchNative(owned);' in worker and 'admission.run();returnresult;' in worker,
                'disconnected shuttle worker JNI, lazy table or admission')
        return
    roster = (root / 'scripts/native-core.gradle').read_text().partition("def retained = '''")[2].split("'''", 1)[0].splitlines()
    require({'PcmRateConverter', 'PcmConversionAdmission', 'RangeExportAudio', 'ShuttlePhaseAlignment'} <= set(roster) and
            'ShuttlePcmNative' not in roster and not (main / 'ShuttlePcmNative.kt').exists(),
            'retired shuttle source or retention entry')
    require(not any(p.stem in ('ShuttlePcmNative', 'ShuttlePcmBinding', 'ShuttlePcmWorker') and
                    p != platform / 'ShuttlePcmWorker.java' for p in inputs), 'retired or shadow shuttle owner')
    pcm, admission, export, phase = (selected(main / (n + '.kt')) for n in
                                      ('PcmRateConverter', 'PcmConversionAdmission', 'RangeExportAudio', 'ShuttlePhaseAlignment'))
    require('internalobjectShuttlePcmBinding{@JvmFieldvalworker=ShuttlePcmWorker({PcmRateConverter.kernelTableForShuttle()},'
            'Runnable{checkPcmConversionNotInterrupted()},)}' in pcm and 'privatevaltable:FloatArraybylazy{' in pcm and
            'funkernelTableForShuttle():FloatArray=table' in pcm and pcm.count('kernelTableForShuttle(') == 2 and
            pcm.count('ShuttlePcmBinding') == 1 and pcm.count('ShuttlePcmWorker') == 2 and 'ReverbNativeLibraries' not in pcm and
            'importapp.smallthingz.nativecomponents.reverb.ShuttlePcmWorker' in pcm and
            'funcheckPcmConversionNotInterrupted(){if(Thread.currentThread().isInterrupted)throwInterruptedIOException(' in pcm and
            'checkPcmConversionAdmission()}' in pcm and 'pcmConversionAdmission.get()?.invoke()' in admission,
            'disconnected shuttle binding, table or admission')
    owner = 'ShuttlePcmBinding.worker.'
    require('withPcmConversionAdmission(::checkTransportCurrent){' in export and 'nativeScratchRun=' + owner + 'openRun()' in export and 'nativeScratchRun?.close()' in export and
            owner + 'filter(input,0,inputFrames,channelCount,reverse,outputFrames,outputFrames,sourceStep)?.let{samples->' in export and
            'write(frame,channel,samples[frame*channelCount+channel])' in export and
            'valcandidate=' + owner + 'coarsePhase(window,previousTail,channelCount,signedRate<0f,' in phase and
            'valbest=if(candidate>=0)candidateelsecoarseManaged(' in phase and
            'valnativeSamples=' + owner + 'filter(window,best,grainFrames,channelCount,signedRate<0f,' in phase and
            'nativeSamples?.get(frame*channelCount+channel)?:converter!!.sample(position,channel)' in phase,
            'disconnected shuttle export or phase worker')


def check_silence_fft_sources(inputs, root, *, java=False):
    platform = root / SUPPLIER_ROOT
    bridge = platform / 'java' / (VIS_FFT[1:-1] + '.java')
    if java:
        require({p for p in inputs if p.stem == bridge.stem} == {bridge}, 'missing or shadowed silence FFT bridge')
        return  # Common supplier Java check validates the exact static native table.
    source = root / 'app/src/main/java/app/smallthingz/reverb/SilenceGate.kt'
    require({p for p in inputs if p.stem == source.stem} == {source}, 'missing or shadowed retained SilenceGate.kt')
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    kt = code(source)
    analyze = kt.partition('classSilenceSpectrum(')[2].partition('funanalyze(')[2].partition('repeat(channels){channel->')[2]
    require('importapp.smallthingz.nativecomponents.reverb.VisualizationFft' in kt and
            'valspectrum=SilenceSpectrum(sampleRate,channels,format)' in kt and 'spectrum.analyze(buffer,frames,' in kt and
            'valbinCount:Int=size/2+1' in kt and
            'privatevalreal=DoubleArray(size+2)' in kt and 'privatevalimaginary=DoubleArray(size)' in kt and
            'privatefunrawPower(bin:Int):Double=real[binCount+bin]' in kt and 'channelPowers' not in kt and
            'valscale=4.0/(gain*gain)repeat(channels){channel->' in kt and
            analyze.startswith('if(frames<size)real.fill(0.0,0,size)imaginary.fill(0.0)') and
            'sample(bytes,i*frameBytes+channel*format.bytesPerSample)' in analyze and
            'mean/=framesfor(iin0untilframes){valindex=pad+ireal[reverse[index].toInt()]=(samples[i]-mean)*analysisWindow[index]}'
            'VisualizationFft.silencePowersBitReversed(real,imaginary,cosine,sine,scale)'
            'for(iin0untilbinCount){varpower=rawPower(i)' in analyze and kt.count('VisualizationFft.') == 1 and
            all(edge in analyze for edge in ('power>=rawPower(i-1)&&power>=rawPower(i+1)',
                'valleft=sqrt(rawPower(i-1))valcentre=sqrt(power)valright=sqrt(rawPower(i+1))',
                'lowPower=max(lowPower,rawPower(bin))highPower=max(highPower,rawPower(nyquistBin-bin+1))',
                'vallow=lowPower>rawPower(edgeBins+1)', 'highPower>rawPower(nyquistBin-edgeBins)',
                'detectedPowers[channel*binCount+i]=power', 'if(frames>=hop){calibrateEdgeTone(channel,frames,gain)}',
                'retainProjectedResidual(channel,frames,hz,cosine,sine,first,last)',
                'real[bin]-=projectedReal;imaginary[bin]-=projectedImaginary',
                'detectedPowers[index]=(real[bin]*real[bin]+imaginary[bin]*imaginary[bin])*binScale')),
            'disconnected per-channel silence FFT power layout')
    unit = 'cpp/visualization_fft.c'
    native = code(platform / unit)
    symbol = 'Java_' + VIS_FFT[1:-1].replace('/', '_') + '_' + SILENCE_FFT
    entry = native.partition('JNIEXPORTvoidJNICALL' + symbol + '(JNIEnv*env,jclasscls,jdoubleArrayreal,jdoubleArrayimaginary,'
                             'jdoubleArraycosine,jdoubleArraysine,jdoublescale){')[2]
    require('silenceRealBitReversed' not in native and
            'constjsizen=(*env)->GetArrayLength(env,imaginary);' in entry and
            '(*env)->GetArrayLength(env,real)!=n+2' in entry and
            'silence_butterflies(n,re,im,cs,sn);constjsizehalf=n/2;for(jsizei=0;i<=half;++i){'
            'constjdoublebin_scale=(i==0||i==half)?scale*0.25:scale;'
            're[half+1+i]=(re[i]*re[i]+im[i]*im[i])*bin_scale;}mode=0;release:' in entry and
            all(f'{ptr}=(*env)->GetDoubleArrayElements(env,{name},NULL)' in entry for ptr, name in
                (('re', 'real'), ('im', 'imaginary'), ('cs', 'cosine'), ('sn', 'sine'))) and
            'for(jsizelength=4;length<=n;length*=2)' in native and
            all(f'ReleaseDoubleArrayElements(env,{name},{ptr},mode)' in entry for name, ptr in (('real','re'), ('imaginary','im'))) and
            'constjdoubletr=c*rb-s*ib,ti=c*ib+s*rb;re[b]=ra-tr;im[b]=ia-ti;re[a]=ra+tr;im[a]=ia+ti;' in native,
            'disconnected double silence FFT translation unit')
    stock = (root / 'app/src/main/cpp/CMakeLists.txt').read_text()
    require('include("${reverb_repo}/native-components/app/reverb/android/reverb-android.cmake")' in stock,
            'missing Android silence FFT target')
    cmake = re.sub(r'#[^\n]*', '', (platform / 'reverb-android.cmake').read_text())
    host = re.sub(r'(?m)^\s*#[^\n]*', '', (root / 'scripts/build_native_core_host.sh').read_text())
    token = '"${reverb_app_platform}/' + unit + '"'
    strict = {'-fno-fast-math', '-fno-associative-math', '-ffp-contract=off'}
    properties = re.findall(r'set_source_files_properties\(([^()]*)\s+PROPERTIES\s+COMPILE_OPTIONS\s+"([^"]+)"\)', cmake)
    target = re.search(r'add_library\(reverb_file_move\s+SHARED\s+([^()]*)\)', cmake)
    require(target and token in target[1].split() and any(token in names.split() and strict <= set(flags.split(';'))
            for names, flags in properties), 'missing strict Android silence FFT source')
    def roster(name):
        return [word for values in re.findall(r'^' + name + r'\+?=\(([^()]*)\)', host, re.M) for word in values.split()]
    pairs = list(zip(roster('classes'), roster('units')))
    flags = re.search(r'^flags=\(([^()]*)\)', host, re.M)
    require(pairs.count(('VisualizationFft', unit)) == 1 and flags and strict <= set(flags[1].split())
            and '"${compiler[@]}" "${flags[@]}" "${headers[@]}"' in host and '-c "$src/${units[i]}"' in host
            and 'lib=libreverb_file_move.so' in host and '"$tmp"/*.o -lm -o "$tmp/$lib"' in host,
            'missing strict host silence FFT source')
    require(not re.search(r'-(?:Ofast|ffast-math|fassociative-math|ffp-contract=(?:fast|on))\b', cmake + host),
            'relaxed silence FFT compile options')


def check_settings_toolbar_reveal_sources(inputs, root):
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    def selected(directory, name, *wanted):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed Settings toolbar/reveal input: {name}')
        raw = path.read_text()
        require(declared_package(raw) == (SUPPLIER if directory == kt else APP)[1:-1].replace('/', '.'),
                f'wrong Settings toolbar/reveal package: {name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        for edge in wanted:
            require(edge in code, f'disconnected Settings toolbar/reveal {name}: {edge}')
        return code
    selected(app, 'NativeSettingsScreen', 'button("tile.create",activity.getString(R.string.tiles_ui_create),enabled=rowEnabled&&o.tileCapacityDraftReady()){'
             'if(!t.editorState.editorOpen&&t.options?.size?.let{it<QUICK_SAVE_TILE_COUNT}==true){t.openCreation()t.inline?.let{opened->creationReveal=NativeSettingsCreationReveal(opened.target,ready={'
             'tileGeometryReady(opened)}){active&&!closed&&host.isCurrentRoute&&t.inline===opened&&t.editorState.target===opened.target',
             '.copy(settingsCreationReveal=creationReveal.takeIf{ready})', 'if(creationReveal?.target!==target){creationReveal?.cancel()')
    selected(app, 'NativeScreen', 'valsettingsCreationReveal:NativeSettingsCreationReveal<QuickSettingsTileEditorTarget>?=null')
    selected(app, 'NativeReverbWindow', 'valpinnedToolbar=NativeSettingsPinnedToolbar(R.color.reverb_window_dark,R.color.reverb_window_light)',
             'valcontrols=scene?.getChildAt(1)as?ViewGroup', 'if(route=="settings"&&controls!=null)pinnedToolbar.bind(controls,viewport,placedItems,dark)elsepinnedToolbar.clear()',
             'valreveal=page.settingsCreationReveal.takeIf{route=="settings"&&page.sheet==null&&page.anchoredMenu==null}',
             'valrevealChanged=creationReveal!==revealif(revealChanged){creationReveal?.cancel()creationReveal=reveal}',
             'creationReveal?.let{reveal->reveal.place(viewport,placedItems,geometry){creationReveal===reveal&&scroll===viewport&&started&&!closed&&!awaitingPage&&',
             '!showingAbout&&route=="settings"&&sheet==null&&pendingPosition==null}', 'if(scroll===this&&route=="settings"&&!updating&&t!=oldt)creationReveal?.cancel()')
    bar = selected(kt, 'NativeSettingsPinnedToolbar', 'funbind(controls:ViewGroup,viewport:ScrollView,items:List<PhysicalActionItem>,dark:Boolean)',
             'navigation=controls.getChildAt(1)done=controls.getChildAt(2)', 'plate?.setBackgroundColor(viewport.context.getColor(if(dark)darkColorelselightColor))', 'onTouchEvent(event:MotionEvent):Boolean=forwardTouch(this,event)',
             'outer.addView(it,outer.indexOfChild(viewport)+1,', 'viewport.viewTreeObserver.addOnPreDrawListener(update)',
             'ViewTreeObserver.OnPreDrawListener{updateGeometry();true}', 'for(iin3untilcontrols.childCount)clipBelowToolbar(controls.getChildAt(i),lowerEdge)',
             'bounds.top=maxOf(bounds.top,edge-view.top).coerceAtMost(bounds.bottom)view.clipBounds=bounds',
             'pressed?.let{view->view.getLocationOnScreen(target)valcopy=MotionEvent.obtain(event)try{', 'copy.offsetLocation((origin[0]-target[0]).toFloat(),(origin[1]-target[1]).toFloat())'
             'view.dispatchTouchEvent(copy)}finally{copy.recycle()}', 'for((view,clip)inpreviousClips)view.clipBounds=clip')
    require(('pressed=listOfNotNull(navigation,done).firstOrNull' in bar or
             'valnav=navigationvalsave=donepressed=hitButton(nav,x,y)?:hitButton(save,x,y)' in bar)
            and 'view.isEnabled&&pointerRect.contains(x.toInt(),y.toInt())' in bar, 'disconnected Settings toolbar/reveal hit test')
    selected(kt, 'NativeSettingsSelectorSlots', 'SelectorSection(tileLayer.context,"tile.buffer",tileBufferIds,recipe,selectorResources,options.first().tileBuffer,dispatch).also{tileLayer.addView(it)}', 'tag="$sectionId.capsule"', 'addView(capsule)')
    selected(kt, 'NativeSettingsCreationReveal', 'funplace(viewport:ScrollView,items:List<PhysicalActionItem>,geometry:IntArray,live:()->Boolean)',
             'if(!ready()||!isCurrent())return', 'valcapsule=viewport.findViewWithTag<View>("tile.buffer.capsule")?:return',
             'when(items[geometry[at]].id){"save"->toolbar=geometry[at+4]"tile.cancel"->bottom=geometry[at+4]+',
             'scheduled=OneShotPreDrawListener.add(viewport){scheduled=nullif(!pending||!live()||!isCurrent())return@add',
             'if(!capsule.isAttachedToWindow||capsule.height<=0)return@add', 'content.offsetDescendantRectToMyCoords(capsule,rect)',
             'valleading=rect.top-(8*density).roundToInt()-toolbarvaldestination=DetailRevealGeometry.creation(viewport.scrollY,height,leading,bottom)'
             'cancel()viewport.scrollTo(0,destination)', 'funcancel(){pending=falsescheduled?.removeListener()scheduled=null}')


def check_settings_dropdown_retirement_source(raw):
    # Source ownership/ordering only; this does not execute Android focus or cleanup.
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    require('privatevarmutationVersion=0L' in code and
            'privatefunnextMutation():Long{check(mutationVersion<Long.MAX_VALUE)' in code and
            'return++mutationVersion}' in code, 'dropdown retirement mutation sequence')
    bind = code.partition('funbindRow(')[2].partition('privatefunopen(')[0]
    require('originX:Int,originY:Int):View?{valcall=nextMutation()if(item.dropdown==null)' in bind,
            'dropdown retirement bind invalidation')
    require('valslot=slots[item.id]?:run{' in bind and 'slots.getOrPut(item.id)' not in bind,
            'dropdown retirement delayed slot publication')
    require('if(mutationVersion!=call)returnnullSlot(face,style,item).also{created->slots[item.id]=createdface.tag=item.id' in bind,
            'dropdown retirement preregistration')
    require('if(!currentBinding(call,item.id,slot,layer))returnnullpopup?.takeIf{it.anchor===slot.face}?.let{if(!it.accepts(item))it.close()}if(!currentBinding(call,item.id,slot,layer))returnnullslot.item=item' in bind,
            'dropdown retirement superseded bind after close')
    require('mutationVersion==call&&slots[id]===slot&&slot.face.parent===layer' in code and
            'slot.face.bindSettingsAnchor(item)if(!currentBinding(call,item.id,slot,layer))returnnullslot.face.dividerAtStart=dividerAtStart' in bind and
            'slot.face.applyMountedSceneBounds(bounds,offset,originX,originY)if(mutationVersion!=call)returnnull' in bind,
            'dropdown retirement post-bind ownership')
    opened = code.partition('privatefunopen(slot:Slot){')[2].partition('funretain(')[0]
    require(opened.startswith('if(slots[slot.item.id]!==slot)returnvalanchor=slot.face'),
            'dropdown retirement stale click admission')
    require('try{window.show()}catch(failure:Throwable){closePreservingPrimaryFailure(failure){window.close()}throwfailure}' in opened,
            'dropdown retirement show primary failure')
    retired = code.partition('funretain(ids:Set<String>){')[2].partition('funclear()')[0]
    for edge in (
        'valcall=nextMutation()varretiring:ArrayList<Slot>?=null',
        'for((id,slot)inslots){if(idinids)continueif(retiring==null)retiring=ArrayList()retiring.add(slot)}for(slotinretiring?:return){',
        'if(mutationVersion!=call)returnvalid=slot.item.idif(slots[id]!==slot)continue',
        'valoldParent=slot.face.parentas?FrameLayoutvaloldPopup=popup?.takeIf{it.anchor===slot.face}',
        'slots.remove(id)slot.face.setOnClickListener(null)oldPopup?.close()',
        'if(slot.face.parent===oldParent)oldParent?.removeView(slot.face)',
    ):
        require(edge in retired, 'dropdown retirement ownership/order: ' + edge)
    require('slots.iterator()' not in retired and 'iterator.remove()' not in retired,
            'dropdown retirement live iterator')


def check_settings_dropdown_window_source(raw):
    # Exact original Window call boundaries; SOURCE only, not focus/JNI execution.
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    helper = code.partition('privatefunownsDropdownPass(')[2].partition('privatefunrenderScene(')[0]
    for edge in (
        '):Boolean=validationPass==pass&&updatingPass==pass&&updating&&',
        'started&&!closed&&!awaitingPage&&!drawingPreview&&',
        'handle==sceneHandle&&items===publication&&route==destination&&showingAbout==covered&&dark==sceneDark&&',
        'layer!=null&&content!=null&&layers!=null&&layer!==retiringValidationLayer&&',
        'fieldsHost===layer&&contentHost===content&&surface===layers&&scroll===viewport&&',
        'layer.parent===layers&&content.parent===layers&&layers.parent===viewport&&viewport.parent===host',
    ):
        require(edge in helper, 'dropdown Window currentness: ' + edge)
    render = code.partition('privatefunrenderScene(')[2].partition('privatefun')[0]
    require('valcoveredAtEntry=showingAboutvaldropdownRoute=routevalpass=++validationPass' in render,
            'dropdown Window captured route/pass')
    guard = 'if(!ownsDropdownPass(pass,filledHandle,savedItems,savedFields,filledContent,filledLayers,viewport,dropdownRoute,coveredAtEntry,savedDark))return'
    branch = render.partition('if(item.kind=="settings-dropdown"&&route=="settings"){')[2].partition('if(route=="settings"&&(item.kind=="settings-curve"')[0]
    require(branch.startswith(guard + 'valanchor=if(showingAbout||sheet!=null)item.copy(enabled=false)elseitem'),
            'dropdown Window pre-bind owner')
    require('valface=dropdownSlots.bindRow(checkNotNull(savedFields),anchor,geometry,offset,dividerAtStart,0,0)' + guard +
            'if(anchor.dropdown!=null&&face==null){fullRenderPending=truereturn}dropdownIds.add(item.id)}' in branch,
            'dropdown Window returned bind admission')
    require(guard + 'dropdownSlots.retain(dropdownIds)' + guard + 'if(!mounted){' in render,
            'dropdown Window retirement boundary')
    require('if(layoutUpdating&&updatingPass==pass)updating=false' in render,
            'dropdown Window exact finally owner')
    require('restoreEditors()' + guard + 'if(renameFocus!=null)viewport.post{' in render,
            'dropdown Window editor-focus handback')


def check_settings_dropdown_sources(inputs, root, *, java=False):
    if java:
        # The ordinary supplier loop validates the existing native method descriptor.
        bridge = root / SUPPLIER_ROOT / 'java' / (MIGRATED[DROPDOWN][1:-1] + '.java')
        require({p for p in inputs if p.stem == bridge.stem} == {bridge}, 'missing or shadowed Settings dropdown bridge')
        pair = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'ReverbDropdownPair.java'
        require({p for p in inputs if p.stem == pair.stem} == {pair}, 'missing or shadowed Settings dropdown pair')
        raw = pair.read_text()
        require(declared_package(raw) == SUPPLIER[1:-1].replace('/', '.'), 'wrong dropdown pair package')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        for edge in ('finalclassReverbDropdownPair{privateReverbDropdownPair(){}',
                     'staticbooleanatStart(StringpreviousId,StringcurrentId,int[]geometry,intat,booleanrtl)',
                     'if(!(("choice.sample".equals(previousId)&&"choice.rate".equals(currentId))||("choice.source".equals(previousId)&&"choice.route".equals(currentId))))returnfalse;',
                     'intbefore=at-5;returngeometry[before+1]<=geometry[before+3]&&geometry[at+1]<geometry[at+3]&&geometry[at+2]<geometry[at+4]&&',
                     'geometry[before+2]==geometry[at+2]&&geometry[before+4]==geometry[at+4]&&(rtl?geometry[at+3]==geometry[before+1]:geometry[before+3]==geometry[at+1]);'):
            require(edge in code, 'disconnected dropdown pair: ' + edge)
        return
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    platform = root / 'native-components/platform/android'
    def selected(directory, name, *edges):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed selected dropdown source: {name}')
        raw = path.read_text()
        require(declared_package(raw) == ('org.smallthingz.ui' if directory == platform else (SUPPLIER if directory == kt else APP)[1:-1].replace('/', '.')),
                f'wrong dropdown package: {name}')
        text = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        for edge in edges:
            require(edge in text, f'disconnected dropdown {name}: {edge}')
        return text
    selected(app, 'NativeSettingsScreen', 'NativeSettingsDropdownModel(keys,items.map(display),items.indexOf(current))',
             'dropdown=dropdown)){key->items.getOrNull(keys.indexOf(key))?.let(apply)}')
    selected(app, 'NativeScreen', 'importapp.smallthingz.nativecomponents.reverb.SettingsDropdownItem',
             'overridevaldropdown:NativeSettingsDropdownModel?=null')
    require(re.search(r'data class NativeItem\([^)]*\)\s*:[^\n]*\bSettingsDropdownItem\b', (app / 'NativeScreen.kt').read_text()),
            'missing Settings dropdown item port')
    host = selected(app, 'NativeReverbWindow', 'if(item.kind=="settings-dropdown"&&route=="settings"){',
                    'valdividerAtStart=settingsDropdownDividerAtStart(placedItems,geometry,offset,rtl)',
                    'dropdownSlots.retain(dropdownIds)',
                    'valsettingsPreview=if(route=="settings")NativeSettingsPreviewFaces(fields,ReverbCalibrationFaceIds.curve,ReverbCalibrationFaceIds.press,clearanceDialResources,R.string.compression_faster,R.string.compression_smaller,reverbTypography,)',
                    'settingsPreview?.placeRecording(visual.items,geometry,dark,', 'settingsPreview?.close()')
    check_settings_dropdown_window_source(host)
    require('valdropdownSlots=NativeSettingsDropdownSlots(R.string.open_options,R.string.native_dropdown_previous_option,'
            'R.string.native_dropdown_next_option,::dispatch,)' in host, 'disconnected dropdown live dispatch/resources')
    preview = selected(kt, 'NativeSettingsPreviewFaces', 'NativeSettingsCalibrationSlots(curveIds,pressIds,clearance){_,_->}', 'target.addView(face,FrameLayout.LayoutParams(', 'ClearanceDial(target.context,clearance).also{dial=itit.bind(item,dark,null)}',
                       'calibration.bindRow(target,item,dark,geometry,at,preview=true,dialAllowed=true,originX=originX,originY=originY)', 'varfailure=closePreservingPrimaryFailure(null){calibration.clear()}failure=closePreservingPrimaryFailure(failure){oldCompression?.close()}')
    branch = preview.partition('"settings-dropdown"->{')[2].partition('"compression-slider"->')[0]
    require(branch == 'if(item.dropdown==null)continuevalstyle=ChoiceStyle(target.context,android.R.attr.isLightTheme)'
            'settingsDropdownRow(target.context,style).apply{bindSettingsAnchor(item)dividerAtStart=settingsDropdownDividerAtStart(items,geometry,at,target.layoutDirection==View.LAYOUT_DIRECTION_RTL)}}', 'non-inert Settings dropdown preview')
    lifetime = selected(kt, 'NativeSettingsDropdownSlots', 'interfaceSettingsDropdownItem:PhysicalActionItem{valdropdown:NativeSettingsDropdownModel?}',
             'funsettingsDropdownRow(context:Context,style:ChoiceStyle,first:Boolean=false,last:Boolean=false,popup:Boolean=false,):ChoiceRow{returnChoiceRow(context,style).also{row->row.clipLabelsToOneLine()valgrain=ReverbMaterialBinding.foregroundGrain(row)if(popup)row.surface(first,last,popup,grain)elserow.fieldSurface(grain)}}',
             'valmodel=requireNotNull(item.dropdown)bind(item.label,item.value,option=false,marked=false)'
             'isEnabled=item.enabled&&model.selectedinmodel.keys.indices}',
             'valface=settingsDropdownRow(layer.context,style)', 'face.setOnClickListener{open(created)}face.accessibilityDelegate=openOptionslayer.addView(face)', 'slot.item=itemslot.face.bindSettingsAnchor(item)if(!currentBinding(call,item.id,slot,layer))returnnullslot.face.dividerAtStart=dividerAtStart',
             'NativeSettingsDropdownWindow(anchor,slot.style,host,slot.item,previousOptionLabel,nextOptionLabel,{key->'
             'if(slots[slot.item.id]===slot&&slot.item.enabled)dispatch(slot.item.id,key)', 'try{window.show()}catch(')
    check_settings_dropdown_retirement_source(lifetime)
    selected(kt, 'NativeSettingsDropdownSlots',
             'if(at<6||at>geometry.size-5||(at-1)%5!=0)returnfalsevalbefore=at-5',
             'valcurrent=items.getOrNull(geometry[at])?:returnfalsevalprevious=items.getOrNull(geometry[before])?:returnfalse',
             'if(current.kind!="settings-dropdown"||previous.kind!="settings-dropdown"||current.dropdown==null||previous.dropdown==null)returnfalse',
             'returnReverbDropdownPair.atStart(previous.id,current.id,geometry,at,rtl)}',
             'funbind(layer:FrameLayout,item:SettingsDropdownItem,bounds:IntArray,offset:Int)=bind(layer,item,bounds,offset,false)',
             'if(item.dropdown==null){slots[item.id]?.face?.dividerAtStart=falsereturnnull}',
             'dividerAtStart:Boolean){bindRow(layer,item,bounds,offset,dividerAtStart,0,0)}',
             'check(slots[item.id]?.face?.parent?.let{it!==layer}!=true)',
             'slot.face.applyMountedSceneBounds(bounds,offset,originX,originY)',
             'returnif(slots[item.id]===slot&&slot.item===item&&slot.face.parent===layer)slot.faceelsenull')
    selected(kt, 'MountedSceneBounds',
             'internalfunView.applyMountedSceneBounds(words:IntArray,offset:Int)=applyMountedSceneBounds(words,offset,0,0)',
             'valleft=Math.subtractExact(words[offset+1],originX)valtop=Math.subtractExact(words[offset+2],originY)',
             'valwidth=words[offset+3]-words[offset+1]valheight=words[offset+4]-words[offset+2]')
    selected(platform, 'ChoiceRow', 'funfieldSurface(shader:BitmapShader){background=LocalGrainChoiceSurface.field(style,shader)}',
             'funsurface(first:Boolean,last:Boolean,popup:Boolean,shader:BitmapShader){background=LocalGrainChoiceSurface(style,first,last,popup,shader)}',
             'foreground=RippleDrawable(ColorStateList.valueOf(0x18888888),null,null)',
             'var dividerAtStart:Boolean=false'.replace(' ', ''),
             'if(field==value)returnif(value&&startDivider==null){startDivider=Paint(Paint.ANTI_ALIAS_FLAGorPaint.DITHER_FLAGorPaint.FILTER_BITMAP_FLAG).apply{style=Paint.Style.STROKEstrokeWidth=1f}}field=valueinvalidate()',
             'overridefundraw(canvas:Canvas){super.draw(canvas)if(dividerAtStart){valpaint=checkNotNull(startDivider)paint.color=style.edge',
             'valx=if(layoutDirection==LAYOUT_DIRECTION_RTL)width-.5felse.5fcanvas.drawLine(x,0f,x,height.toFloat(),paint)')
    selected(platform, 'ChoiceStyle', 'privatevarfieldOnly=false',
             'funfield(style:ChoiceStyle,shader:BitmapShader)=LocalGrainChoiceSurface(style,false,false,false,shader).also{it.fieldOnly=true}',
             'fill.color=style.fieldgrain.alpha=style.grainAlphacanvas.drawRect(0f,0f,w,h,fill)canvas.drawRect(0f,0f,w,h,grain)if(popup||fieldOnly)return',
             'strokeOutline(canvas,seam)canvas.restoreToCount(inside)drawSides(canvas,w,h,seam)',
             'finally{canvas.restoreToCount(checkpoint)}')
    selected(kt, 'NativeSettingsDropdownWindow', 'valmodel=checkNotNull(item.dropdown)', 'funshow(){ReverbNativeLibraries.loadRenderer()',
             'if(!live()){close();return}', 'select(model.keys[index])',
             'valrange=SettingsDropdownBridge.mountedRows(model.keys.size,position,ceil(slot.toFloat()/row).toInt(),'
             'ceil((available-slot-row).toFloat()/row).toInt())valmounted=(rangeushr32).toInt()..range.toInt()',
             'for(indexinmounted){valface=rows.getOrPut(index){settingsDropdownRow(context,style,popup=true).also{face->')


def check_recording_preview_sources(inputs, root):
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    def selected(directory, name):
        path = directory / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, 'missing or shadowed Recording preview ' + name)
        raw = path.read_text()
        require(declared_package(raw) == (SUPPLIER if directory == kt else APP)[1:-1].replace('/', '.'),
                'wrong Recording preview package ' + name)
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
    host = selected(app, 'NativeReverbWindow').partition('funmotionPreview(')[2].partition('privatefuncurrentPacket(')[0]
    face = selected(kt, 'NativeSettingsPreviewFaces')
    wheel = selected(kt, 'NativeSettingsDurationSlots')
    section = selected(kt, 'NativeSettingsRecordingSection')
    receipt = selected(kt, 'NativeSettingsRecordingReceipt')
    stages = ('valpreviewDark=dark', 'valpreviewContext=', 'RendererBridge.openConfigured(',
              'previewRecordingSection.attachToWindow(temporary)', 'elsepresentPreview(payload)',
              'RendererBridge.refitSettingsTiles(temporary,',
              'NativeSettingsRecordingReceipt.read(temporary,visual.items,geometry,IntArray(7))',
              'settingsPreview?.placeRecording(', 'settingsDurationSlots.mountRecordingPreview(',
              'section.placePreview(recordingReceipt,previewDark)', 'layers.measure(', 'layers.layout(',
              'layers.draw(canvas)', 'settingsDurationSlots.drawPreviewOutsideRecording(')
    require(all(host.count(x) == 1 for x in stages) and
            [host.index(x) for x in stages] == sorted(host.index(x) for x in stages),
            'disconnected Recording preview final output/placement order')
    require('if(!ownsPreviewScene())returnnullpreviewRecordingSection.attachToWindow(temporary)if(!ownsPreviewScene())returnnull' in host and
            'validationPass==ownerPass&&items===ownerItems&&handle==ownerHandle&&this.route==ownerRoute' in host and
            'fieldsHost===ownerFields&&contentHost===ownerContent&&surface===ownerLayers&&scroll===ownerScroll' in host and
            'host.width==width&&host.height==height&&dark==previewDark' in host and
            'valreceipt=NativeSettingsRecordingReceipt.read(temporary,visual.items,geometry,IntArray(7))if(!ownsPreviewScene()||!previewRecordingSection.ownsPreviewRows(fields,receipt))returnnull' in host and
            host.count('!previewRecordingSection.ownsPreviewRows(fields,recordingReceipt)||recordingReceipt!=null&&!previewRecordingSection.ownsPreviewAutoStartDivider(recordingReceipt)))returnnull') == 2 and
            'skipTile=true,recording=recordingReceipt)' in host and
            'failure=closePreservingPrimaryFailure(failure){previewRecordingDuration?.close()}failure=closePreservingPrimaryFailure(failure){previewTileDuration?.close()}' in host and
            'valwasUpdating=updatingvalwasDrawingPreview=drawingPreviewvalpreviewUpdatingPass=updatingPassvarpreviewFailure:Throwable?=nullupdating=truedrawingPreview=true' in host and
            'varrestoreUpdating=falsetry{restoreUpdating=wasUpdating&&ownsPreviewScene()}finally{drawingPreview=wasDrawingPreviewif(updatingPass==previewUpdatingPass)updating=restoreUpdating}' in host,
            'disconnected Recording preview currency/root/retirement')
    require('check(recording==null||(section!=null&&recording.output===geometry&&recording.publication===items))' in face and
            'valinRecording=recording?.containsOffset(at)==truevaltarget=if(inRecording)checkNotNull(section).fieldPaneelselayer' in face and
            'valoriginX=if(inRecording)checkNotNull(recording).leftelse0valoriginY=if(inRecording)checkNotNull(recording).topelse0' in face and
            'check(!target.isAttachedToWindow)' in face and
            'calibration.bindRow(target,item,dark,geometry,at,preview=true,dialAllowed=true,originX=originX,originY=originY)' in face and
            'valleft=Math.subtractExact(geometry[at+1],originX)valtop=Math.subtractExact(geometry[at+2],originY)' in face and
            'target.addView(face,FrameLayout.LayoutParams(geometry[at+3]-geometry[at+1],geometry[at+4]-geometry[at+2]' in face,
            'disconnected Recording preview managed parent/origin')
    mount = wheel.partition('funmountRecordingPreview(')[2].partition('fundrawPreview(')[0]
    require('check(!layer.isAttachedToWindow)check(recording.output===geometry&&recording.publication===items)' in mount and
            'for(atinrecording.firstOffsetuntilrecording.endOffsetstep5)' in mount and
            'if(item.id!="quick.duration"||item.kind!="settings-duration")continue' in mount and
            'returnmountPreviewRow(layer,item,model,geometry,at,dark,direction,recording.left,recording.top)' in mount and
            'valface=NativeHomeDurationWheel(layer.context,settingsInput=true)' in mount and
            'face.bind(NativeHomeDurationModel(model.seconds.toDouble(),model.maximum.toDouble()){null},item.label,item.enabled,dark)' in mount and
            'released=truevarfailure=closePreservingPrimaryFailure(null){face.release()}failure=closePreservingPrimaryFailure(failure){if(face.parent===layer)layer.removeView(face)}' in mount and 'slots[' not in mount and
            'if((skipTile&&item.id=="tile.seconds")||recording?.containsOffset(at)==true)continue' in wheel,
            'disconnected Recording preview owned duration')
    require('!isAttachedToWindow&&ownsNativeHost(outer,nativePane,fieldPane,receipt?.nativeParent)&&(receipt==null||receipt.ownsNativeRows(fieldPane))' in section and
            'if(!ownsPreviewRows(outer,receipt))returnfalse' in section and
            'placeSection(receipt.left,receipt.top,receipt.right,receipt.bottom,noDividers,0,dark)if(!ownsPreviewRows(outer,receipt))returnfalseif(!preparePreviewAutoStartDivider(receipt))returnfalsepaintReceipt=receiptreturntrue' in section and
            'if(publication[output[offset]].kind=="edit"){if(view.parent!==fieldPane)returnfalse}' in receipt and
            'if(view.parent!==nativeParent||nativeParent.getChildAt(child)!==view)returnfalsechild++' in receipt and
            'returnnativeParent.childCount==child' in receipt,
            'disconnected Recording preview private planes/rows')
    check_recording_section_text_paint(inputs, root)
    check_recording_palette_sources(inputs, root)
    check_recording_composite_sources(inputs, root)



def check_recording_section_text_paint(inputs, root):
    def compact(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    def selected(base, name):
        path = base / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, 'missing or shadowed Recording paint ' + name)
        return compact(path)
    section = selected(kt, 'NativeSettingsRecordingSection')
    surface = selected(kt, 'NativeSettingsSectionSurface')
    face = selected(kt, 'NativeSettingsPreviewFaces')
    window = selected(app, 'NativeReverbWindow').partition('funmotionPreview(')[2].partition('privatefuncurrentPacket(')[0]
    material = compact(root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'ReverbMaterialBinding.java')
    ink = material.partition('privateintsectionInk(')[2].partition('publicstaticbooleanmatches(')[0]
    require('if((preferred>>>24)!=255)returnpreferred;SectionTextPaintowner=section;longpaint=owner.sample(endpoint,face,clip);' in ink and
            'if(retired||section!=owner||paint<0||(paint>>>40)!=0||((int)paint>>>24)!=255)returnpreferred;' in ink and
            'if(!cached||last!=owner||lastFill!=fill||lastAlpha!=alpha||lastInk!=preferred)' in ink and
            'intnext=(int)NativeSurfaceMaterial.pageInk(fill,alpha,preferred);if(retired||section!=owner||owner.sample(endpoint,face,clip)!=paint)returnpreferred;' in ink and
            'publicvoidretire(){retired=true;cached=false;last=null;section=null;}' in material and
            'publicbooleancurrent(){if(retired)returnfalse;if(section!=null)returnsection.current();' in material,
            'disconnected Recording paint cache/retirement/refusal')
    require('fill.shader!=null||fill.colorFilter!=null||fill.xfermode!=null||fill.style!=Paint.Style.FILL' in surface and
            'grainShader==null||grain.shader!==grainShader||grain.colorFilter!=null||grain.xfermode!=null||grain.style!=Paint.Style.FILL' in surface and
            'valcolor=fill.colorif(colorushr24!=255)return-1Lreturn(grain.alpha.toLong()shl32)or(color.toLong()and0xffffffffL)' in surface and
            'grain.shader=shadergrainShader=shader' in surface and
            'canvas.drawRoundRect(0f,0f,width.toFloat(),height.toFloat(),radius,radius,fill)' in surface and
            'canvas.drawRoundRect(0f,0f,width.toFloat(),height.toFloat(),radius,radius,grain)' in surface,
            'disconnected Recording paint actual draw paints')
    require('paintReceipt=nullpreviewInkOwner=nullpreviewTextSurface?.retire()previewTextSurface=null' in section and
            'if(paintReceipt!==receipt||!receipt.containsOffset(offset)||receipt.publication[receipt.output[offset]].kind!="compression-slider"||receipt.nativeRootAt(offset)!=null||!ownsPreviewRows(outer,receipt)||face.parent!==clip||clip.parent!==fieldPane)returnnull' in section and
            'paintReceipt===receipt&&!isAttachedToWindow&&ownsNativeHost(outer,nativePane,fieldPane,receipt.nativeParent)&&face.parent===clip&&clip.parent===fieldPane' in section and
            'if(candidateFace===face&&candidateClip===clip&&endpoint.parent===face&&current())appliedSectionTextPaint()else-1L' in section and
            'retirePreviewTextSurface()valouter=parentas?FrameLayout?:returnfalse' in section and
            'overridefunonAttachedToWindow(){stopPreviewAutoStartDivider()retirePreviewTextSurface()palette?.attached()super.onAttachedToWindow()}' in section,
            'disconnected Recording paint receipt/endpoint lifetime')
    require('if(compressionRecording!==recording)returnfalse' in face and
            'valsurface=section.previewTextSurface(recording,compressionOffset,face,clip)?:returnfalseface.bindTextSurface(surface)returnsurface.current()' in face and
            'if(inRecording){compressionRecording=recording;compressionOffset=at}' in face and
            'if(!ownsPreviewScene()||!section.placePreview(recordingReceipt,previewDark))returnnullif(!checkNotNull(settingsPreview).bindRecordingTextSurface(section,recordingReceipt)||!ownsPreviewScene())returnnull' in window and
            'finally{varfailure=previewFailurefailure=closePreservingPrimaryFailure(failure){previewRecordingSection?.stopPreviewAutoStartDivider()}failure=closePreservingPrimaryFailure(failure){previewRecordingSection?.retirePreviewTextSurface()}failure=closePreservingPrimaryFailure(failure){previewRecordingSection?.stopPalette()}failure=closePreservingPrimaryFailure(failure){previewSaved?.clear()}' in window,
            'disconnected Recording paint final bind/close ordering')

def check_duration_preview_retirement_sources(inputs, root):
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    names = ('NativeSettingsDurationSlots.kt', 'CloseableOwnership.kt', 'ClosePreservingPrimaryFailure.kt')
    code = {}
    for name in names:
        path = kt / name
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing/shadowed Duration preview retirement ' + name)
        code[name] = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    source = code[names[0]]
    require('varreleased=falsevalowned=java.io.Closeable{if(!released){released=true'
            'varfailure=closePreservingPrimaryFailure(null){face.release()}'
            'failure=closePreservingPrimaryFailure(failure){if(face.parent===layer)layer.removeView(face)}'
            'failure?.let{throwit}}}' in source,
            'disconnected Duration preview retirement once-owned mounted release')
    draw = source.partition('fundrawPreviewOutsideRecording(')[2].partition('privatefunretire(')[0]
    require('valface=live?:NativeHomeDurationWheel(context,settingsInput=true)'
            'withOwnedResource(face,release={if(live==null)it.release()}){' in draw and
            'if(live==null){face.layoutDirection=directionface.bind(' in draw and
            'face.layout(0,0,width,height)}valsave=canvas.save()vardrawFailure:Throwable?=nulltry{' in draw and
            'face.draw(canvas)}catch(failure:Throwable){drawFailure=failurethrowfailure}finally{'
            'valterminalFailure=closePreservingPrimaryFailure(drawFailure){canvas.restoreToCount(save)}'
            'if(drawFailure==null&&terminalFailure!=null)throwterminalFailure}' in draw,
            'disconnected Duration preview retirement borrowed wheel/draw failure')
    owned = code[names[1]]
    require('varprimaryFailure:Throwable?=nulltry{returnblock(owner)}catch(error:Throwable){primaryFailure=errorthrowerror}'
            'finally{valterminalFailure=closePreservingPrimaryFailure(primaryFailure){release(owner)}'
            'if(primaryFailure==null&&terminalFailure!=null)throwterminalFailure}' in owned,
            'disconnected Duration preview retirement genuine owned-resource helper')
    require('elseif(closeError!==primary){primary.addSuppressed(closeError)}' in code[names[2]],
            'disconnected Duration preview retirement primary identity')


def check_preview_leaf_retirement_sources(inputs, root):
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    names = ('NativeSettingsPreviewFaces.kt', 'NativeSettingsCalibrationSlots.kt', 'CompressionSliderFace.kt')
    code = {}
    for name in names:
        path = kt / name
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing/shadowed Preview leaf retirement ' + name)
        code[name] = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    preview = code[names[0]]
    require('if(closed)returnfalseif(compressionRecording==null)returntrue' in preview and
            'check(!closed){"ClosedSettingspreviewfaces"}compressionRecording=nullcompressionOffset=-1' in preview and
            'funclose(){if(closed)returnclosed=truevaloldCompression=compressionvaloldDial=dialcompression=nullcompressionRecording=nullcompressionOffset=-1dial=null'
            'varfailure=closePreservingPrimaryFailure(null){calibration.clear()}'
            'failure=closePreservingPrimaryFailure(failure){oldCompression?.close()}'
            'failure=closePreservingPrimaryFailure(failure){oldDial?.close()}failure?.let{throwit}}' in preview,
            'disconnected Preview leaf retirement terminal children/drain')
    calibration = code[names[1]]
    require('funclearDial(){valold=dial?:returndial=nullvalparent=old.parentas?FrameLayout'
            'valfailure=closePreservingPrimaryFailure(null){old.close()if(old.parent===parent)parent?.removeView(old)}failure?.let{throwit}}' in calibration and
            'funclear(){valoldDial=dialvaloldCurve=curvevaloldButton=buttondial=nullcurve=nullbutton=null'
            'valdialParent=oldDial?.parentas?FrameLayoutvalcurveParent=oldCurve?.parentas?FrameLayoutvalbuttonParent=oldButton?.parentas?FrameLayout'
            'varfailure=closePreservingPrimaryFailure(null){oldDial?.close()if(oldDial?.parent===dialParent)dialParent?.removeView(oldDial)}'
            'failure=closePreservingPrimaryFailure(failure){if(oldCurve?.parent===curveParent)curveParent?.removeView(oldCurve)}'
            'failure=closePreservingPrimaryFailure(failure){oldButton?.retire()if(oldButton?.parent===buttonParent)buttonParent?.removeView(oldButton)}'
            'failure?.let{throwit}}' in calibration,
            'disconnected Preview leaf retirement calibration exact children/parents')
    compression = code[names[2]]
    require('overridefunclose(){valoldSurface=textSurfacetextSurface=nullsurfaceClip=null'
            'varfailure=closePreservingPrimaryFailure(null){oldSurface?.retire()}'
            'failure=closePreservingPrimaryFailure(failure){importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS}'
            'failure=closePreservingPrimaryFailure(failure){leaf.close()}failure?.let{throwit}}' in compression,
            'disconnected Preview leaf retirement compression native leaf')


def check_preview_cleanup_sources(inputs, root):
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1] / 'NativeReverbWindow.kt'
    helper = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'ClosePreservingPrimaryFailure.kt'
    for path in (app, helper):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing/shadowed Preview cleanup ' + path.stem)
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    source = compact(app)
    host = source.partition('valtemporary=RendererBridge.openConfigured(this@NativeReverbWindow,content,layers,fields,activity.classLoader,reverbWindowBindings)')[2].partition('privatefuncurrentPacket(')[0]
    require('try{valpreviewTrim=if(route=="library")NativeLibraryTrimButtons(reverbTypography,null).also{ownedPreviewTrim=it}elsenull' in host and
            'valpreviewCatalog=NativeLibraryWindowHost().also{ownedPreviewCatalog=it}' in host,
            'disconnected Preview cleanup acquired-owner tracking')
    cleanup = host.partition('}catch(failure:Throwable){previewFailure=failurethrowfailure}finally{')[2]
    require(cleanup.startswith('varfailure=previewFailure') and
            cleanup.count('failure=closePreservingPrimaryFailure(failure){') == 14,
            'disconnected Preview cleanup primary/independent legs')
    legs = ('previewRecordingSection?.stopPreviewAutoStartDivider()',
            'previewRecordingSection?.retirePreviewTextSurface()', 'previewRecordingSection?.stopPalette()',
            'previewSaved?.clear()', 'ownedPreviewCatalog?.reset()',
            'fields.closeRecordingSummaryScene{RendererBridge.nativeClose(temporary)}',
            'varrestoreUpdating=falsetry{restoreUpdating=wasUpdating&&ownsPreviewScene()}finally{drawingPreview=wasDrawingPreviewif(updatingPass==previewUpdatingPass)updating=restoreUpdating}',
            'previewRecordingDuration?.close()', 'previewTileDuration?.close()', 'previewTiles?.clear()',
            'previewSelectors?.clear()', 'settingsPreview?.close()', 'ownedPreviewTrim?.clear()',
            'previewRecordingSection?.releasePreviewAutoStartDivider()')
    calls = ['failure=closePreservingPrimaryFailure(failure){' + leg + '}' for leg in legs]
    require(all(cleanup.count(call) == 1 for call in calls) and
            [cleanup.index(call) for call in calls] == sorted(cleanup.index(call) for call in calls) and
            host.count('RendererBridge.nativeClose(temporary)') == 1 and
            'valterminalFailure=failureif(previewFailure==null&&terminalFailure!=null)throwterminalFailure' in cleanup,
            'disconnected Preview cleanup exact one-shot ordered drain')
    implementation = compact(helper)
    require('varfailure=primaryFailuretry{close()}catch(closeError:Throwable){valprimary=failureif(primary==null){failure=closeError}elseif(closeError!==primary){primary.addSuppressed(closeError)}}returnfailure' in implementation,
            'disconnected Preview cleanup shared primary identity/suppression')


def check_recording_auto_start_foreground_sources(inputs, root):
    # Source-bound actual one-leaf preview only, not mixed row grouping or Android draw proof.
    base = root / SUPPLIER_ROOT
    java = base / 'java' / SUPPLIER[1:-1] / 'RecordingRowForeground.java'
    kt = base / 'kotlin' / SUPPLIER[1:-1]
    section = kt / 'NativeSettingsRecordingSection.kt'
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1] / 'NativeReverbWindow.kt'
    for path in (java, section, app):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing/shadowed Recording row foreground ' + path.stem)
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    draw = compact(java)
    require('finalclassRecordingRowForegroundextendsDrawableWrapper' in draw and
            'attempted=true;row.setForeground(this);if(stopped||row.getForeground()!=this)returnfalse;setDrawable(original);' in draw and
            'super.draw(canvas);if(current())canvas.drawLine(0f,.5f,row.getWidth(),.5f,paint);' in draw and
            'paint.setStrokeWidth(1f);paint.setStrokeCap(Paint.Cap.BUTT);' in draw and
            'voidstop(){stopped=true;}' in draw and
            'released=true;if(row.getForeground()!=this)return;setDrawable(null);if(row.getForeground()==this)row.setForeground(original);' in draw,
            'disconnected Recording row foreground ownership/draw/release')
    owner = compact(section)
    require('receipt.rowGroup(last)!=7||!receipt.rowDividerTop(last)' in owner and
            'receipt.rowEndOffset(last)!=at+5||receipt.rowEndOffset(last)!=receipt.endOffset' in owner and
            'item.id!="restart.auto"||item.kind!="toggle"' in owner and
            'valrow=receipt.nativeRootAt(at)as?CheckedTextView?:returnfalse' in owner and
            'autoStartDivider=dividerreturndivider.install()' in owner and
            'autoStartDivider?.color(appliedSectionBorderColor())' in owner and
            'dividerReceipt!==receipt||!ownsPreviewRows(outer,receipt)||!divider.current()' in owner and
            'row.left.toLong()==words[at+1].toLong()-receipt.left' in owner and
            'row.bottom.toLong()==words[at+4].toLong()-receipt.top' in owner and
            'privatevalnoDividers=IntArray(0)' in owner,
            'disconnected Recording row foreground exact single native composite')
    surface = compact(kt / 'NativeSettingsSectionSurface.kt')
    require('border.color=edgedivider.color=edgeif(fillChanged)onSectionFillChanged()if(edgeChanged)onSectionBorderChanged()' in surface and
            'protectedfunappliedSectionBorderColor():Int=border.color' in surface,
            'disconnected Recording row foreground applied palette')
    window = compact(app)
    require(window.count('!previewRecordingSection.ownsPreviewAutoStartDivider(recordingReceipt)') == 2 and
            window.index('layers.layout(0,0,width,height)') < window.index('!previewRecordingSection.ownsPreviewAutoStartDivider(recordingReceipt)') and
            'failure=closePreservingPrimaryFailure(failure){previewRecordingSection?.stopPreviewAutoStartDivider()}failure=closePreservingPrimaryFailure(failure){previewRecordingSection?.retirePreviewTextSurface()}' in window and
            'failure=closePreservingPrimaryFailure(failure){previewRecordingSection?.releasePreviewAutoStartDivider()}valterminalFailure=failureif(previewFailure==null&&terminalFailure!=null)throwterminalFailure' in window,
            'disconnected Recording row foreground preview boundaries/cleanup')


def check_recording_warning_port_sources(root):
    rust = root / RENDERER_SRC / 'appearance.rs'
    check_port_lookup(rust.read_text(), 'typography', 'bindRecordingWarning')
    keep = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
    require('public void bindRecordingWarning(android.widget.TextView, boolean, boolean);' in keep,
            'missing Recording warning managed keep')


def check_recording_warning_sources(inputs, root):
    # Ownership/source discriminator only; not Android measurement/AX/pixel evidence.
    check_recording_warning_port_sources(root)
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    java = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1] / 'NativeSettingsScreen.kt'
    require({p for p in inputs if p.stem == app.stem} == {app}, 'missing/shadowed Recording warning publisher')
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    publisher = compact(app)
    require('valvalue=o.snapshot' in publisher and
            'publishCompression(this,o,ready)if(flac&&value.sampleFormat!=PcmSampleFormat.PCM_16){text("flac.warning",activity.getString(R.string.flac_pcm_required))}valconfig=decodeSilenceGate(value.silenceGate)' in publisher,
            'disconnected Recording warning producer')
    win = compact(root / RENDERER_SRC / 'window.rs')
    require('"text"ifSome(index)==warning_index=>Content::Frame{children:warning_children.as_ref()' in win and
            'letContent::Frame{children:[caption_node]}=&node.contentelse{' in win and
            'style_control_role(env,&caption,self.typography.as_obj(),self.switch_binding.as_obj(),theme,"settings-recording-warning"' in win and
            'env.call_method(&child,jni_str!("setImportantForAccessibility"),jni_sig!("(I)V"),&[2.into()])?;' in win and
            'row:env.new_global_ref(&child)?,view:env.new_global_ref(&caption)?' in win,
            'disconnected Recording warning physical wrapper/paragraph')
    require('natural_warning=Some((index,witness.cap,w,h));' in win and
            'ifnatural_warning.is_some(){prior_warning.as_ref().ok_or(WindowError::Invalid("Lostwarningwitness"))?.check(env,self,metrics)?;}' in win and
            '!env.is_same_object(&row,self.row.as_obj())?||!env.is_same_object(&row_parent,&parent)?||!env.is_same_object(&child,self.view.as_obj())?||!env.is_same_object(&child_parent,&row)?' in win,
            'disconnected Recording warning measurement identity')
    fit = compact(root / RENDERER_SRC / 'settings.rs')
    require('width.checked_sub(side.checked_mul(2).ok_or_else(bad)?).ok_or_else(bad)?.max(0)' in fit and
            'letleft=ifscene.rtl{width.checked_sub(side).and_then(|v|v.checked_sub(w)).ok_or_else(bad)?}else{side};' in fit and
            'letend=old.top.checked_add(child.bottom).and_then(|v|v.checked_add(scene.dp(8.))).ok_or_else(bad)?;' in fit and
            'for(_,row)in&scene.placements[at+1..]{row.top.checked_add(delta).ok_or_else(bad)?;row.bottom.checked_add(delta).ok_or_else(bad)?;}scene.placements[at].1.bottom=end;' in fit,
            'disconnected Recording warning measured padded fit')
    typo = compact(java / 'TextViewTypography.java')
    require('publicvoidbindRecordingWarning(TextViewview,booleanrtl,booleandark){bind(view,BODY_SMALL,null,rtl?View.TEXT_DIRECTION_RTL:View.TEXT_DIRECTION_LTR);view.setTextColor(org.smallthingz.ui.NativeSurfaceMaterial.INSTANCE.defaultError(dark));}' in typo and
            'booleanrecording=token==RECORDING_TITLE||paragraphDirection!=0;' in typo,
            'disconnected Recording warning text role/error ink')


def check_recording_composite_sources(inputs, root):
    # Source ownership only. The Java policy test separately executes actual row decisions.
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    receipt = kt / 'NativeSettingsRecordingReceipt.kt'
    require({p for p in inputs if p.stem == receipt.stem} == {receipt}, 'missing/shadowed Recording composite receipt')
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    code = compact(receipt)
    require('valrows=IntArray(17)' in code and
            'valitem=publication.getOrNull(output[at])?:returnnullstep=ReverbRecordingSectionSpan.rowStep(step,item.id,item.kind)if(step<0)returnnull' in code and
            'valnextGroup=ReverbRecordingSectionSpan.rowGroup(step)if(nextGroup!=group){if(rowCount==8)returnnullrows[rowCount*2]=atrows[rowCount*2+1]=nextGrouprowCount++group=nextGroup}' in code and
            'if(!ReverbRecordingSectionSpan.rowsComplete(step))returnnullrows[rowCount*2]=endvalroots=RendererBridge.recordingSectionRoots(handle,output)?:returnnull' in code and
            'first,scratch[5],scratch[6],nativeParent,roots,rows,rowCount)' in code and
            'ReverbRecordingSectionSpan.rowDividerTop(rowGroup(row),row>0)' in code,
            'disconnected Recording composite exact publication/order/boundaries')
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1] / 'NativeSettingsScreen.kt'
    form = kt / 'NativeFormEntries.kt'
    expansion = kt / 'NativeCompressionExpansion.kt'
    for path in (app, form, expansion):
        require({p for p in inputs if p.stem == path.stem} == {path}, 'missing/shadowed Recording composite producer ' + path.stem)
    publisher = compact(app)
    body = publisher.partition('text("audio.title",')[2].partition('text("tiles.title",')[0]
    anchors = ('choices(this,"channels",', 'choices(this,"sample",', 'choices(this,"rate",',
               'choices(this,"source",', 'choices(this,"route",', 'toggle("flac",',
               'publishCompression(this,o,ready)', 'toggle("silence",', 'toggle("quick.save",', 'toggle("restart.auto",')
    require(all(body.count(x) == 1 for x in anchors) and
            [body.index(x) for x in anchors] == sorted(body.index(x) for x in anchors) and
            'valconfig=decodeSilenceGate(value.silenceGate)' in body,
            'disconnected Recording composite publisher order')
    require(            'NativeItem("choice.$id",label,current?.let(display).orEmpty(),kind="settings-dropdown"' in publisher and
            'if(items.size<2)return' in publisher,
            'disconnected Recording composite choice producer')
    require('models.item(id,label,value,if(heading)"heading"else"text")' in compact(form) and
            'models.item(id,label,value,"toggle",enabled,checked)' in compact(form) and
            'models.item(id,label,value,"edit",enabled,validationError=validationError)' in compact(form) and
            'returnrows.withItems(page,rows.items(page).toMutableList().apply{add(index+1,item)})' in compact(expansion),
            'disconnected Recording composite effective kinds/retained expansion')
    # Composite metadata is not permission to install a per-leaf or section-parent divider.
    section = compact(kt / 'NativeSettingsRecordingSection.kt')
    require('privatevalnoDividers=IntArray(0)' in section and
            'placeSection(receipt.left,receipt.top,receipt.right,receipt.bottom,noDividers,0,dark)' in section,
            'Recording composite mapping cannot grant guessed physical dividers')
    check_recording_warning_sources(inputs, root)
    check_recording_auto_start_foreground_sources(inputs, root)
    check_preview_cleanup_sources(inputs, root)
    check_preview_leaf_retirement_sources(inputs, root)
    check_duration_preview_retirement_sources(inputs, root)


def check_recording_palette_sources(inputs, root):
    # Matched conditional source contract, not a frame, compiler or runtime receipt.
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    driver = kt / 'NativeSettingsRecordingPalette.kt'
    require({p for p in inputs if p.stem == driver.stem} == {driver}, 'missing or shadowed Recording palette driver')
    require(declared_package(driver.read_text()) == SUPPLIER[1:-1].replace('/', '.'), 'wrong Recording palette package')
    palette = code(driver)
    section = code(kt / 'NativeSettingsRecordingSection.kt')
    surface = code(kt / 'NativeSettingsSectionSurface.kt')
    ink = code(kt / 'CompressionSliderFace.kt')
    native = code(root / RENDERER_SRC / 'window.rs')
    exports = code(root / RENDERER_SRC / 'lib.rs')
    bridge = (root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1] / 'RendererBridge.java').read_text()
    check_supplier_source(bridge, RENDERER)
    check_rust_signatures((root / RENDERER_SRC / 'lib.rs').read_text(), RENDERER, CURRENT_METHODS)
    require('privatevalsampled=IntArray(2)' in palette and
            'privatevalowns:Admission,privatevalpublish:Publish,' in palette and
            'funinterfaceAdmission{funcurrent(receipt:NativeSettingsRecordingReceipt):Boolean}' in palette and
            'funinterfacePublish{funcolors(fill:Int,border:Int)}' in palette and
            'privatevalscale=ColorAnimationScale.Reader(section.context)' in palette and
            'valshown=!preview&&section.isAttachedToWindow&&section.isShown' in palette and
            'valnumericScale=if(!preview&&attempted&&operation!=2&&(operation==0||shown)&&(newTarget||running||needsSync))scale.read()else0f' in palette and
            'if(!running||closed||preview){stopFrame();return}' in palette and
            'if(frame!==this||closed)returnposted=falsesample(1,now,newTarget=false)' in palette and
            'frame=nullif(old?.posted==true)' in palette,
            'disconnected Recording palette sole driver/scale/preview')
    require('!closed&&sequence==call&&receipt===captured&&owns.current(captured)' in palette and
            'attempted=truevalresult=RendererBridge.recordingSectionPalette(handle,section,captured.output,operation,now,numericScale,shown,targetFill,targetBorder,sampled)if(!current(call,captured))returnfalse' in palette and
            'if(sequence==call&&receipt===captured&&!closed){receipt=nullrunning=falseneedsSync=true' in palette and
            'publish.colors(fill,border)if(!current(call,captured))returnfalseschedule()returncurrent(call,captured)' in palette and
            'sample(2,0L,newTarget=false)' in palette and
            'if(preview)close()' in palette,
            'disconnected Recording palette attempt/retirement')
    require('palette:Option<native_ui::color_transition::ViewColorTransition<2>>' in native and
            'palette_serial:u64' in native and
            'serial.is_some_and(|s|s!=host.palette_serial)' in native and
            '!Rc::ptr_eq(&receipt.page,&self.page)||!env.is_same_object(output,receipt.output.as_obj())?' in native and
            'host.palette_serial.checked_add(1)' in native and
            'palette.retarget(next,now,scale,visible)' in native and
            'palette.frame(now,scale,visible)' in native and 'palette.detach()' in native and
            'output.len(env)?!=2' in exports and
            'output.set_region(env,0,&colors)?;letcurrent=lookup(handle)?;if!Rc::ptr_eq(&current,&owner)' in exports and
            'window.recording_palette_current(env,&shell,&scene,Some(serial))?' in exports,
            'disconnected Recording palette original Window/primitive/post-write receipt')
    require('paletteReceipt===receipt&&ownsNativeHost(outer,nativePane,fieldPane,receipt.nativeParent)' in section and
            'check(checkNotNull(palette).bind(current,' in section and
            'NativeSurfaceMaterial.DIVIDER),preview=true)' in section and
            'palette=NativeSettingsRecordingPalette(this,handle,::ownsPalette,::applySectionPalette)' in section and
            'paletteReceipt=nullpalette?.close()' in section and
            'if(previewTextSurface?.current()==true)previewInkOwner?.invalidateSurfaceInk()' in section and
            'funinvalidateSurfaceInk(){faster.invalidate()smaller.invalidate()}' in ink and
            'fill.color=fieldborder.color=edgedivider.color=edgeif(fillChanged)onSectionFillChanged()' in surface,
            'disconnected Recording palette physical tuple/owned ink')


def check_settings_duration_sources(inputs, root, *, java=False):
    android = root / SUPPLIER_ROOT
    pkg = SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    main = root / 'app/src/main/java' / APP[1:-1]
    kt = android / 'kotlin' / pkg
    def selected(path, *edges):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.kt', '.java')} == {path},
                f'missing or shadowed Settings duration input: {path.name}')
        raw = path.read_text()
        require(declared_package(raw) == (pkg.replace('/', '.') if android in path.parents else APP[1:-1].replace('/', '.')),
                f'wrong Settings duration package: {path.name}')
        code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', raw))
        for edge in edges:
            require(edge in code, f'disconnected Settings duration {path.name}: {edge}')
        return code
    state = android / 'java' / pkg / 'NotificationDurationInteractionState.java'
    if java:
        selected(state, 'publicfinalclassNotificationDurationInteractionState{',
                 'publicbooleangetPending(){returnfirst!=null;}', 'publicObjectbegin(){returnfirst=newToken(first);}',
                 'publicvoidend(Objectowner){if(owner==null)thrownewNullPointerException(', 'if(token==owner){',
                 'if(previous==null)first=token.next;elseprevious.next=token.next;token.next=null;return;')
        return
    require(not any(p.stem == state.stem and p != state for p in inputs), 'shadowed Settings duration state')
    require(not any(p.name in ('NotificationSaveSettings.kt', 'NativeNotificationDurationWheel.kt', 'SettingsNotificationSaveView.kt',
                               'NotificationDurationOracleNames.kt') for p in inputs),
            'obsolete alternate Settings duration input')
    selected(kt / 'AndroidNotificationSaveSettings.kt', 'internaldataclassNotificationDurationCommit(',
             'valnextToken=interactionState.begin()cancelInteraction()interactionToken=nextToken',
             'owner==ownerRevision&&interactionRevision==revision', 'valaccepted=apply(value.coerceIn(1,maximum))?:returnnull',
             'completedToken?.let(interactionState::end)', 'cancelledToken?.let(interactionState::end)')
    selected(kt / 'NativeSettingsDurationWheel.kt', 'classNativeSettingsDurationWheel(context:Context):NativeHomeDurationWheel(context,settingsInput=true)',
             'NotificationDurationBinding(model.interaction)', 'duration.update(model.seconds,model.maximum,enabled,model.revision)',
             'duration.beginInteraction(model.readOwner())', 'duration.finishInteraction(if(hasInput())model.readOwner()elsenull,model.change)',
             'duration.commitInput(seconds,model.readOwner(),model.change)', 'returncommit(model.step(seconds,model.maximum,forward))',
             'super.bind(visual,caption,enabledForInput,dark)', 'KeyEvent.KEYCODE_DPAD_RIGHT->returnstep(true)',
             'AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD->step(false)', 'binding?.release()', 'super.release()')
    selected(kt / 'NativeSettingsDurationSlots.kt', 'interfaceSettingsDurationItem:PhysicalActionItem{valsettingsDuration:NativeSettingsDurationModel?}',
             'funretain(items:List<SettingsDurationItem>)', 'funbind(layer:FrameLayout,item:SettingsDurationItem,',
             'valmodel=item.settingsDuration?:returnnullif(slots[item.id]?.wheel?.parent?.let{it!==layer}==true)retire(item.id)valslot=slots.getOrPut(item.id){Slot(NativeSettingsDurationWheel(layer.context).apply{tag=item.id},model,dark)',
             'check(slot.model.interaction===model.interaction)', 'wheel.bind(model,item.label,interactive&&item.enabled&&width>0&&height>0,dark)',
             'live?:NativeHomeDurationWheel(context,settingsInput=true)', 'withOwnedResource(face,release={if(live==null)it.release()})',
             'originX:Int=0,originY:Int=0){bindRow(layer,item,geometry,at,interactive,dark,originX,originY)}',
             'valleft=Math.subtractExact(geometry[at+1],originX)valtop=Math.subtractExact(geometry[at+2],originY)',
             'returnif(slots[item.id]===slot&&slot.model===model&&wheel.parent===layer)wheelelsenull')
    selected(app / 'NativeReverbWindow.kt', 'importapp.smallthingz.nativecomponents.reverb.NativeSettingsDurationSlots',
             'valsettingsDurationSlots=NativeSettingsDurationSlots()',
              'valpreviousSettingsInputs=if(route=="settings"&&!editorsReady){',
             'if(route=="settings")settingsDurationSlots.retain(page.items)else{settingsDurationSlots.clear()',
             'if(route=="settings"&&item.kind=="settings-duration"){valinteractive=',
             'settingsDurationSlots.bind(section.fieldPane,item,geometry,offset,interactive,dark,tileOriginX,tileOriginY)',
             'elsesettingsDurationSlots.bind(checkNotNull(fieldsHost),item,geometry,offset,',
             'settingsDurationSlots.drawPreviewOutsideRecording(canvas,previewContext,visual.items,geometry,dark,layers.layoutDirection,skipTile=true,recording=recordingReceipt)')
    screen = selected(app / 'NativeSettingsScreen.kt', 'valreadOwner={if(!ready)nullelseo.notificationEditRevision()?.takeIf{active&&!closed&&host.isCurrentRoute&&owner===o&&',
             'NativeSettingsDurationModel(o.notificationDurationInteraction,value.quickSaveSeconds,max,o.state.editRevision,readOwner,',
             'o.notificationSecondsChanged(seconds)forgetEditor("quick.duration")readOwner()?.let{NotificationDurationCommit(o.snapshot.quickSaveSeconds,it)}',
             'valreadOwner={if(!ready)nullelseinline.wheelOwner(maximum)?.takeIf{active&&!closed&&host.isCurrentRoute&&t.inline===inline',
             'NativeSettingsDurationModel(inline.durationInteraction,inline.target.seconds,maximum,inline.target.wheelOwner(inline.renderedRevision),readOwner,',
             'if(readOwner()==null)nullelseinline.changeSeconds(seconds,maximum)',
             'interactionChanged=o::childInteractionChanged)', 'interactionChanged=inline::interactionChanged,step=PlayerTime::quickTileStepSeconds)')
    require(screen.count('settingsDuration=model))') == 2, 'disconnected Settings duration model publication')
    selected(main / 'NativeSettingsOwner.kt', 'importapp.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState',
             'valnotificationDurationInteraction=NotificationDurationInteractionState()',
             'if(!acceptsInput()||quickTileEditorState.editorOpen||notificationDurationInteraction.pending)returnnull')
    selected(main / 'NativeQuickSettingsTilesOwner.kt', 'importapp.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState',
             'valdurationInteraction=NotificationDurationInteractionState()', 'valsaveEnabledget()=enabled&&!durationInteraction.pending&&capacityReady',
             'valresult=NotificationDurationCommit(target.seconds,target.wheelOwner(revision))',
             'funsave(){if(durationInteraction.pending)return')
    selected(app / 'NativeScreen.kt', 'overridevalsettingsDuration:NativeSettingsDurationModel?=null')
    require(re.search(r'data class NativeItem\([^)]*\)\s*:[^\n]*\bSettingsDurationItem\b', (app / 'NativeScreen.kt').read_text()), 'missing Settings duration item port')


def check_duration_sources(inputs, root):
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java' / APP[1:-1]
    names = ('NativeHomeDurationWheel.kt', 'NativeHomeDurationModel.kt')
    require({p for p in inputs if p.name in names} == {supplier / n for n in names},
            'missing or shadowed supplier duration wheel/model')
    require({app / n for n in ('NativeHomeScreen.kt', 'NativeReverbWindow.kt')} <= inputs,
            'missing selected duration bounds or adapter')
    require(not any(p.stem == 'NativeHomeDurationBounds' for p in inputs), 'obsolete selected app duration bounds')
    home_path = app / 'NativeHomeScreen.kt'
    require({p for p in inputs if p.stem == 'NativeHomeScreen'} == {home_path}, 'shadowed Home duration producer')
    home = home_path.read_text()
    home = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', home)
    use = re.search(r'^import app\.smallthingz\.nativecomponents\.reverb\.HomeRangeMath\.DurationBounds(?: as (\w+))?[ \t]*$', home, re.M)
    body = re.search(r'^        fun durationBounds\(\).*?^        \}', home, re.M | re.S)
    require(use and body and ('return' + (use[1] or 'DurationBounds') +
            '(available,first.toFloat(),last.toFloat(),editingEnd,durationCap)') in re.sub(r'\s+', '', body[0]),
            'missing Home durationBounds constructor')
    restore = app / 'RememberedExportRange.kt'
    require({p for p in inputs if p.stem == restore.stem} == {restore}, 'missing or shadowed remembered range producer')
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', restore.read_text()))
    require('valinitial=restoreRememberedRangeExport(duration.toFloat(),' in re.sub(r'\s+', '', home) and
            'importapp.smallthingz.nativecomponents.reverb.HomeRangeMath' in code and
            'returnRestoredRangeExport(0f,available)}valrestored=HomeRangeMath.restoreRememberedRange('
            'available,remembered.selectionLengthMillis,remembered.endOffsetMillis)'
            'returnRestoredRangeExport(Float.fromBits((restoredushr32).toInt()),Float.fromBits(restored.toInt()))' in code,
            'disconnected remembered range restore')


def check_duration_java(inputs, root):
    owner = root / SUPPLIER_ROOT / 'java' / (HOME_RANGE[1:-1] + '.java')
    require({p for p in inputs if p.stem in ('HomeRangeMath', 'NativeHomeDurationBounds')} == {owner},
            'missing or shadowed selected HomeRangeMath.java or obsolete app bounds')
    source = owner.read_text()
    check_supplier_source(source, HOME_RANGE)
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    leaf = code.partition('publicstaticfinalclassDurationBounds{')[2]
    ctor = leaf.partition('publicDurationBounds(doubleavailable,floatstart,floatend,booleaneditingEnd,doublecap){')[2].partition('}')[0]
    resize = leaf.partition('publicDoubleresizedEndpoint(doublerequest){')[2].partition('}')[0]
    require('seconds=snapshotLength(available,start,end);maximum=durationMaximum(available,start,end,editingEnd,cap);' in ctor and
            'HomeRangeMath.resizedEndpoint(available,start,end,editingEnd,maximum,request)' in resize,
            'missing duration bounds constructor/resize edges')
    platform = root / SUPPLIER_ROOT
    core = (platform / 'reverb-android.cmake').read_text().partition('add_library(reverb_file_move SHARED')[2].partition(')')[0]
    unit = (platform / 'cpp/home_range_math.cpp').read_text()
    unit = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', unit))
    require('"${reverb_app_platform}/cpp/home_range_math.cpp"' in core and
            'extern"C"JNIEXPORTjlongJNICALLJava_app_smallthingz_nativecomponents_reverb_HomeRangeMath_restoreRememberedRange('
            'JNIEnv*,jclass,jfloatavailable,jlongselectionMillis,jlongoffsetMillis){'
            'constautopair=range::restoreRememberedRange(available,selectionMillis,offsetMillis);' in unit and
            'std::memcpy(&first,&pair.first,sizeof(first));std::memcpy(&last,&pair.last,sizeof(last));'
            'returnstatic_cast<jlong>((static_cast<std::uint64_t>(first)<<32)|last);' in unit,
            'disconnected remembered range core provider')



def check_fine_seek_sources(inputs, root, window):
    base = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    puck, model, gesture, cleanup = (base / (name + '.kt') for name in
        ('NativeFineSeekPuck', 'NativeFineSeekModel', 'NativeFineSeekGesture', 'ClosePreservingPrimaryFailure'))
    mount, home, position = (base / (name + '.kt') for name in ('NativeWindowFineSeek', 'NativeHomeFineSeek', 'NativeFineSeekPosition'))
    screen, preview, library = (window.with_name(name + '.kt') for name in ('NativeHomeScreen', 'NativeHomeRangePreview', 'NativeLibraryRange'))
    for path in (puck, model, gesture, cleanup, mount, home, position, window, screen, preview, library):
        require({p for p in inputs if p.stem == path.stem and p.suffix in ('.java', '.kt')} == {path},
                f'missing or shadowed selected {path.name}')

    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', path.read_text()))

    for path in (puck, model, gesture, cleanup, mount, home, position):
        require(declared_package(path.read_text()) == 'app.smallthingz.nativecomponents.reverb',
                f'wrong fine seek supplier package {path.name}')
    leaf, factory = code(puck), code(mount)
    require('dataclassNativeFineSeekModel(' in code(model) and 'NativeFineSeekGesture?' in code(model) and
            'interfaceNativeFineSeekGesture{' in code(gesture) and 'inlinefunclosePreservingPrimaryFailure(' in code(cleanup),
            'missing fine seek model/gesture/cleanup')
    host, owner, player, detail = map(code, (window, screen, preview, library))
    require('importapp.smallthingz.nativecomponents.reverb.NativeWindowFineSeek' in host and
            'fineSeek=NativeWindowFineSeek(R.string.player_play,R.string.player_pause)' in host and
            'valenabled=item.enabled&&sheet==null&&!anchoredMenu.active&&model.enabled' in host and
            'fineSeek.bind(checkNotNull(fieldsHost),item.id,item.label,if(enabled==model.enabled)modelelsemodel.copy(enabled=enabled),'
            'dark,geometry,offset,gestureHeight)' in host and
            'fineSeek.preview(item.id,item.fineSeek)' in host and 'if(!puckPlaced)fineSeek.clear()' in host and
            'if(view?.tag!=id||current?.interactionKey!=model.interactionKey)clear()' in factory and
            'valpuck=view?:NativeFineSeekPuck(layer.context,playId,pauseId).also{view=itit.tag=idlayer.addView(it)}' in factory and
            'puck.verticalGestureHeightPx=logicalHeightpuck.contentDescription=label' in factory and
            'puck.bind(if(!visible&&model.enabled)model.copy(enabled=false)elsemodel,dark)' in factory and
            'model!=null&&it.tag==id&&current?.interactionKey==model.interactionKey' in factory and
            'try{puck.close()}finally{(puck.parentas?ViewGroup)?.removeView(puck)}' in factory,
            'missing mounted fine seek binding or play/pause resources')
    controller = code(home)
    require('importapp.smallthingz.nativecomponents.reverb.NativeHomeFineSeek' in owner and
            'valpreview=NativeHomeRangePreview(d.snapshot,content::bindPlayback,' in owner and
            'd.fine=NativeHomeFineSeek(d.snapshot.durationSeconds,preview,' in owner and
            'ready={content.fineInputReady&&validRange(d)}' in owner and 'endpoints=d::pinnedEndpoints' in owner and
            'pauseCurrent={RecordingPlayback.pauseCurrent()}' in owner and
            re.search(r'classNativeHomeRangePreview\([^{}]*?\):[^{}]*NativeHomeFineSeek\.Preview[^{}]*\{', player) and 'if(shuttleOwned)player.updateShuttle(position,rate,start,end)' in player and
            'privatevalpreview:Preview' in controller and 'if(gesture.current())pauseCurrent()' in controller and
            'preview.startShuttle(if(gesture.endTarget)endelsestart,rate,start,end)' in controller and
            'valadmittedAtDown=admits(key)return{admittedAtDown&&admits(key)}' in controller,
            'disconnected Home fine seek preview or admission')
    require('privatevalprecision=NativeFineSeekPosition()' in controller and
            'returnprecision.advance(if(endTarget)endelsestart,deltaSeconds,minimum,maximum)' in controller and
            'importapp.smallthingz.nativecomponents.reverb.NativeFineSeekPosition' in detail and
            'privatevalposition=NativeFineSeekPosition()' in detail and
            'if(fineSeek!==this||key!==fineSeekKey||!acceptsFineInput()||!admitted())returnfalse' in detail and
            'if(authority!=null)returnRecordingPlayback.isScrubCurrent(row,authority)' in detail and
            'returnposition.advance(seconds,deltaSeconds,minimum,maximum)' in detail and
            'valprojected=position.project(seconds,pendingSeconds,minimum,maximum)' in detail and
            'valaccepted=apply(requested)?:returnfalse' in code(position), 'disconnected fine seek precision owner')
    require('openclassNativeFineSeekPuck(' in leaf and '):View(context),AutoCloseable{' in leaf and
            'funbind(model:NativeFineSeekModel,dark:Boolean){if(closed)returnif(handle==0L){'
            'ReverbNativeLibraries.loadRenderer()handle=NativeFineSeekRust.create()}' in leaf and
            leaf.count('ReverbNativeLibraries.loadRenderer()') == leaf.count('NativeFineSeekRust.create()') == 1 and
            'context.getString(if(model.playing)pauseLabelIdelseplayLabelId)' in leaf and
            'NativeFineSeekRust.step(handle,op,width,height,' in leaf and
            'if(retired!=0L)NativeFineSeekRust.close(retired)' in leaf,
            'missing lazy physical fine seek handle or label binding')


def check_anchored_menu_sources(inputs, root, *, java=False):
    platform = root / SUPPLIER_ROOT
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'wrong selected anchored-menu input: {path.name}')
        return code(path)
    if java:
        panel = selected(platform / 'panel/java' / (SUPPLIER[1:] + 'NativeAnchoredMenuPanel.java'))
        bridge = selected(platform / 'java' / (SUPPLIER[1:] + 'DialogFeedbackJni.java'))
        mount = code(root / RENDERER_SRC / 'anchored_menu.rs').partition('fnJava_app_smallthingz_nativecomponents_reverb_DialogFeedbackJni_mountAction')[2]
        backend = code(root / 'native-ui/crates/native-ui/src/android/semantics.rs')
        require('publicstaticnativeButtonmountAction(LinearLayoutcolumn,Stringlabel,booleanenabled,View.OnClickListenerlistener);' in bridge and
                'letscene=ui!{button(IRect::new(0,0,1,1),None,&label,action,enabled)};' in mount and
                'letbutton=AndroidTarget::new(env,&slot).with_actions(|id|(id==action).then_some(&listener)).render(&scene)?;' in mount and
                'env.call_method(&column,jni_str!("addView")' in mount and 'Ok(button)' in mount and
                'Content::Button{label,action,enabled,..}=>listeners.with_listener(env,action,slot,|env,listener|{' in backend and
                'else{button.set_on_click_listener(env,listener)?;}Ok(button)' in backend and
                'voidaddAction(Buttonbutton,Stringid,booleanselected){actions.add(button);button.setTag(id);' in panel and
                'for(Buttonrow:actions){row.setOnClickListener(null);row.setEnabled(false);row.setClickable(false);}' in panel,
                'disconnected anchored-menu native button or listener')
        return
    kt = platform / 'kotlin' / SUPPLIER[1:-1]
    popup, coord, port = (selected(kt / (n + '.kt')) for n in ('NativeAnchoredMenu', 'NativeWindowAnchoredMenu', 'PhysicalActionItem'))
    screen, lib, incidents, win = (selected(app / (n + '.kt')) for n in
                                   ('NativeScreen', 'NativeLibraryScreen', 'NativeIncidentsScreen', 'NativeReverbWindow'))
    activity = selected(root / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt')
    require('interfacePhysicalActionItem{' in port and re.search(r'dataclassNativeItem\(.*?\):[\w,]*PhysicalActionItem', screen) and
            'valanchoredMenu:NativeAnchoredMenuModel<NativeItem>?' in screen and
            'valoptions=mutableListOf<NativeItem>()' in lib and 'options+=action' in lib and
            'anchoredMenu=NativeAnchoredMenuModel(id,options,dismiss)' in lib and 'sheet=modal,anchoredMenu=menu' in lib and
            'publishedMenu=menuRow?.let{NativeAnchoredMenuModel("row.${it.key}",listOf(NativeItem("context.copy"' in incidents and
            'dismissId="context.dismiss")' in incidents and 'returnpage.copy(anchoredMenu=publishedMenu,incidentSelecting=pageSelecting)' in incidents and
            'NativeWindowAnchoredMenu<NativeItem>(activity,::menuRouteLive,::ownsMenuRow,onAction)' in win and
            'valselectingIncidents=route=="incidents"&&page.incidentSelecting' in win and
            'incidentSelecting=selectingIncidentsvalmenu=page.anchoredMenu.takeIf{!showingAbout&&page.sheet==null&&!selectingIncidents}valmenuChanged=anchoredMenu.publish(route,menu)' in win and
            'if(selectingIncidents&&incidentModeChanged&&!menuChanged)anchoredMenu.close()' in win and
            'anchoredMenu.bind(dark)' in win and 'if(!updating)anchoredMenu.remember(route,view,id,origin)' in win and
            'if(route=="library")returnview.parent===fieldsHost&&actionFocus.owns(view,route,id)' in win and
            'privatefunincidentOccurrenceMenuAllowed()=!incidentSelecting&&admitsIncidentOccurrenceMenu()' in win and
            'admitsIncidentOccurrenceMenu={(owners["incidents"]as?NativeIncidentsScreen)?.admitsOccurrenceMenu==true}' in activity and
            'get()=active&&host.isCurrentRoute&&!selecting' in incidents and
            'if(route!="incidents"||view.parent!==frame||!incidentOccurrenceMenuAllowed())returnfalse' in win and 'frame.getChildAt(frame.childCount-items.size+index)===view' in win and
            'if(lostSize)anchoredMenu.retireAnchor()elseanchoredMenu.close()' in win and
            'funconsumeAnchoredMenuAction(id:String):Boolean=anchoredMenu.consume(id)' in win and
            'if(!renderer.consumeAnchoredMenuAction(id))returnfalsepresented=nullowner().action(id,value)' in activity,
            'disconnected anchored-menu publication or caller authority')
    require('classNativeWindowAnchoredMenu<I:PhysicalActionItem>' in coord and
            'if(!active&&live(route)&&view.isAttachedToWindow&&view.isEnabled&&ownsRow(view,id))' in coord and
            'current=Publication(route,model,anchor)' in coord and 'current===p&&!p.finished&&live(p.route)' in coord and
            'popup.show(a.view,a.origin,p.model,dark,{admitted(p)}){id->' in coord and
            'if(!admitted(p)||permit!=null)return' in coord and 'p.model.actions.firstOrNull{it.id==id&&it.enabled}' in coord and
            'permit=idtry{if(dispatch(id,action?.value.orEmpty())&&permit==null)p.finished=true}finally{permit=null}' in coord and
            'if(permit!=id)returnfalsepermit=nullreturntrue' in coord and 'publication.anchor=nullmenu?.close()dismissAfterLayout(publication)' in coord,
            'disconnected anchored-menu admission, consumption or retirement')
    require('classNativeAnchoredMenuModel<outI:PhysicalActionItem>' in popup and 'valactions:List<I>' in popup and
            'model.copy(actions=model.actions.toList()),admitted,dispatch)' in popup and
            'valsurface=NativeAnchoredMenuPanel(anchor.context){finish(model.dismissId)}' in popup and
            'valbutton=DialogFeedbackJni.mountAction(surface.column,item.label,item.enabled,View.OnClickListener{row->' in popup and
            'row.isEnabled&&row.isAttachedToWindow&&row.isShown&&surface.hasWindowFocus()&&current===this&&anchorVisible())finish(item.id)' in popup and
            'surface.addAction(button,item.id,item.checked)keys.bind(button,model.anchorId,item.id)' in popup and
            'if(current!==this)returnvaldeliver=id!=null&&admitted()close()if(deliver)dispatch(requireNotNull(id))' in popup and
            'keys.clear()surface.retire()window.dismiss()' in popup, 'disconnected anchored-menu physical dispatch')


def check_panel_motion_sources(inputs, root):
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    main = root / 'app/src/main/java/app/smallthingz/reverb'
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def source(path, pkg):
        matches = {p for p in inputs if p.name == path.name and
                   (path.name != 'NativeScreen.kt' or declared_package(p.read_text()) == pkg)}
        require(matches == {path}, f'wrong selected panel motion input: {path.name}')
        text = path.read_text()
        require(declared_package(text) == pkg, f'wrong panel motion package: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', text))
    pkg = 'app.smallthingz.nativecomponents.reverb'
    motion, drag, policy = (source(kt / (n + '.kt'), pkg) for n in ('NativeScreenMotion', 'NativePanelDrag', 'MainPanelPolicy'))
    activity, models = (source(p, 'app.smallthingz.reverb') for p in (main / 'MainActivity.kt', app / 'NativeScreen.kt'))
    require('import'+pkg+'.NativeScreenMotion' in activity and
            'root=motion.contentinsetHost.addView(motion,' in activity and
            'motion.admitsHomeOrigin=::canRevealHomePanel' in activity and
            'motion.admitsHome={_,_->canRevealHomePanel()}' in activity and
            'if(canRevealHomePanel())changeRoute{routes.navigate(route)}' in activity and
            'admitsNativeHomePull(routes.current,presented)' in activity and
            'route=="home"&&page!=null&&page.sheet==null&&page.items.any{it.id=="nav:settings"&&it.enabled}&&'
            'page.items.any{it.id=="nav:library"&&it.enabled}&&page.items.none{it.id=="draft.cancel"||it.kind=="edit"}' in models,
            'disconnected panel motion admission')
    insets = source(kt / 'NativeWindowInsetsFrame.kt', pkg)
    draw = motion.partition('overridefundispatchDraw(canvas:Canvas){')[2].partition('privatefuncancelHomePull(')[0]
    require('insetHost=NativeWindowInsetsFrame(this)' in activity and
            'valbars=WindowInsetsCompat.Type.systemBars()orWindowInsetsCompat.Type.displayCutout()' in insets and
            'valsafe=insets.getInsets(barsorWindowInsetsCompat.Type.ime())setPadding(safe.left,safe.top,safe.right,safe.bottom)' in insets and
            'libraryScrimRgb=if(Build.VERSION.SDK_INTin31..33)context.getColor(android.R.color.system_neutral2_1000)and0x00ffffffelse0' in motion and
            'libraryScrimTop=(58f*resources.displayMetrics.density).roundToInt()' in motion and
            'if(route=="library")resolveLibraryScrim()panel=route' in motion and
            'super.onAttachedToWindow()if(panel=="library")resolveLibraryScrim()' in motion and
            'super.onConfigurationChanged(newConfig)if(panel=="library"){resolveLibraryScrim()invalidate()}' in motion,
            'disconnected panel motion scrim inputs')
    require(not any(edge in draw for edge in ('resolveLibraryScrim(', 'getColor(', 'resources.', 'getResources(')) and
            '"library"->{draw(true)if(pose>0f&&libraryScrimTop<height){valalpha=(82f*pose.coerceAtMost(1f)).roundToInt()'
            'if(alpha!=0){valsave=canvas.save()canvas.clipRect(0,libraryScrimTop,width,height)'
            'canvas.drawColor((alphashl24)orlibraryScrimRgb)canvas.restoreToCount(save)}}'
            'draw(false,dy=height*(1f-pose))libraryGlyph.draw(canvas,pose,!entering&&!committed)}' in draw,
            'disconnected panel motion stationary scrim')
    dispatch = motion.partition('overridefundispatchTouchEvent(event:MotionEvent):Boolean')[2]
    moves, _, tail = dispatch.partition('MotionEvent.ACTION_UP->{')
    up = tail.partition('if(ownsStream)returntrue')[0]
    require('moveHomePull(event.getY(index),event)' in moves and 'if(!drag.move(y,if(moving)poseelse0f))return' in motion and
            'drag.move(' not in up and 'elseif(drag.claimed&&drag.route!=null){pose=drag.progressvaltarget=drag.finish()if(target!=null)navigate(target)' in up,
            'disconnected panel motion terminal sample')
    require('NativePanelDrag(ViewConfiguration.get(context).scaledTouchSlop.toFloat())' in motion and
            'valtarget=drag.finish()if(target!=null)navigate(target)' in motion and
            'info.contentDescription=context.getString(backLabelId)' in motion and
            'progress=panelRevealProgress(progress*height+sign*delta,height)' in drag and
            'route.takeIf{claimed&&shouldCommitPanelReveal(progress)}' in drag and
            'progress.coerceIn(0f,1f)>=PANEL_COMMIT_PROGRESS' in policy, 'disconnected panel motion drag')


def check_library_glyph(inputs, root, *, java=False):
    def code(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'wrong selected Library glyph input: {path.name}')
        return code(path)
    platform = root / SUPPLIER_ROOT
    kt = platform / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    if java:
        package = platform / 'java' / SUPPLIER[1:-1]
        buttons = selected(package / 'ButtonPresentation.java')
        require('Objectmounted=button.getTag(iconTag);' in buttons and
                'return(home?b.role==INCIDENTS||b.role==INCIDENTS_ALERT:b.role==BACK)?b:null;' in buttons,
                'disconnected Library glyph mounted art')
        bridge = package / 'LibraryToolbarMotion.java'
        selected(bridge)
        check_supplier_source(bridge.read_text(), LIBRARY_TOOLBAR)
        return
    glyph, path = (selected(kt / n) for n in ('NativeLibraryToolbarGlyph.kt', 'NativeBackIncidentPath.kt'))
    motion = selected(kt / 'NativeScreenMotion.kt')
    window, factory = (selected(app / n) for n in ('NativeReverbWindow.kt', 'ReverbWindowBootstrap.kt'))
    activity = selected(root / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt')
    require('reverbButtonPresentation:ButtonPresentationget()=WindowResources.buttons' in factory and 'valbuttons=ButtonPresentation(reverbTypography,' in factory and
            re.search(r'motion=NativeScreenMotion\(this,R.drawable.reverb_icon_arrow_back,R.drawable.reverb_icon_warning,R.string.back,?\)\{reverbButtonPresentation\}', activity) and
            'NativeLibraryToolbarGlyph(context,arrowBackId,warningId,buttons)' in motion and
            'firstOrNull()?.prepareLibraryGlyphPreview(route,layers)}returnandroid.graphics.Picture().apply{' in window and
            'libraryGlyph.separate(root,route=="home",detached=true)' in motion and
            'libraryGlyph.separate(content,opening)elselibraryGlyph.clear()source=recordContent()' in motion and
            'if(!original&&destinationPresented){if(route=="library")libraryGlyph.separate(content,homeLayer)super.dispatchDraw(canvas)}' in motion and
            'draw(false,dy=height*(1f-pose))libraryGlyph.draw(canvas,pose,!entering&&!committed)' in motion and
            'libraryGlyph.releaseArt()terminalBack=null' in motion, 'disconnected Library glyph mount or snapshot')
    require('pathbylazy{NativeBackIncidentPath(context,arrowBackId,warningId)}' in glyph and
            'valid=if(homePage)"nav:incidents"else"nav:back"valbutton=root.findViewWithTag<View>(id)as?Button' in glyph and
            'valart=button?.let{buttons().motionArt(it,homePage)}valdrawable=art?.drawable' in glyph and
            'if(!detached&&heldArt!==drawable)releaseArt()' in glyph and
            'if(homePage)home=faceelseback=faceif(!detached&&heldArt!==drawable){heldArt=drawableheldAlpha=drawable.alpha}' in glyph and
            'if(drawable.alpha!=0)drawable.alpha=0' in glyph and 'funreleaseArt(){heldArt?.alpha=heldAlphaheldArt=null}' in glyph and
            'progress=closeMotion.sample(pose,preview,terminal)' in glyph and
            'path.draw(canvas,anchor.bounds,amount,ColorUtils.blendARGB(from,to,amount),anchor.rtl)' in glyph,
            'disconnected Library glyph art or release')
    require('targetPath=vectorPath(warningId)' in path and 'targetContours=sampleContours(targetPath)' in path and
            all(f'alignedSource(vectorPath(arrowBackId),target,mirrored={flag})' in path for flag in ('false','true')) and
            'back=requireNotNull(context.getDrawable(arrowBackId)).mutate()' in path and
            'incident=requireNotNull(context.getDrawable(warningId)).mutate()' in path and
            'valendpoint=if(progress<=0f)backelseincident' in path and 'endpoint.draw(canvas)return' in path and
            'valfrom=if(rtl)mirroredSourceelsesourcepath.rewind()appendContour(from,target,progress)' in path and
            'for(indexin1untiltargetContours.size)appendContour(null,targetContours[index],progress)' in path and
            'valmeasure=PathMeasure(path,true)' in path and 'measure.getPosTan(measure.length*index/POINTS,point,null)' in path and
            'valoriginal=sampleContours(path).first()LibraryToolbarMotion.alignContour128(original,target,mirrored)returnoriginal' in path,
            'disconnected Library glyph endpoints, samples or aligned output')
    unit = 'cpp/library_toolbar_motion.cpp'
    cpp = code(platform / unit)
    entry = cpp.partition('Java_app_smallthingz_nativecomponents_reverb_LibraryToolbarMotion_alignContour128(')[2]
    require('contourPoints=128;' in cpp and 'area+=xy[a]*xy[b+1]-xy[b]*xy[a+1];' in cpp and
            'env->GetFloatArrayRegion(sampled,0,contourCoords,src)' in entry and
            'env->GetFloatArrayRegion(target,0,contourCoords,dst)' in entry and 'src[i]=24.f-src[i]' in entry and
            'direction=contourArea(src)*contourArea(dst)<0.f?-1:1;' in entry and
            'for(intoffset=0;offset<contourPoints;++offset)' in entry and
            '(offset+direction*i+contourPoints)&(contourPoints-1)' in entry and
            'constfloatdx=src[a]-dst[2*i],dy=src[a+1]-dst[2*i+1];cost+=dx*dx+dy*dy;}if(cost<bestCost){bestCost=cost;best=offset;}' in entry and
            '(best+direction*i+contourPoints)&(contourPoints-1)' in entry and
            'aligned[2*i]=src[a];aligned[2*i+1]=src[a+1];}env->SetFloatArrayRegion(sampled,0,contourCoords,aligned)' in entry, 'disconnected Library glyph alignment or tie order')
    token = '"${reverb_app_platform}/' + unit + '"'
    cmake = re.sub(r'#[^\n]*', '', (platform / 'reverb-android.cmake').read_text())
    target = re.search(r'add_library\(reverb_file_move\s+SHARED\s+([^()]*)\)', cmake)
    opts = re.findall(r'set_source_files_properties\(([^()]*)\s+PROPERTIES\s+COMPILE_OPTIONS\s+"([^"]+)"\)', cmake)
    require(target and token in target[1].split() and any(token in files.split() and
            {'-fno-fast-math','-fno-associative-math','-ffp-contract=off'} <= set(flags.split(';')) for files, flags in opts),
            'missing strict Library glyph core source')


def check_library_detail_back_sources(inputs, root):
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def selected(path):
        require({p for p in inputs if p.stem == path.stem} == {path}, f'wrong selected detail Back source: {path.name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    clock, visuals = (selected(supplier / n) for n in ('NativeLibraryDetailBack.kt', 'NativeLibraryDetailBackVisuals.kt'))
    screen, window = (selected(app / n) for n in ('NativeLibraryScreen.kt', 'NativeReverbWindow.kt'))
    activity = selected(root / 'app/src/main/java/app/smallthingz/reverb/MainActivity.kt')
    for name in ('Selection', 'Detail'):
        field = 'library' + name + 'Back'
        route = 'BackTarget.LIBRARY_' + name.upper() + '->'
        require(field + '=NativeLibraryDetailBack(library::current' + name + 'Back,renderer::library' + name +
                'BackFrame,library::commit' + name + 'Back,library::cancel' + name + 'Back' in activity and
                field + '?.start(backEvent)==true' in activity and route + field + '?.progress(backEvent)' in activity and
                route + field + '?.cancel()' in activity and route + '{' + field + '?.pressed(tracked=true);return}' in activity,
                'disconnected detail Back activity controller: ' + name)
    require('admitsHardwareBack=library::hasAttachedDetailForBack,isCurrent=library::isCurrentDetailBack' in activity and
            'overridevalview:Viewget()=detail.view' in screen and 'overridevaltrimming:Booleanget()=detail.trimming' in screen and
            'current.detail===detail&&current.rowKey==row.key)returncurrent' in screen and
            'returnNativeLibraryDetailBackTarget(row.key,detail).also{detailBackTarget=it}' in screen and
            'detailBackTarget===target&&currentDetailBack()===target' in screen and
            'if(!isCurrentDetailBack(target))returndetailBackTarget=nullcancelOpening()' in screen and
            'if(target.detail.trimming&&target.detail.view.isAttachedToWindow){timeDrafts.clear()target.detail.leaveTrim()changed()}elsecollapse()' in screen,
            'disconnected detail Back owner or trim admission')
    require('NativeLibraryDetailBackVisuals<NativeLibraryDetailBackTarget>(::detailBackMount)' in window and
            'detailBackVisuals.frame(target,active,progress,edge)' in window and
            'if(detail.key!=target.rowKey||detail.mode!=LibraryDetailMode.PLAYBACK)returnnull' in window and
            'if(target.view.parent!==fields||target.view.tag!=id||!target.view.isAttachedToWindow||fields.findViewWithTag<View>(id)!==target.view)returnnull' in window and
            'valslot=model.itemRows[id]?:returnnullif(model.slots.getOrNull(slot)?.id!=target.rowKey+".open")returnnull' in window and
            'NativeLibraryDetailBackVisuals.Mount(fields,controls,groups,model.itemRows,slot)' in window and
            'selectionToolbar.beforeLayout()detailBackVisuals.beforeLayout()' in window and
            'selectionToolbar.rebind(contentHost)bindReadouts(readoutItems,readoutIndex)detailBackVisuals.afterLayout()' in window,
            'disconnected detail Back mounted planes or layout')
    capture = visuals.partition('privatefuncapture(')[2].partition('privatefunapply(')[0]
    require(re.search(r'for\(partincollected\)\{if\(!part.body\)continueif\(!(?P<found>\w+)&&part.view===target.view\)'
                      r'(?P=found)=true[^{}]*\}if\(!(?P=found)\)return[^{}]*parts=collected.filter\{', capture),
            'disconnected detail Back capture identity before publication')
    require('if(!active){if(owner===target)clear()return}' in visuals and
            'valmounted=mount(target)' in visuals and 'if(parts.isEmpty())capture(target,mounted)apply(target)' in visuals and
            'id!=target.rowKey+".name"&&mounted.itemRows[id]==mounted.slot' in visuals and
            'collect(mounted.controls)collect(mounted.fields)collect(mounted.groups,decoration=true)' in visuals and
            'valtrimmed=target.trimming' in visuals and 'if(trimmed){if(!part.body)continue' in visuals and
            'elseif(part.body){' in visuals and 'part.clipHeight((bottom-removed-top)/scale-localTop)' in visuals and
            'view.clipBounds=clip' in visuals and 'parts.forEach{it.reset()}parts=emptyList()' in visuals and
            'owner?.let{frame(it,true,progress,edge)}' in visuals, 'disconnected detail Back capture, trim or restoration')
    require('if(!isCurrent(token))clear()' in clock and 'animate(0f,160L){clear()}' in clock and
            'if(owner===token)finish(commitCurrent=isCurrent(token))' in clock and
            'stopClock()valold=ownerowner=null' in clock and
            'try{if(commitCurrent)commit(old)elsecancelOwner(old)}finally{frame(old,false,0f,BackEventCompat.EDGE_NONE)}' in clock and
            'valtoken=ownerpublish(end)if(owner===token)complete()' in clock, 'disconnected detail Back cancel or terminal delivery')


def check_library_toolbar_sources(inputs, root):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    def selected(base, name):
        path = base / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'wrong selected Library toolbar input: {name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    pinned, selection, viewport, port = (selected(supplier, s) for s in
        ('NativeLibraryPinnedToolbar', 'NativeLibrarySelectionToolbar', 'NativeCatalogScrollView', 'PhysicalActionItem'))
    window, screen, model = (selected(app, s) for s in ('NativeReverbWindow', 'NativeLibraryScreen', 'NativeScreen'))
    panel = selected(supplier, 'NativeLibraryPanelViewport')
    require('interfacePhysicalActionItem{' in port and re.search(r'dataclassNativeItem\(.*?\):[\w,]*PhysicalActionItem', model) and
            'classNativeLibrarySelectionBackTarget(overridevalnormalToolbar:List<NativeItem>)'
            ':LibrarySelectionToolbarTarget<NativeItem>' in screen and
            'returnselectionBack?:NativeLibrarySelectionBackTarget(normalToolbar()).also{selectionBack=it}' in screen and
            ':NativeCatalogScrollView(context)' in panel and 'valisThumbDraggingget()=pointer!=' in viewport,
            'disconnected Library toolbar item, target or viewport')
    for name, owner, receiver, items, controls in (
            ('libraryHeader', 'NativeLibraryPinnedToolbar', 'scene', 'header', 'controls'),
            ('selectionToolbar', 'NativeLibrarySelectionToolbar', 'window', 'toolbar', 'content')):
        ctor, close, _ = window.partition('privateval' + name + '=' + owner + '<NativeItem>(')[2].partition('close=RendererBridge::nativeClose')
        require(close and 'open={' + controls + ',backdrop,fields->RendererBridge.openConfigured(this@NativeReverbWindow,' +
                controls + ',backdrop,fields,activity.classLoader,reverbWindowBindings)}' in ctor and
                'RendererBridge.presentWithCapture(' + receiver + ',encodePage("library",NativePage("",' + items + ')),width,height,' in ctor and
                'settingsGeometry.tileGutterDp,0,null)' in ctor and
                ('drawingPreview' not in ctor if name == 'libraryHeader' else
                 'valprevious=drawingPreviewdrawingPreview=truetry{RendererBridge.presentWithCapture' in ctor and
                 '}finally{drawingPreview=previous}' in ctor) and ctor.count('RendererBridge.openConfigured') == 1,
                'disconnected Library toolbar live or preview renderer')
    require('if(route=="library"&&NativeLibraryPinnedToolbar.hasHeader(items)){libraryHeader.bind(host,viewportasNativeCatalogScrollView,items,width)}elselibraryHeader.clear()' in window and
            'if(scroll===this)libraryHeader.scrollChanged()' in window and 'libraryHeader.suppress(controlsSuppressed||' in window and
            'classNativeLibraryPinnedToolbar<I:PhysicalActionItem>' in pinned and
            'handle=open(controls,face,fields)' in pinned and 'host.addView(face,host.indexOfChild(viewport)+1,' in pinned and
            'present(handle,items.subList(0,3),width,bandHeight)' in pinned and 'body.clipBounds=clip' in pinned and
            'try{bar.dispatchTouchEvent(cancel)}finally{cancel.recycle()}bar.cancelPendingInputEvents()' in pinned and
            'it.removeOnLayoutChangeListener(bodyLayout)it.clipBounds=null' in pinned and 'try{close(handle)}finally{' in pinned,
            'disconnected Library toolbar pinned mount, clip or cancel')
    require('selectionToolbar.frame(target,active,progress,edge,contentHost.takeIf{eligible})' in window and
            'selectionToolbar.beforeLayout()' in window and 'selectionToolbar.rebind(contentHost)' in window and
            'libraryHeader.clear()selectionToolbar.clear()' in window and 'classNativeLibrarySelectionToolbar<I:PhysicalActionItem>' in selection and
            'if(target===caller)clear()return' in selection and 'handle=open(content,it,fields)' in selection and
            'present(handle,owner.normalToolbar,width,height)' in selection and 'setOnClickListener(null)isClickable=false' in selection and
            'plane=decorationsdecorations.overlay.add(paint)' in selection and 'layer?.paint(canvas)' in selection and
            'target=nullplane?.overlay?.remove(paint)plane=nullif(handle!=0L)close(handle)' in selection,
            'disconnected Library toolbar predictive rebind, overlay or retirement')


def check_physical_compression(inputs, root):
    supplier = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    def selected(base, name):
        path = base / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'wrong selected {name}.kt')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    leaf, slot, port, face = (selected(supplier, n) for n in ('NativeCompressionSlider', 'NativeSettingsCompressionSlot',
                                                              'CompressionActionItem', 'CompressionSliderFace'))
    preview = selected(supplier, 'NativeSettingsPreviewFaces')
    window, screen, factory = (selected(app, n) for n in ('NativeReverbWindow',
            'NativeScreen', 'NativeOnboardingScreen'))
    slots, pager = (selected(supplier, n) for n in ('NativeOnboardingBodySlots', 'NativeOnboardingPagerHost'))
    ids = 'R.string.compression_faster,R.string.compression_smaller'
    require('interfaceCompressionActionItem:PhysicalActionItem{valeditorRestoreKey:String?' in port and
            re.search(r'dataclassNativeItem\(.*?\):[\w,]*CompressionActionItem', screen) and
            'overridevaleditorRestoreKey:String?' in screen and
            'bindFace(item.id,item.editorRestoreKey,item.label,level?:0,level!=null,item.enabled,dark,dispatch)' in leaf and
            ':CompressionSliderFace(context,fasterId,smallerId,typography,' in leaf and
            'if(kind=="compression-slider")NativeCompressionSlider(context,fasterId,smallerId,typography)elsenull' in leaf and
            'child?.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))' in leaf,
            'disconnected compression projection or clip')
    require('NativeSettingsCompressionSlot(' + ids + ',reverbTypography,::dispatch' in window and
            'NativeCompressionBandMeasure(' + ids + ',reverbTypography)' in window and
            'compressionSlot.place(checkNotNull(savedFields),item,geometry,offset,dark,' in window and
            'compressionMeasure.height(viewport.context,placedItems,width,host.layoutDirection,dark)' in window and
            'compressionMeasure.height(previewContext,visual.items,width,layers.layoutDirection,dark)' in window and
            'compressionMeasure.height(context,page.items,width,host.layoutDirection,dark)' in window and
            'valwrapper=clip?:NativeCompressionClip(layer.context)' in slot and
            'valface=slider?:NativeCompressionSlider(layer.context,fasterId,smallerId,typography)' in slot and
            'if(action===this&&slider===face)dispatch(item.id,value)' in slot and 'face.bind(item,dark,callback)' in slot and
            'valprobe=NativeCompressionSlider(context,fasterId,smallerId,typography)' in slot and 'probe.bind(item,dark,null)' in slot and
            'probe.measure(View.MeasureSpec.makeMeasureSpec(groupWidth,View.MeasureSpec.EXACTLY),' in slot and
            'height=probe.measuredHeight}finally{probe.close()}' in slot, 'disconnected compression Settings mount or measurement')
    require('settingsPreview?.placeRecording(visual.items,geometry,dark,' in window and
            '"compression-slider"->NativeCompressionClip(target.context).apply{' in preview and
            'NativeCompressionSlider(target.context,fasterId,smallerId,' in preview and 'slider.bind(item,dark,null)addView(slider,' in preview and
            'target.context,fasterId,smallerId,typography,' in preview and
            'clearanceDialResources,' + ids + ',reverbTypography,' in window and
            'NativeOnboardingBodySlots(fields,createSlot,::ownsSlotInput,action)' in pager and
            'slots.bindInput(dark,model?.clearanceSession,' in pager and 'slots.place(rows.items(page),geometry,' in pager and
            'if(kind=="settings-clearance")nativeOnboardingClearanceSlot(context,clearanceDialResources)'
            'elsenativeOnboardingCalibrationSlot<NativeItem>(context,kind,ReverbCalibrationFaceIds.curve,ReverbCalibrationFaceIds.press,)'
            '?:nativeOnboardingCompressionSlot(context,kind,' + ids + ',reverbTypography)' in factory and
            'valslot=createSlot(layer.context,item.kind)?:continue' in slots and 'entry.slot.bind(item,dark,if(token==null)null' in slots and
            'entry.mountedIn(layer)&&ownsInput())action(item.id,value)' in slots, 'disconnected compression preview or onboarding')
    require('leaf.bind(id,revision,label,level,valid,enabled,dark,dispatch)' in face and
            'ReverbNativeLibraries.loadRenderer()NativeCompressionSliderRust.create()' in face and
            'if(input(BEGIN_DRAG)==-2)' in face and 'NativeCompressionSliderRust.input(handle,op,value)' in face and
            'if(!NativeCompressionSliderRust.draw(handle,face.geometry))return' in face and
            'face.draw(canvas,displayedColors[2],displayedColors[0],displayedColors[1],displayedColors[3])' in face and
            'if(projectionPending||projectedDensity!=resources.displayMetrics.density)project()' in face and
            not any(word in face for word in ('Bitmap', 'ByteBuffer', 'copyPixelsFromBuffer')),
            'disconnected compression physical input or draw')
    require('typography.bindRole(this,TextViewTypography.BODY_SMALL)' in face and
            'typography.bindRole(faster,TextViewTypography.BODY_SMALL)' in face and
            'typography.bindRole(smaller,TextViewTypography.BODY_SMALL)' in face and
            'breakStrategy=Layout.BREAK_STRATEGY_SIMPLE' in face and
            'hyphenationFrequency=Layout.HYPHENATION_FREQUENCY_NONE' in face and
            'setLineSpacing(0f,1f)' in face and
            'if(layoutDirection==LAYOUT_DIRECTION_RTL)TEXT_DIRECTION_RTLelseTEXT_DIRECTION_LTR' in face and
            'faster.textDirection=direction' in face and 'smaller.textDirection=direction' in face and
            'setLineHeight' not in face and 'COMPLEX_UNIT_SP' not in face,
            'disconnected compression endpoint typography')

    require('MeasureSpec.makeMeasureSpec(max(dp(44),dp(16)),MeasureSpec.EXACTLY)' in face and
            'valrowHeight=max(dp(48),leaf.measuredHeight)' in face and
            'valbodyTop=top+((rowHeight-leaf.measuredHeight)/2f).roundToInt()' in face and
            'valy=top+rowHeightleaf.layout(start,bodyTop,start+leaf.measuredWidth,bodyTop+leaf.measuredHeight)' in face and
            'funexpand(){bounds.left-=extra;bounds.right+=extra}' in face and
            'info.getBoundsInScreen(bounds)expand()info.setBoundsInScreen(bounds)' in face,
            'disconnected compression physical body or clipped semantics')
    require('if(super.dispatchTouchEvent(event))returntrue' in face and
            'event.x+scrollX<nearVisible.left||event.x+scrollX>=nearVisible.right' in face and
            'event.y+scrollY<nearVisible.top||event.y+scrollY>=nearVisible.bottom' in face and
            'if(accepted&&nearEpoch==epoch&&leaf.gestureActive)nearRoute=true' in face and
            'if(event.actionMasked==MotionEvent.ACTION_UP||event.actionMasked==MotionEvent.ACTION_CANCEL)stopNearRoute()returndeliverNear(event,false)' in face and
            'valaccepted=event.x.isFinite()&&event.y.isFinite()&&onFilterTouchEventForSecurity(event)&&dispatchNear(event,admit)' in face and
            'if(!accepted&&nearEpoch==epoch)leaf.cancelGesture()' in face and
            'if(nearEpoch==epoch)try{leaf.cancelGesture()}catch(cleanup:Throwable){if(cleanup!==failure)failure.addSuppressed(cleanup)}throwfailure' in face and
            'event.offsetLocation(dx,dy)try{returnif(admit)leaf.dispatchAdmittedNearDown(event)elseleaf.dispatchTouchEvent(event)}finally{event.offsetLocation(-dx,-dy)}' in face,
            'disconnected compression near-hit owner or delivery')
    require('if(authorizedNearDown!=null||!acceptsNearDown(event))returnfalseauthorizedNearDown=eventnearDownConsumed=false' in face and
            'finally{authorizedNearDown=null;nearDownConsumed=false}' in face and
            'valexpanded=authorizedNearDown===event&&!nearDownConsumednearDownConsumed=truecancelGesture()' in face and
            'if((!direct&&!(expanded&&acceptsNearDown(event)))||input(PRESS,event.x)==-2)returnfalse' in face and
            'event.getToolType(0)!=MotionEvent.TOOL_TYPE_FINGER||isMouse(event,0)' in face and
            'if(!x.isFinite()||!y.isFinite())returnfalse' in face and
            'if(x>=0f&&x<width&&y>=0f&&y<height)returnfalse' in face and
            '(48f*density-height)/2f' in face and
            'pointer=MotionEvent.INVALID_POINTER_IDvalheldParent=interceptionParentinterceptionParent=null' in face and
            'attempt{cancelled()}attempt{input(CANCEL)}attempt{project()}attempt{heldParent?.requestDisallowInterceptTouchEvent(false)}' in face,
            'disconnected compression exact near-DOWN admission')


def check_compression_android_painter(inputs, root):
    base = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1]
    painter = base / 'CompressionSliderCanvas.java'
    bridge = base / 'NativeCompressionSliderRust.java'
    for path in (painter, bridge):
        require({p for p in inputs if p.name == path.name} == {path},
                f'missing or shadowed compression Android source {path.name}')
    def compact(path):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    paint, api = compact(painter), compact(bridge)
    require('publicstaticnativebooleandraw(longhandle,float[]geometry);' in api and
            'finalfloat[]geometry=newfloat[57];' in paint and
            'newPaint(Paint.ANTI_ALIAS_FLAG|Paint.DITHER_FLAG|Paint.FILTER_BITMAP_FLAG)' in paint and
            'canvas.translate(geometry[55],geometry[56]);' in paint and
            'track(canvas,5,inactive);circle(canvas,19,active,activeTick);first=1;' in paint and
            'if((mask&2)!=0)track(canvas,11,active);' in paint and
            'circle(canvas,at,active,activeTick);' in paint and
            'finally{restore(canvas,saved,primary);}paint.setColor(thumb);canvas.drawRoundRect(' in paint and
            'path.addRoundRect(geometry[at],geometry[at+1],geometry[at+2],geometry[at+3],radii,Path.Direction.CCW);' in paint and
            not any(word in paint for word in ('Bitmap', 'ByteBuffer', 'drawBitmap')),
            'disconnected compression Android paint packet')
    rust = compact(root / RENDERER_SRC / 'compression_slider.rs')
    require('constPAINT_WORDS:usize=57;' in rust and
            'output:JFloatArray' in rust and 'ifoutput.len(env)?!=PAINT_WORDS{returnOk(false);}' in rust and
            'all.get(&id).and_then(Control::paint_words)' in rust and 'letSome(words)=wordselse{returnOk(false)};output.set_region(env,0,&words)?;Ok(true)' in rust and
            'words[55]=track_x;words[56]=track_y;' in rust and
            not any(word in rust for word in ('Surface', 'new_raster', 'scene.draw', 'get_direct_buffer')),
            'disconnected compression native geometry packet')
    check_compression_color_motion(inputs, root)


def check_compression_color_motion(inputs, root):
    check_compression_text_surface(inputs, root)
    base = root / SUPPLIER_ROOT / 'java' / SUPPLIER[1:-1]
    scale = base / 'ColorAnimationScale.java'
    bridge = base / 'NativeCompressionSliderRust.java'
    for p in (scale, bridge):
        require({x for x in inputs if x.name == p.name} == {p}, 'missing or shadowed compression color source')
    def compact(p):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    api, policy = compact(bridge), compact(scale)
    face = compact(root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1] / 'CompressionSliderFace.kt')
    rust_path = root / RENDERER_SRC / 'compression_slider.rs'
    rust = compact(rust_path)
    check_rust_signatures(rust_path.read_text(), MIGRATED[COMPRESSION_SLIDER], CURRENT_EXPORTS[MIGRATED[COMPRESSION_SLIDER]])
    require('publicstaticnativeintcolors(longhandle,intoperation,longnow,floatscale,floatinkScale,booleanvisible,intactive,intinactive,intthumb,inttick,intink,int[]output);' in api and
            'colors:Option<Colors>' in rust and 'body:ViewColorTransition<4>,ink:ViewColorTransition<1>' in rust and
            'letnext=[active,inactive,thumb,tick].map(|argb|Color(argbasu32));' in rust and
            'control.colors=Some(Colors{body:ViewColorTransition::new(next),ink:ViewColorTransition::new(next_ink)});' in rust and
            'colors.body.retarget(next,now,scale,visible);colors.ink.retarget(next_ink,now,ink_scale,visible);' in rust and
            'colors.body.frame(now,scale,visible);colors.ink.frame(now,ink_scale,visible);' in rust and
            'colors.body.detach();colors.ink.detach();' in rust and
            'colors.ink.displayed()[0].0asi32' in rust and
            'i32::from(colors.body.running())|(i32::from(colors.ink.running())<<1)' in rust and
            'ifoutput.len(env)?!=5||!(0..=2).contains(&op){returnOk(-1);}' in rust and
            'letSome((words,running))=packetelse{returnOk(-1);};output.set_region(env,0,&words)?;Ok(running)' in rust,
            'disconnected compression color native owner')
    require('valchanged=level!=value||isEnabled!=interactive' in face and
            'resolvePaint(dark,enabled)mutedInk=NativeSurfaceMaterial.color(context,dark,NativeSurfaceMaterial.MUTED_INK)' in face and
            'if(newTarget)colorScale.retryOnNewTarget()if(newInk)inkScale.retryOnNewTarget()' in face and
            'runningColors=resultpublishEndpointInk.accept(displayedColors[4])' in face and
            'endpointInkPublished=falsefaster.setTextColor(ink)smaller.setTextColor(ink)endpointInk=inkendpointInkPublished=true' in face and
            'if(!colorsInitialized||needsColorSync||newTarget||newInk||colorsRunning)sampleColors(0,System.nanoTime(),newTarget,newInk)' in face and
            'if(!closed&&!closing&&colorsRunning)sampleColors(1,now)' in face and
            'valreadScale=colorsAttempted&&operation!=2&&(operation==0||shown)' in face and
            'valscale=if(readScale&&(runningColorsand1!=0||newBody||needsColorSync))colorScale.read()else0f' in face and
            'vallabelScale=if(readScale&&(runningColorsand2!=0||newInk||needsColorSync))inkScale.read()else0f' in face and
            'NativeCompressionSliderRust.colors(handle,operation,now,scale,labelScale,shown,active,inactive,thumb,activeTick,mutedInk,sampledColors)' in face and
            'active=oldActiveinactive=oldInactivethumb=oldThumbactiveTick=oldTickmutedInk=oldInkcolorFailure(failure)' in face and
            'privatevalpublishEndpointInk:IntConsumer' in face and
            'check(resultin0..3){"Missingcompressioncolorowner"}sampledColors.copyInto(displayedColors)' in face and
            'needsColorSync=truerunningColors=0' in face and
            'if(colorRun!==this)returnposted=false' in face and
            'run.posted=trueclock.postFrameCallback(run)' in face and
            'colorRun=nullif(retired.posted){retired.posted=falsecolorClock?.removeFrameCallback(retired)}' in face and
            'if(operation==0)needsColorSync=false' in face and
            'attempt{heldParent?.requestDisallowInterceptTouchEvent(false)}' in face and
            'if(projectionPending||projectedDensity!=resources.displayMetrics.density)project()valoldActive=active' in face and
            'attempt{if(!closed&&colorsAttempted)sampleColors(2,0L)}' in face and
            'valretired=handlehandle=0attempt{NativeCompressionSliderRust.close(retired)}' in face and
            'face.draw(canvas,displayedColors[2],displayedColors[0],displayedColors[1],displayedColors[3])' in face,
            'disconnected compression color frame or recovery')
    require('if(!ValueAnimator.areAnimatorsEnabled())return0f;' in policy and
            'if(Build.VERSION.SDK_INT>=33){floatscale=ValueAnimator.getDurationScale();returnplatformFrame(scale,ValueAnimator.areAnimatorsEnabled());}' in policy and
            'return!enabled?0f:cached==0f?1f:cached;' in policy and
            'if(value==null)value=initialize(context);returnlegacyFrame(value.value,ValueAnimator.areAnimatorsEnabled());' in policy and
            'context.getApplicationContext().getContentResolver()' in policy and
            'observer.refresh();legacy=state;' in policy and
            'handler.removeCallbacks(retry);if(delay>=0)handler.postDelayed(retry,delay);' in policy and
            'catch(SecurityExceptionignored){denied=true;}' in policy and
            'returnenabled.getAsBoolean()?1f:0f;' in policy and
            'delayMillis=Math.min(delayMillis*2,30000);' in policy,
            'disconnected compression color scale policy')


def check_clearance_label_typography_sources(app, resources, dial, java, rust):
    def compact(s):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', s))
    app, resources, dial, java, rust = map(compact, (app, resources, dial, java, rust))
    require('SILENCE_MIN_CLEARANCE_DB,SILENCE_MAX_CLEARANCE_DB,SILENCE_DEFAULT_CLEARANCE_DB,reverbTypography,' in app,
            'disconnected clearance label typography app port')
    require('privatevaltypography:TextViewTypography?' in resources and
            'this(shortText,stateText,resetLabel,resetAction,measureTag,minimum,maximum,defaultValue,null)' in resources and
            'internalfunbindValueLabel(label:TextView){typography?.bindClearanceLabel(label,label.layoutDirection==View.LAYOUT_DIRECTION_RTL)}' in resources,
            'disconnected clearance label typography resource ownership')
    require('text=context.getString(shortText,maximum.roundToInt())bindValueLabel(this)measure(' in resources and
            'cached.owner===this&&cached.config==config&&cached.width==width&&cached.rtl==rtl' in resources,
            'disconnected clearance label typography measurement probe')
    require('if(generation!=expected)returnspec.bindValueLabel(label)if(generation!=expected||closed)returnvalstate=' in dial and
            'maximumLabel.layoutDirection=layoutDirectionspec.bindValueLabel(maximumLabel)maximumLabel.measure(atMost,unspecified)' in dial and
            'label.layoutDirection=layoutDirectionspec.bindValueLabel(label)label.measure(atMost,unspecified)' in dial,
            'disconnected clearance label typography live value or sizing probe')
    require('publicvoidbindClearanceLabel(TextViewview,booleanrtl){bind(view,LABEL,null,rtl?View.TEXT_DIRECTION_RTL:View.TEXT_DIRECTION_LTR);}' in java and
            'staticfinalintLABEL=8;' in java and
            'Label=8,' in rust and 'Self::Label=>Recipe::new(14.,20.,600,0.1,Default,false),' in rust,
            'disconnected clearance label typography canonical directed recipe')


def check_calibration_row_measurement_sources(app, resources, press, window, row):
    def compact(s):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', s))
    app, resources, press, window, row = map(compact, (app, resources, press, window, row))
    require('reverbTypography,R.string.silence_calibrate,R.string.silence_release_to_finish,'
            'R.string.common_cancel,R.string.cancel,)' in app,
            'disconnected calibration row labels or typography')
    require('typography,0,0,0,0)' in resources and
            'cached.owner===this&&cached.config==config&&cached.width==width&&cached.rtl==rtl' in resources and
            'Measurement(this,Configuration(config),width,rtl,height)' in resources,
            'disconnected calibration row configuration or legacy path')
    measure = resources.partition('funmeasureCalibrationRow(')[2].partition('privatefunactionLabelHeight')[0]
    require('actionWidth:Int,rtl:Boolean,onboarding:Boolean):Long{' in measure and
            'valmaximum=maximumLabelHeight(host,width,rtl)' in measure and
            'if(actionWidth<0||calibrateLabel==0)returnpackHeights(maximum,-1)' in measure and
            'cached.width==actionWidth&&cached.density==density&&cached.onboarding==onboarding' in measure and
            measure.index('returnpackHeights(maximum,cached.height)') < measure.index('vallabel=clearanceValueLabel(host.context)'),
            'disconnected calibration row scalar cache or route')
    require(all(edge in measure for edge in (
            'valicon=(20*density).roundToInt()', 'valgap=(8*density).roundToInt()',
            'valpadding=2*(12*density).roundToInt()', 'valvertical=2*(8*density).roundToInt()',
            '(actionWidth-padding-icon-gap).coerceAtLeast(0),View.MeasureSpec.AT_MOST',
            'varheight=(48*density).roundToInt()',
            'actionLabelHeight(label,calibrateLabel,textWidth,icon,vertical)',
            'actionLabelHeight(label,releaseLabel,textWidth,icon,vertical)',
            'actionLabelHeight(label,if(onboarding)onboardingCancelLabelelsecancelLabel,textWidth,icon,vertical)')),
            'disconnected calibration row stable icon or label measurement')
    require('label.text=label.context.getString(id)bindValueLabel(label)label.measure(widthSpec,'
            'View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))returnmaxOf(icon,label.measuredHeight)+vertical' in resources and
            '(maximum.toLong()shl32)or(action.toLong()and0xffff_ffffL)' in resources,
            'disconnected calibration row real Android text or packed heights')
    require(all(edge in press for edge in ('isSingleLine=false', 'ellipsize=null',
            'breakStrategy=Layout.BREAK_STRATEGY_SIMPLE', 'hyphenationFrequency=Layout.HYPHENATION_FREQUENCY_NONE',
            'gravity=Gravity.CENTER_VERTICALorGravity.START', 'textAlignment=TEXT_ALIGNMENT_TEXT_START',
            'valsize=if(timed)(20*density).roundToInt()else0',
            'valgap=if(timed)minOf((8*density).roundToInt(),available-iconWidth)else0',
            'valleft=(spare/2f).roundToInt()', 'setPadding(left,vertical,right,vertical)',
            'textDirection=if(layoutDirection==LAYOUT_DIRECTION_RTL)TEXT_DIRECTION_RTLelseTEXT_DIRECTION_LTRsizeActionContent(')),
            'disconnected calibration row live paragraph or centered icon content')
    require(window.count('jni_str!("measureCalibrationRow")') == 1 and
            'jni_sig!("(Landroid/widget/FrameLayout;IIZZ)J")' in window and
            'fit_width.into(),action_width.into(),rtl.into(),(self.page.route=="onboarding").into()])?.j()?' in window and
            'Ok(((heights>>32)asi32,heightsasi32))' in window,
            'disconnected calibration row actual configured renderer lookup')
    require(all(edge in row for edge in (
            'measure_row:implFnOnce(i32,i32)->Result<(i32,i32),E>',
            'ifwidth<0{returnOk(())}',
            'index.checked_sub(1).filter(|&i|page.items[i].kind=="settings-calibration")',
            '(rect.right==bounds.left||bounds.right==rect.left)',
            'measure_row(width,pair.map_or(-1,|(_,r)|r.width()))?',
            'letheight=iftyped_pair.is_some(){fit_height.max(action_height)}',
            'letextra=height-(bottom-top)',
            'rect.bottom=top+iftyped_pair.is_some(){fit_height}else{height}',
            '(height-action_height)/2',
            'rect.bottom=rect.top+iftyped_pair.is_some(){action_height}else{height}',
            'elseifrect.top>=bottom{rect.top+=extra;rect.bottom+=extra;}',
            'ifletSome(bottom)=intrinsic{*bottom+=extra;}')) and 'ifextra<=0' not in row,
            'disconnected calibration row max/centering or signed reservation')


def check_calibration_row_retention_source(rules):
    rules = re.sub(r'#[^\n]*', '', rules)
    require(re.search(r'-keepclassmembers\s+class\s+app\.smallthingz\.nativecomponents\.reverb\.ClearanceDialResources\s*'
                      r'\{\s*public\s+long\s+measureCalibrationRow\(\s*android\.widget\.FrameLayout\s*,\s*int\s*,\s*int\s*,'
                      r'\s*boolean\s*,\s*boolean\s*\);\s*\}', rules),
            'missing exact calibration row JNI retention')


def check_control_sources(inputs):
    for owner, (kt, rs) in CONTROL_SOURCES.items():
        paths = [path for path in inputs if path.name == kt]
        require(len(paths) == 1, f'expected one selected {kt}')
        if owner == COMPRESSION_SLIDER:
            root = Path(__file__).resolve().parents[1]
            base = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
            require(paths == [base / kt], f'wrong selected {kt}')
            face = base / 'CompressionSliderFace.kt'
            require({p for p in inputs if p.name == face.name} == {face}, 'wrong selected CompressionSliderFace.kt')
            check_rust_signatures((root / RENDERER_SRC / rs).read_text(), MIGRATED[owner], CURRENT_EXPORTS[MIGRATED[owner]])
            continue
        native = next((p for p in paths[0].parents if p.name == 'nativeAndroid'), None)
        require(native, f'{kt} outside nativeAndroid sources')
        if owner == CLEARANCE_DIAL:
            root = native.parents[2] / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
            adapter = root / 'NativeSettingsCalibrationSlots.kt'
            expected = {root / 'ClearanceDial.kt', root / 'ClearanceDialResources.kt', adapter}
            names = {p.name for p in expected} | {'NativeSettingsClearanceDial.kt'}
            require({p for p in inputs if p.name in names} == expected, 'wrong selected clearance dial sources')
            dial = re.sub(r'\s+', '', adapter.read_text())
            require('funClearanceDial.bind(' not in re.sub(r'\s+', '', paths[0].read_text()) and
                    'R.id.silence_fit_reset,R.id.native_clearance_label_measure' in re.sub(r'\s+', '', paths[0].read_text()) and
                    'bindFace(item.id,item.label,item.value.toFloatOrNull()?:Float.NaN,allowed&&item.enabled,item.clearanceSession,dark,onValue)' in dial and
                    'fit.bindPublished(item,dark,dialAllowed)' in dial and
                    'if(dial===fit&&fit.parent===layer)dispatch(item.id,value.toString())' in dial and
                    'fun maximumLabelHeight(' in (root / 'ClearanceDialResources.kt').read_text(),
                    'missing selected clearance face adapter or measurement')
            bootstrap = paths[0].with_name('ReverbWindowBootstrap.kt')
            require(bootstrap in inputs and 'ReverbWindowBindings(reverbTypography,reverbSwitchBinding,clearanceDialResources,buttons,R.id.native_settings_selectors,)'
                    in re.sub(r'\s+', '', bootstrap.read_text()), 'missing configured window bootstrap')
            # Java provider selection is independently bound by the actual Javac receipt.
            typography = native.parents[2] / SUPPLIER_ROOT / 'java' / (TEXT_PORT[1:-1] + '.java')
            recipes = native.parents[2] / RENDERER_SRC / 'typography.rs'
            check_clearance_label_typography_sources(paths[0].read_text(), (root / 'ClearanceDialResources.kt').read_text(),
                                                    (root / 'ClearanceDial.kt').read_text(), typography.read_text(), recipes.read_text())
            renderer = native.parents[2] / RENDERER_SRC
            check_calibration_row_measurement_sources(paths[0].read_text(), (root / 'ClearanceDialResources.kt').read_text(),
                (root / 'NativeCalibrationPressButton.kt').read_text(), (renderer / 'window.rs').read_text(),
                (renderer / 'clearance_dial.rs').read_text())
            check_calibration_row_retention_source((native.parents[2] / 'app/proguard.cfg').read_text())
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
            'importapp.smallthingz.nativecomponents.reverb.SwitchBinding' in code and
            'privateobjectSwitchPort{valvalue=SwitchBinding(R.string.switch_role,R.string.state_on,R.string.state_off)}' in code and
            '@get:JvmName("getReverbSwitchBinding")internalvalreverbSwitchBinding:SwitchBindingget()=SwitchPort.value' in code,
            'wrong switch resource factory')


def check_switch_mount(window, appearance):
    def code(source):
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    live = code(window)
    require('letswitch_binding=env.new_global_ref(&switch_binding)?' in live and
            'style_control_role(env,&child,self.typography.as_obj(),self.switch_binding.as_obj(),theme,style,' in live,
            'missing mounted switch binding')
    style = re.search(r'^pub fn style_control_role\b(.*?)^}', appearance, re.M | re.S)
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
            decl[1] == (None if owner in (IDS, SELECTION_COLORS) else 'public'), f'wrong supplier class {owner}')
    imports = {path.rsplit('.', 1)[1]: path.replace('.', '/') for path in
               re.findall(r'\bimport\s+([\w.]+);', source)}
    primitives = dict(zip('byte int long float double boolean void char'.split(), 'BIJFDZVC'))

    def descriptor(t):
        if owner == PROJECTION and t == 'Class<?>':
            return 'Ljava/lang/Class;'
        t = re.sub(r'<[\w.]+>', '', t)  # Erased collection element type.
        if t.endswith('[]'):
            return '[' + descriptor(t[:-2])
        if t == 'android.view.View':
            return VIEW
        first, *nested = t.split('.')
        path = (BINDER[1:-1] if owner == TIMESTAMP and first == 'Binder' else
                owner[1:-1] if first == name else imports.get(first, 'java/lang/' + first))
        if owner == MIGRATED[ABOUT] and t == 'TextViewTypography':
            return 'L' + imports.get(t, TEXT_PORT[1:-1]) + ';'
        if owner == QUICK_LAYOUT and t == 'Receiver':
            return QUICK_RECEIVER
        if owner == LIBRARY_WINDOW and t == 'TrimMetrics':
            return TRIM_METRICS
        if owner == RENDERER and t == 'ReverbMaterialBinding.TextSurface':
            return SUPPLIER + 'ReverbMaterialBinding$TextSurface;'
        if owner == RENDERER and t == 'ReverbWindowBindings':
            return SUPPLIER + t + ';'
        if owner == ENTRY_POLICY and t == 'NativeRouteStack':
            return 'L' + imports.get(t, ROUTE_STACK[1:-1]) + ';'
        return primitives.get(t, 'L' + '$'.join([path, *nested]) + ';')

    # The bounds and selection-color entries are package-private. A missing modifier is recognized
    # at a declaration boundary, not by skipping over an unexpected modifier.
    access_pattern = r'\b(public|private)\s+' if owner not in (HOME_RANGE, SELECTION_COLORS) else r'(?:\b(public|private|protected)\s+|(?<=[;{}])\s*)'
    declarations = re.findall(access_pattern + r'(static\s+)?native\s+(?:@Nullable\s+)?([\w.\[\]<>]+)\s+'
                              r'(\w+)\s*\(([^()]*)\)\s*;', source)
    methods = {}
    for access, static, result, method, args in declarations:
        require(access == ('' if (owner, method) in ((HOME_RANGE, 'durationMaximum'), (SELECTION_COLORS, 'sample')) else
                           'private' if (owner, method) in PRIVATE_NATIVES else 'public'),
                f'wrong native visibility {owner}.{method}')
        require(bool(static) == supplier_static(owner, method) and method not in methods,
                f'wrong receiver or overload {owner}.{method}')
        if owner == HOME_BODY:
            args = re.sub(r'@Nullable\s+', '', args)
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
                app_src = next(parent for parent in window.parents if parent.name == 'nativeAndroid').parent
                if contract == 'current':
                    check_visualization_mailbox(inputs, app_src.parents[1])
                    if variant in ('debug', 'release'):
                        check_frequency_plot(inputs, app_src.parents[1])
                        check_frequency_stream(inputs, app_src.parents[1])
                        check_playback_observation(inputs, app_src.parents[1])
                        check_curve_text_geometry(inputs, app_src.parents[1])
                        check_playback_transport(inputs, app_src.parents[1])
                        check_home_buffer_readouts(inputs, app_src.parents[1])
                        check_calibration_pulse_sources(inputs, app_src.parents[1])
                        check_compression_expansion_sources(inputs, app_src.parents[1])
                        check_about_repository_sources(inputs, app_src.parents[1])
                        check_saved_ui_sources(inputs, app_src.parents[1])
                        check_screen_result_sources(inputs, app_src.parents[1])
                        check_library_editor_sources(inputs, app_src.parents[1])
                        check_incident_viewport_sources(inputs, app_src.parents[1])
                        check_display_night_sources(inputs, app_src.parents[1])
                        check_playback_clock_sources(inputs, app_src.parents[1])
                        check_recording_cleanup_sources(inputs, app_src.parents[1])
                    check_no_replace_sources(inputs, app_src.parents[1])
                    check_shuttle_worker_sources(inputs, app_src.parents[1])
                    check_silence_fft_sources(inputs, app_src.parents[1])
                    check_settings_toolbar_reveal_sources(inputs, app_src.parents[1])
                    check_settings_dropdown_sources(inputs, app_src.parents[1])
                    check_settings_duration_sources(inputs, app_src.parents[1])
                    check_recording_preview_sources(inputs, app_src.parents[1])
                    check_duration_sources(inputs, app_src.parents[1])
                    check_fine_seek_sources(inputs, app_src.parents[1], window)
                rust_src = (app_src.parents[1] / RENDERER_SRC if contract == 'current'
                            else app_src / 'main/rust/reverb-ui/src')
                renderer = (rust_src / 'window.rs').read_text()
                window_source = window.read_text()
                if contract == 'current':
                    check_current_capture(inputs, app_src.parents[1], window)
                else:
                    require(style in inputs, 'missing selected capture control packet producer')
                    check_capture_packet(style.read_text(), window_source, renderer)
                    check_incident_lookup(window_source, renderer)
                if contract == 'current':
                    check_current_incident_details(inputs, app_src.parents[1], window)
                    check_trim_heading_sources(inputs, app_src.parents[1])
                    check_physical_action_sources(inputs, app_src.parents[1])
                    check_rename_sources(inputs, app_src.parents[1], window, renderer, (rust_src / 'catalog.rs').read_text())
                    check_blob_sources(inputs, app_src.parents[1], window)
                    check_rust_signatures((rust_src / 'blob.rs').read_text(), MIGRATED[BLOB], CURRENT_EXPORTS[MIGRATED[BLOB]])
                    check_confirmation_sources(inputs, app_src.parents[1], window)
                    check_parcel_selection(inputs, app_src.parents[1], kotlin=True)
                    access = app_src.parents[1] / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'AndroidAccessSettings.kt')
                    access_names = {access.name, 'AllFilesAccess.kt', 'BatteryOptimization.kt', 'ReleasedAccessSettingsLink.kt'}
                    require({p for p in inputs if p.name in access_names} == {access},
                            'missing or shadowed Android access settings input')
                    check_shell_surfaces(inputs, app_src.parents[1])
                    require(not any(p.name in ('NativeLibraryRecordingRows.kt', 'ReferenceRecordingRows.kt')
                                    for p in inputs), 'recording-row oracle or withdrawn binder in production inputs')
                    ranges = [range_view_source(app_src.parents[1]), window.with_name('NativeLibraryRange.kt'), window.with_name('NativeHomeRangeContent.kt')]
                    require(set(ranges) <= inputs, 'missing selected range display sources')
                    check_range_waveform_sources(inputs, app_src.parents[1])
                    check_home_input_sources(inputs, app_src.parents[1], window)
                    check_home_transition_sources(inputs, app_src.parents[1], window)
                    check_onboarding_back_sources(inputs, app_src.parents[1])
                    check_wav_header_sources(inputs, app_src.parents[1])
                    check_library_row_intent(inputs, app_src.parents[1])
                    check_home_timeline_sources(inputs, app_src.parents[1])
                    check_onboarding_pager_sources(inputs, app_src.parents[1])
                    check_onboarding_accessibility_sources(inputs, app_src.parents[1])
                    check_incident_gesture_sources(inputs, app_src.parents[1])
                    check_action_focus_sources(inputs, app_src.parents[1])
                    check_catalog_sources(inputs, app_src.parents[1])
                    check_waveform_input_sources(inputs, app_src.parents[1], window)
                    check_waveform_motion_sources(inputs, app_src.parents[1], ranges[0])
                    check_display_sources(*(path.read_text() for path in ranges))
                    check_rust_signatures((rust_src / 'range.rs').read_text(), MIGRATED[RANGE], DISPLAY_BINDINGS,
                                          'bindDisplay|displayActive')
                    screen = window.with_name('NativeLibraryScreen.kt')
                    require(screen in inputs and window.with_name('NativeLibraryAttachPlayback.kt') not in inputs,
                            'wrong selected Library attachment grant owner')
                    check_library_window_owners(inputs, app_src.parents[1], window)
                    check_rust_signatures((rust_src / 'catalog_state/bridge.rs').read_text() +
                                          (rust_src / 'lib.rs').read_text(), LIBRARY_WINDOW, CURRENT_EXPORTS[LIBRARY_WINDOW])
                    playback = screen.read_text()
                    require('import ' + LIBRARY_ATTACH[1:-1].replace('/', '.') in playback and
                            'attachPlayback = LibraryAttachPlayback()' in playback and
                            'attachPlayback.arm(detail.view)' in playback and 'attachPlayback.retire()' in playback,
                            'Library screen must arm/retire the supplier grant on the mounted detail view')
                    check_library_viewport_planes(inputs, app_src.parents[1])
                    viewport = app_src.parents[1] / SUPPLIER_ROOT / 'kotlin' / (SUPPLIER[1:] + 'NativeLibraryRefreshViewport.kt')
                    require(viewport in inputs, 'missing selected NativeLibraryRefreshViewport.kt')
                    check_refresh_source(viewport.read_text())
                    check_refresh_scale_wake_source(viewport.read_text())
                    check_refresh_painter_sources(app_src.parents[1])
                    check_refresh_clock_source((rust_src / 'library_refresh.rs').read_text())
                    for owner, file in ((REFRESH_SURFACE, 'library_refresh.rs'), (REFRESH_MOUNT, 'library_refresh_access.rs')):
                        check_rust_signatures((rust_src / file).read_text(), owner, CURRENT_EXPORTS[owner])
                    check_window_owner(window_source)
                    check_physical_compression(inputs, app_src.parents[1])
                    check_library_toolbar_sources(inputs, app_src.parents[1])
                    check_library_detail_back_sources(inputs, app_src.parents[1])
                    check_projection_lookups(app_src.parents[1])
                    root = app_src.parents[1]
                    check_brand_bindings((root / SUPPLIER_ROOT / 'cpp/about_plate.inc').read_text(),
                                         (root / 'native-components/platform/android/consumer-rules.pro').read_text())
                    require(re.search(r'^import\s+' + re.escape(PROJECTION[1:-1].replace('/', '.')) + r'\s*$',
                                      window_source, re.M), f'missing projection supplier binding {PROJECTION}')
                    check_route_lookups((app_src.parents[1] / SUPPLIER_ROOT / 'route_policy.c').read_text())
                    check_panel_motion_sources(inputs, root)
                    check_library_glyph(inputs, root)
                    require(not any(p.name in ('ReverbToolbarIcons.kt', 'NativeSettingsStorage.kt') for p in inputs),
                            'obsolete selected app button owner')
                    check_selector_sources(inputs, app_src.parents[1])
                    bootstrap = window.with_name('ReverbWindowBootstrap.kt')
                    require({p for p in inputs if p.stem == bootstrap.stem} == {bootstrap} and
                            not any(p.stem in ('ReverbAndroidTypography', 'ReverbSwitchPorts') for p in inputs),
                            'missing or shadowed Kotlin resource bootstrap')
                    bindings = bootstrap.read_text()
                    check_readout_factory(bindings)
                    check_switch_factory(bindings)
                    check_window_resource_getters(bindings)
                    check_readout_sources(inputs, app_src.parents[1], window)
                    check_editor_mount(renderer)
                    check_recording_section_roots(renderer)
                    check_port_lookup(renderer, 'self.typography.as_obj()', 'measureTimestamp')
                    check_library_date_header(playback, (rust_src / 'catalog.rs').read_text(), renderer,
                        (root / SUPPLIER_ROOT / 'java' / (TEXT_PORT[1:-1] + '.java')).read_text(),
                        (root / 'native-components/platform/android/consumer-rules.pro').read_text())
                    appearance = (rust_src / 'appearance.rs').read_text()
                    check_port_lookup(appearance, 'typography', 'bindRole')
                    check_port_lookup(appearance, 'typography', 'bindRecordingTitle')
                    check_port_lookup(appearance, 'typography', 'bindRecordingWarning')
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
                    placement = renderer.partition('let trim_inset = if !ranges.is_empty() && self.page.route == "library" {')[2].partition('} else { None };')[0]
                    placed = placement.partition('if inset.pair().is_some_and(|wave| ranges.iter().any(|&(i, _)| i == wave)) {')[2]
                    require('for &(index, bounds) in &scene.placements' in placed and
                            'inset.placed(index, &item.id, bounds.left)' in placed and
                            'trim_inset.as_ref().and_then(|inset| inset.for_mount(index))' in renderer,
                            'disconnected placed trim range inset')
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
            require({p for p in selected if p.stem == port.stem} == {port} and
                    not any(p.stem in ('ReverbAndroidTypography', 'ReverbSwitchPorts') for p in selected),
                    'missing or shadowed selected timestamp port or obsolete factory')
            require(not any(p.name in ('ReverbSettingsAppearance.java', 'ReverbSettingsAppearance.kt') for p in selected | inputs),
                    'obsolete selected app settings editor owner')
            package_window_port = port.with_name('ReverbWindowBindings.java')
            require(package_window_port in selected, 'missing selected ReverbWindowBindings.java')
            for name in ('ButtonPresentation.java', 'ButtonStorage.java'):
                require({p for p in selected if p.name == name} == {port.with_name(name)}, f'wrong selected {name}')
            require('new NativeHomeGlyphDrawable(' in port.with_name('ButtonPresentation.java').read_text(),
                    'missing supplier button glyph construction')
            aggregate = package_window_port.read_text()
            check_selector_aggregate(selected, package_window_port)
            for field, sig in WINDOW_PORT_FIELDS.items():
                leaf = 'int' if sig == 'I' else sig.rsplit('/', 1)[-1][:-1]
                require(re.search(r'\bprivate\s+final\s+' + leaf + r'\s+' + field + r'\s*;', aggregate),
                        f'missing private final source field {field}')
            package = port.parent
            mark = package / 'ReverbSwitchMark.java'
            binding = package / 'SwitchBinding.java'
            require({mark, binding} <= selected and
                    {p for p in selected if p.name in ('ReverbSwitchMark.java', 'SwitchBinding.java', 'ReverbSwitchSpring.java')}
                    == {mark, binding}, 'wrong selected switch leaf/port')
            sampler = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (ROW_SAMPLER[1:-1] + '.java')
            require(sampler in selected, 'missing selected supplier RecordingRowSampler.java')
            drawable = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (SUPPLIER_MATERIAL[1:-1] + '.java')
            require(drawable in selected, f'missing selected supplier {drawable.name}')
            root = app_src.parents[1]
            check_material_bindings(drawable.read_text(), (root / 'native-components/platform/android/consumer-rules.pro').read_text(),
                                    (root / RENDERER_SRC / 'appearance.rs').read_text())
            check_visualization_mailbox(selected, root, java=True)
            if variant in ('debug', 'release'):
                check_home_buffer_readouts(selected, root, java=True)
                check_frequency_stream(selected, root, java=True)
                check_playback_observation(selected, root, java=True)
                check_curve_text_geometry(selected, root, java=True)
                check_playback_transport(selected, root, java=True)
                check_compression_android_painter(selected, root)
                check_compression_expansion_sources(selected, root, java=True)
                check_about_repository_sources(selected, root, java=True)
                check_screen_result_sources(selected, root, java=True)
                check_saved_ui_sources(selected, root, java=True)
                check_library_editor_sources(selected, root, java=True)
                check_incident_viewport_sources(selected, root, java=True)
                check_playback_clock_sources(selected, root, java=True)
            check_no_replace_sources(selected, root, java=True)
            check_shuttle_worker_sources(selected, root, java=True)
            check_range_waveform_sources(selected, root, java=True)
            check_library_glyph(selected, root, java=True)
            check_silence_fft_sources(selected, root, java=True)
            check_settings_dropdown_sources(selected, root, java=True)
            check_settings_duration_sources(selected, root, java=True)
            check_duration_java(selected, root)
            check_trim_heading_sources(selected, root, java=True)
            check_physical_action_sources(selected, root, java=True)
            check_onboarding_back_sources(selected, root, java=True)
            check_wav_header_sources(selected, root, java=True)
            check_library_row_intent(selected, root, java=True)
            check_onboarding_pager_sources(selected, root, java=True)
            check_onboarding_accessibility_sources(selected, root, java=True)
            check_action_focus_sources(selected, root, java=True)
            check_catalog_sources(selected, root, java=True)
            check_home_body_renderer(selected, root)
            for owner in SUPPLIER_OWNERS - {HOME_RANGE, HOME_BODY} | {RANGE_VIEW_SLOTS}:
                bridge = app_src.parents[1] / SUPPLIER_ROOT / 'java' / (owner[1:-1] + '.java')
                require(bridge in selected, f'missing selected supplier {bridge.name}')
                check_supplier_source(bridge.read_text(), owner)
                if owner == RANGE_VIEW_SLOTS:
                    code = re.sub(r'\s+', '', bridge.read_text())
                    require('intinsetPx){if(host.getTag()==PREVIEW)return;Viewview=published(id);if(view==null)return;' in code
                            and 'if(viewinstanceofTrimInsetSink)((TrimInsetSink)view).applyTrimCardInset(insetPx);place(host,view,x,y,width,height);' in code,
                            'disconnected published trim inset mount')
        if contract == 'current':
            panel = app_src.parents[1] / SUPPLIER_ROOT / 'panel/java' / (SUPPLIER[1:] + 'NativeAnchoredMenuPanel.java')
            task_inputs = inputs if suffix == 'Kotlin' else selected
            require({p for p in task_inputs if p.name == panel.name} == {panel},
                    'missing or shadowed supplier menu panel')
            check_anchored_menu_sources(task_inputs, app_src.parents[1], java=suffix != 'Kotlin')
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
                                          (SUPPLIER in line or any(owner in line for owner in (WINDOW, BLOB, MATERIAL, SWITCH, SETTINGS_DIAL, SETTINGS_APPEARANCE, RENAME_FIELD, SETTINGS_SELECTORS, OLD_TRIM_BUTTONS, OLD_ICONS, SETTINGS_STORAGE, *LEGACY_CONFIRM, LEGACY_RANGE_SLOTS, FINE_SEEK, *CONTROL_SOURCES)))):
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


def check_library_viewport_planes(inputs, root):
    app = root / 'app/src/nativeAndroid/java/app/smallthingz/reverb'
    kt = root / SUPPLIER_ROOT / 'kotlin' / SUPPLIER[1:-1]
    def selected(base, name):
        path = base / (name + '.kt')
        require({p for p in inputs if p.stem == name} == {path}, f'wrong selected viewport plane: {name}')
        return re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', path.read_text()))
    panel, refresh, info = (selected(kt, n) for n in ('NativeLibraryPanelViewport', 'NativeLibraryRefreshViewport', 'NativeLibraryInfoPanel'))
    win, library = (selected(app, n) for n in ('NativeReverbWindow', 'NativeLibraryScreen'))
    source_root = 'native-components/app/reverb/android-coroutines/kotlin'
    roots = re.search(r'main\.kotlin\.setSrcDirs\(\[([^\]]+)\]\)', (root / 'scripts/native-core.gradle').read_text())
    require(roots and f"rootProject.file('{source_root}')" in {r.strip() for r in roots[1].split(',')},
            'disconnected viewport Info Kotlin source root')
    owner = selected(root / source_root / SUPPLIER[1:-1], 'NativeLibraryInfoPresentation')
    require('NativeLibraryRefreshViewport(context,R.string.template_percent,R.string.in_progress,' in win and
            'admitsDismiss={this===scroll&&isAttachedToWindow&&isShown' in win and
            'dismiss={if(didDismissLibrary!=null)didDismissLibrary.invoke()elsedispatch("nav:back","")}' in win and
            'if(!admitsDismiss())revokeBodyDismiss()' in panel and
            'draggingDown&&distance>=64f*density&&admitsDismiss()){' in panel and 'toolbarId=-1dismiss()' in panel and
            'viewport.bindRefresh(refresh?.enabled==false,refresh?.let{{dispatch(it.id,"")}})' in win and
            'items.firstOrNull{it.id=="library.refresh"}elsenull' in win and
            'candidate=admitted&&!pull.settling&&inBody(e.y)&&width>0&&e.x.isFinite()&&!nativeLibraryDismissEdge(e.x,width)' in refresh and
            'LibraryRefreshMount(this,templatePercentId,inProgressId,ReverbMaterialBinding::foregroundGrain)' in refresh,
            'disconnected viewport edge dismissal or refresh admission')
    require('NativeLibraryInfoPanel(R.string.close,::dispatch)' in win and
            'valslot=window.itemRows[id]' in win and 'window.slots.getOrNull(slot)?.id=="$key.open"' in win and
            'controls?.findViewWithTag<View>(id)?.takeIf' in win and
            'infoPanel.bind(viewport,host,info,key,items,data,child,libraryHeader.layer?:viewport)' in win and
            'if(items[geometry[at]].id.startsWith(prefix)){view.card.union(' in info and
            'if(anchor!==locationView)anchor?.let(model::unmount)anchor=locationViewlocationView?.let(model::mount)' in info and
            'anchor?.let(old.model::unmount)' in info and 'viewport.dispatchGenericMotionEvent(copy)' in info and
            'AutoCloseable,LibraryInfoAnchor{' in owner and 'overridefunmount(view:View)' in owner and
            'privatevalrowIo:CoroutineDispatcher=Dispatchers.IO' in library and
            'privatevaldescribeLocation:(Context,RecordingEntity)->String=::describeRecordingLocation' in library and
            'NativeLibraryInfoPresentation(activity,scope,rowIo,R.string.recording_details_loading,'
            'sameRevision=::sameLibraryInfoRevision,fallbackId={it.id},describeLocation=describeLocation,changed=::changed,)' in library and
            'withContext(rowIo){describeLocation(context.applicationContext,row)}' in owner and
            'localeTags!=tags||(prior!==recording&&!sameRevision(prior,recording))' in owner and
            'catch(cancel:CancellationException){throwcancel}' in owner and
            'fallbackId(row)}ensureActive()if(anchor!==view||revision!=admitted||closed)return@launch' in owner and
            'view.addOnAttachStateChangeListener(this)' in owner and
            'view.removeOnAttachStateChangeListener(this)}finally{obsolete?.cancel()}' in owner,
            'disconnected viewport Info lookup or visible-slot mapping')





def check_refresh_scale_wake_source(source):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    for edge in (
            'privatefuncanSampleRefresh()=isAttachedToWindow&&isShown&&windowVisibility==VISIBLE',
            'if(!canSampleRefresh())trueelse{valnow=SystemClock.uptimeMillis()pull.frame(now)sample(now)',
            'valmounted=indicator?:returnif(!canSampleRefresh())returnvalheader=',
            'if(!isAttachedToWindow||indicator!==mounted||scaleWatch!=null)return',
            'object:ContentObserver(Handler(Looper.getMainLooper()))',
            'if(scaleWatch!==this||indicator!==mounted)returnrequestRefreshSample()',
            'Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),false,watch)',
            'valwatch=scaleWatch?:returnnullscaleWatch=nullreturntry{context.contentResolver.unregisterContentObserver(watch)',
            'overridefunonDetachedFromWindow(){varfailure=stopRefreshScaleWatch()',
            'watchRefreshScale(mounted)requestRefreshSample()if(indicator!==mounted)return',
            'super.onAttachedToWindow()indicator?.let{watchRefreshScale(it)}requestRefreshSample()',
            'super.onVisibilityChanged(changedView,visibility)requestRefreshSample()',
            'super.onWindowVisibilityChanged(visibility)requestRefreshSample()',
            'valvisible=canSampleRefresh()valvisibility=if(visible)VISIBLEelseINVISIBLE',
            'if(indicator===mounted&&visible&&canSampleRefresh())postInvalidateOnAnimation()',
            'if(indicator!==mounted)returnneedsSample=again'):
        require(edge in code, 'disconnected refresh scale wake: ' + edge)

def check_refresh_clock_source(source):
    code = re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source))
    require('letdt=ifscale>0.{(now.saturating_sub(self.last.unwrap_or(now)).max(0)asf64)/f64::from(scale)}else{0.};self.last=Some(now);' in code and
            'if!was_spinner||scale==0.||self.play==i64::MAX{self.spinner_ms=0.;}else{self.spinner_ms=(self.spinner_ms+dt)%6000.;}' in code and
            'self.play=ifscale==0.{i64::MAX}else{(self.spinner_ms*1e6)asi64};' in code and
            '(after.contains(&Leaf::Spinner)&&scale>0.)' in code and
            'CircularProgressSample::at_play_time(play)' in code,
            'disconnected refresh clock zero/resume')

def check_refresh_painter_sources(root):
    # Source wiring only. This cannot prove Canvas cleanup, linkage or runtime readiness.
    platform = root / SUPPLIER_ROOT
    def compact(path):
        tokens = r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
        code = re.sub(tokens, lambda m: '' if m[0].startswith(('/', '/*')) else m[0], path.read_text())
        return re.sub(r'\s+', '', code)
    native = compact(platform / 'cpp/library_refresh.cpp')
    header = compact(platform / 'cpp/spinner_pose_painter.h')
    symbol = 'reverb_paint_spinner_pose10_v1'
    require('#include"spinner_pose_painter.h"' in native and
            '__attribute__((visibility("hidden")))void' + symbol + '(' in header and
            'extern"C"{' in header and 'constjfloatpose[10],jintcolor);' in header,
            'disconnected refresh painter private header')
    entry = native.partition('Java_app_smallthingz_nativecomponents_reverb_LibraryRefreshJni_draw(')[2]
    require(entry and 'jfloatp[17];e->GetFloatArrayRegion(pose,0,17,p);' in entry and
            'if(spinner)' + symbol + '(e,canvas,paint,head,outline,grain,p,color);'
            'elsedraw_pose(e,canvas,paint,head,outline,grain,p,color,p);' in entry and
            'draw_pose(e,canvas,paint,head,outline,grain,pose,color,nullptr);' in native and
            'if(!canvas||!paint||!head||!p||e->ExceptionCheck())return;' in native,
            'disconnected refresh painter pose boundary')
    host = (root / 'scripts/build_native_core_host.sh').read_text()
    def roster(name):
        return [word for row in re.findall(r'^' + name + r'\+?=\(([^()]*)\)', host, re.M)
                for word in row.split()]
    require(list(zip(roster('classes'), roster('units'))).count(
                ('LibraryRefreshJni', 'cpp/library_refresh.cpp')) == 1,
            'disconnected refresh painter host unit')
    cmake = re.sub(r'#[^\n]*', '', (platform / 'reverb-android.cmake').read_text())
    target = re.search(r'add_library\(reverb_file_move\s+SHARED\s+([^()]*)\)', cmake)
    require(target and target[1].split().count('"${reverb_app_platform}/cpp/library_refresh.cpp"') == 1,
            'disconnected refresh painter Android unit')
    gradle = compact(root / 'scripts/native-core.gradle')
    task = gradle.partition("defhostCore=tasks.register('buildReverbLinuxTestCore',Exec){")[2]
    task = task.partition("defsupplied=")[0]
    inputs = re.search(r'inputs.files\(fileTree\(platform\)\{include([^}]+)\}\)', task)
    require(inputs and {'cpp/*.cpp', 'cpp/*.h'} <= set(re.findall(r"'([^']+)'", inputs[1])) and
            "commandLine'bash',hostScript,'--output-dir',hostDir.get().asFile.absolutePath" in task,
            'disconnected refresh painter host header inputs')

def check_refresh_source(source):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', ' ', source)
    require(declared_package(source) == SUPPLIER[1:-1].replace('/', '.') and
            not re.search(r'^\s*import\s+[^\n]*(?:\.LibraryRefreshMount|\bas\s+LibraryRefreshMount)\s*$', source, re.M),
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
            and re.search(r'\bmounted\.sample\s*\(', sample)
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

    require(OLD_REFRESH_VIEWPORT not in classes, 'retired app refresh viewport in current DEX')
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
    body_calls = set()
    blob_calls = set()
    switch_calls = set()
    calibration_pair_caller = False
    body_geometry_caller = False
    home_frame_calls = set()
    color_caller = external_colors = False
    tile_caller = False
    about_caller = False
    footer_calls = set()
    glyph_caller = False
    silence_caller = False
    pcm_caller = False
    control_calls = set()
    external_maximum = False
    projection_calls = set()
    control_owners = CALL_OWNERS if contract == 'current' else (FINE_SEEK, *CONTROL_SOURCES)
    retired = {owner: EXPORTED[owner] for owner in (FINE_SEEK, *CONTROL_SOURCES)}
    retired[LEGACY_RANGE_SLOTS] = {'mount'}
    retired[SUPPLIER + 'RoutePolicy;'] = {'apply'}
    checked_owners = (SUPPLIER_OWNERS - {RENDERER} | retired.keys() | {BLOB, MATERIAL, SWITCH, SETTINGS_DIAL, SETTINGS_APPEARANCE, RENAME_FIELD, SETTINGS_SELECTORS, OLD_TRIM_BUTTONS, OLD_ICONS, SETTINGS_STORAGE, *LEGACY_CONFIRM, RANGE_VIEW_SLOTS}
                      if contract == 'current' else control_owners)
    control_call = re.compile(r'\|[0-9a-f]+: invoke-([\w-]+)(?:/range)? [^\n]+, ('
                              + '|'.join(map(re.escape, checked_owners)) + r')\.([^:]+):([^\s]+)')
    call = re.compile(r'\|[0-9a-f]+: invoke-([\w-]+)(?:/range)? [^\n]+, ('
                      + '|'.join(map(re.escape, (WINDOW, RENDERER))) + r')\.([^:]+):([^\s]+)')
    for descriptor, body in blocks:
        require(descriptor not in classes, f'duplicate DEX class {descriptor}')
        require(not descriptor.startswith('Lsmallthingz/ui/'), f'obsolete Kotlin UI class {descriptor}')
        if contract == 'current':
            require(descriptor != APP + 'NativeHomeDurationBounds;', 'obsolete app duration bounds')
            if descriptor == RENDERER:
                require(len(re.findall(r"name\s*: 'attachSettingsTileSection'", body)) == 1, 'missing or overloaded attachSettingsTileSection')
                require(len(re.findall(r"name\s*: 'refitSettingsTiles'", body)) == 1, 'missing or overloaded refitSettingsTiles')
                require(len(re.findall(r"name\s*: 'compressionTextSurface'", body)) == 1, 'missing or overloaded compressionTextSurface')
                require(len(re.findall(r"name\s*: 'readRecordingSection'", body)) == 1, 'missing or overloaded readRecordingSection')
                require(len(re.findall(r"name\s*: 'recordingSectionPalette'", body)) == 1, 'missing or overloaded recordingSectionPalette')
                require(len(re.findall(r"name\s*: 'recordingSectionRoots'", body)) == 1, 'missing or overloaded recordingSectionRoots')
                require(len(re.findall(r"name\s*: 'attachSettingsRecordingSection'", body)) == 1, 'missing or overloaded attachSettingsRecordingSection')
                require(len(re.findall(r"name\s*: 'refitIncidentDetails'", body)) == 1, 'missing or overloaded refitIncidentDetails')
                require(not re.search(r"name\s*: 'nativePresent'", body), 'retired RendererBridge.nativePresent')
                require(len(re.findall(r"name\s*: 'presentWithCapture'", body)) == 1, 'missing or overloaded presentWithCapture')
            if descriptor == LIBRARY_WINDOW:
                require(not re.search(r"name\s*: 'present'", body), 'retired LibraryWindowBridge.present declaration')
                require(len(re.findall(r"name\s*: 'presentWithTrim'", body)) == 1, 'missing or overloaded presentWithTrim declaration')
            if descriptor == WINDOW:
                require(not re.search(r"name\s*: 'incidentDetailHeights'", body), 'retired window incidentDetailHeights callback')
                require(not re.search(r"name\s*: 'captureControlInputs'", body), 'retired window capture callback')
                require(not re.search(r"name\s*: 'libraryTrimMetrics'", body), 'retired window trim callback')
            require(descriptor != SETTINGS_SELECTORS, f'obsolete app selector owner {descriptor}')
            require(descriptor != OLD_TRIM_BUTTONS, f'obsolete trim footer owner {descriptor}')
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
                require((owner, name) != (WINDOW, 'incidentDetailHeights'), 'retired window incidentDetailHeights invocation')
                require((owner, name) != (WINDOW, 'captureControlInputs'), 'retired window capture callback invocation')
                require(name != 'nativePresent', f'incompatible retired nativePresent invocation in {descriptor}')
                require((owner, name) != (WINDOW, 'libraryTrimMetrics'), 'retired window trim callback invocation')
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
                require((owner, name) != (LIBRARY_WINDOW, 'present'), 'retired LibraryWindowBridge.present invocation')
                require(owner != SETTINGS_SELECTORS, f'obsolete app selector invocation {owner}.{name}')
                require(owner != OLD_TRIM_BUTTONS, f'obsolete trim footer invocation {owner}.{name}')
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
                if name in ('mount', 'mountWithTrimInset'):
                    require(opcode == 'static' and sig == managed[owner][name],
                            f'incompatible RangeViewSlots.{name} invocation in {descriptor}')
                continue
            if contract == 'current' and owner == VIS_FFT and name == 'silenceRealBitReversed':
                raise ValueError('obsolete silence FFT invocation')
            if contract == 'current' and owner == HOME_RANGE:
                require(name == '<init>' or name in exported[owner],
                        f'unexpected HomeRangeMath invocation of {name} in {descriptor}')
            if contract == 'current' and owner == ROUTE_STACK:
                require(name != 'apply', 'obsolete NativeRouteStack.apply invocation')
            if contract == 'current' and name in exported[owner]:
                if (owner, name) == (HOME_RANGE, 'durationMaximum') and descriptor.rpartition('/')[0] != owner.rpartition('/')[0]:
                    external_maximum = True
                if owner == HOME_BODY:
                    body_calls.add(name)  # Only the class itself may invoke these private statics.
                if owner == MIGRATED[BLOB] and descriptor != owner:
                    blob_calls.add(name)  # Caller may be renamed/inlined.
                if owner == MIGRATED[RANGE] and name in ('homeProgress', 'homeMotion') and descriptor != owner:
                    home_frame_calls.add(name)
                if owner == MIGRATED[RANGE] and name == 'prepareBody' and descriptor != owner:
                    body_geometry_caller = True
                if owner == SELECTION_COLORS and name == 'sample' and owner != descriptor:
                    color_caller = True
                    external_colors |= descriptor.rpartition('/')[0] != owner.rpartition('/')[0]
                if owner == QUICK_LAYOUT and name == 'measure' and owner != descriptor:
                    tile_caller = True
                if owner == MIGRATED[ABOUT] and name == ABOUT_CREATE and descriptor != owner:
                    about_caller = True  # Unkept app caller may be renamed/inlined.
                if owner == MIGRATED[ABOUT] and name in ('addAction', 'layoutActions'):
                    footer_calls.add(name)
                if (owner, name) == (MIGRATED[SWITCH], 'sampleColorPair'):
                    calibration_pair_caller = True  # R8 may move the direct call; signature/opcode checked below.
                if owner == MIGRATED[SWITCH] and name in ('advance', 'bindActive'):
                    switch_calls.add(name)  # Caller may be renamed/inlined by R8.
                if owner == LIBRARY_WINDOW and descriptor != owner:
                    catalog_calls.add(name)
                if (owner, name) == (LIBRARY_TOOLBAR, 'alignContour128') and descriptor != owner:
                    glyph_caller = True
                if (owner, name) == (VIS_FFT, SILENCE_FFT) and descriptor not in (VIS_FFT, VIS_ANALYZER):
                    silence_caller = True  # Executed source selection checks the per-channel site; no private R8 names.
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
        require(body_calls == HOME_BODY_ABI.keys(), 'missing Home body lease JNI invocation')
        require(blob_calls == {'shape', 'baseRadius'}, 'missing measured blob JNI invocation')
        require(body_geometry_caller, 'missing Library waveform geometry invocation')
        require(home_frame_calls == {'homeProgress', 'homeMotion'}, 'missing Home waveform invocation')
        require(color_caller, 'missing recording selection sample invocation')
        require(tile_caller, 'missing Quick Tile measurement invocation')
        require(about_caller, 'missing repository dialog invocation')
        require(footer_calls == {'addAction', 'layoutActions'}, 'missing confirmation footer invocation')
        require(calibration_pair_caller, 'missing Calibration color-pair invocation')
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
                if contract == 'current' and owner == SELECTOR_SLOTS:
                    require(len(re.findall(r"name\s*: 'measure'\s+type\s*: '", classes[owner])) == 1, 'ambiguous selector measure')
                if owner == WINDOW and name == 'incidentDetailHeights':
                    require('PRIVATE' in flags, f'{owner} missing private instance {name}{sig}')
                if owner in CONTROL_SOURCES:
                    require('PUBLIC' in flags, f'{owner} missing virtual method {name}{sig}')
                if owner == ANCHORED_MENU:
                    require('PRIVATE' in flags and 'FINAL' in flags,
                            f'{owner} missing private final instance native {name}{sig}')
                if owner in SUPPLIER_OWNERS:
                    access = 'PRIVATE' if (owner, name) in PRIVATE_NATIVES else 'PUBLIC'
                    visible = set(flags) & {'PUBLIC', 'PRIVATE', 'PROTECTED'}
                    require(visible == {access} or (not visible and (
                            ((owner, name) == (HOME_RANGE, 'durationMaximum') and not external_maximum) or
                            (owner == SELECTION_COLORS and not external_colors))),
                            f'{owner} missing {access.lower()} native {name}{sig}')
                static = supplier_static(owner, name) or (owner in STATIC_OWNERS and name != '<init>') or (owner == LISTENER and name == 'applyRadioState')
                require(match and ('STATIC' in flags) == static and ('NATIVE' in flags) == native
                        and (owner == TRIM_METRICS or ('ABSTRACT' in flags) == (owner == BINDER))
                        and (owner not in (ABOUT_ROW, ROW_RIPPLE, BINDER, TRIM_METRICS, RANGE_VIEW_SLOTS, SUPPLIER_RENAME, SUMMARY_PLANE, TRIM_BUTTONS, SELECTOR_SLOTS, TEXT_PORT, SWITCH_PORT, CLEARANCE_PORT, BUTTON_PORT) or 'PUBLIC' in flags), f'{owner} missing or incompatible method {name}{sig}')

    if contract == 'current':
        require(re.search(r"name\s*: 'repositoryPalette'\s+type\s*: '" + re.escape(ABOUT_PALETTE) +
                          r"'\s+access\s*: 0x[0-9a-fA-F]+ \(PRIVATE\)", classes[ABOUT_ROUTE]),
                'missing AboutRoute palette instance lookup')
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
        require(glyph_caller, 'missing external Library glyph alignment invocation')
        require(silence_caller, 'missing external silence FFT invocation')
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
    if contract == 'current':
        require('Java_' + RENDERER[1:-1].replace('/', '_') + '_nativePresent' not in defined, 'retired renderer capture presentation export')
        require(b'incidentDetailHeights\0' not in data, 'retired incidentDetailHeights lookup')
        require(b'captureControlInputs\0' not in data, 'retired window capture callback lookup')
        require(SETTINGS_SELECTORS[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete app selector lookup')
        require(OLD_TRIM_BUTTONS[1:-1].encode() + b'\0' not in data, f'{abi}: obsolete trim footer class lookup')
        if library != RENDERER_LIB:
            require(TRIM_BUTTONS[1:-1].encode() + b'\0' not in data, f'{abi}: trim footer class lookup outside renderer')
    if contract == 'current' and library == MOVE_LIB:
        require(all(value.encode() + b'\0' in data for value in ('repositoryPalette', ABOUT_PALETTE)),
                f'{abi}: missing AboutRoute palette lookup')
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
            require(b'libraryTrimMetrics\0' not in data, f'{abi}: obsolete trim callback lookup')
            require('Java_app_smallthingz_nativecomponents_reverb_LibraryWindowBridge_present' not in defined,
                    f'{abi}: obsolete library presentation export')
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
                if base == 'reverb_paint_spinner_pose10_v1':
                    require(lib == MOVE_LIB and section.isdecimal() and visibility == 'HIDDEN',
                            f'{origin}: private painter crosses library boundary')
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
        if contract == 'current':
            require(lib != MOVE_LIB, f'{abi}: renderer bootstrap depends on core')
        seen.add(lib)
        for dependency in edges[lib]:
            name = dependency.rsplit('/', 1)[-1]
            if name in aliases:
                pending.append(aliases[name])

    if contract == 'current':
        # Core-only/service startup must not acquire a renderer via a packaged helper.
        pending = [MOVE_LIB]
        seen = set()
        while pending:
            lib = pending.pop()
            if lib in seen:
                continue
            require(lib not in (RENDERER_LIB, SURFACE_LIB), f'{abi}: core bootstrap depends on renderer')
            seen.add(lib)
            for dependency in edges.get(lib, ()):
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



def check_compression_text_surface(inputs, root):
    base = root / SUPPLIER_ROOT
    java = base / 'java' / SUPPLIER[1:-1]
    material = java / 'ReverbMaterialBinding.java'
    require({p for p in inputs if p.stem == 'ReverbMaterialBinding'} == {material}, 'missing or shadowed compression text surface')
    compact = lambda p: re.sub(r'\s+', '', re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', p.read_text()))
    paint = compact(material)
    face = compact(base / 'kotlin' / SUPPLIER[1:-1] / 'CompressionSliderFace.kt')
    slot = compact(base / 'kotlin' / SUPPLIER[1:-1] / 'NativeSettingsCompressionSlot.kt')
    window = compact(root / 'app/src/nativeAndroid/java/app/smallthingz/reverb/NativeReverbWindow.kt')
    native = compact(root / RENDERER_SRC / 'window.rs')
    exports = (root / RENDERER_SRC / 'lib.rs').read_text()
    check_supplier_source((java / 'RendererBridge.java').read_text(), RENDERER)
    check_rust_signatures(exports, RENDERER, CURRENT_METHODS)
    require('return!retired&&parent.getParent()==layers&&fields.getParent()==layers&&layers.getParent()==layersParent&&root.getParent()==parent&&parent.getChildAt(0)==root&&' in paint and
            'plane.getParent()==root&&root.getChildAt(0)==plane&&group.getParent()==plane&&plane.getChildAt(slot)==group' in paint and
            'if(clip==null||endpoint.getParent()!=face||face.getParent()!=clip||clip.getParent()!=fields||!current()||(preferred>>>24)!=255||!(group.getBackground()instanceofReverbMaterialBinding))returnpreferred;' in paint and
            'applied.getDrawable(0)!=applied.solid||applied.getDrawable(1)!=applied.texture' in paint and
            'solid.getColors()!=null||solid.getAlpha()!=255||solid.getColorFilter()!=null' in paint and
            'paint.getShader()!=applied.textureShader||applied.textureShader==null' in paint and
            'intfill=colors.getColorForState(solid.getState(),colors.getDefaultColor());if((fill>>>24)!=255)returnpreferred;' in paint and
            'lastAlpha!=alpha||lastInk!=preferred' in paint and
            'intnext=(int)NativeSurfaceMaterial.pageInk(fill,alpha,preferred);' in paint,
            'disconnected compression text surface applied paint')
    require('valraw=endpointInkvalink=if(surfaceInkAdmitted)textSurface?.ink(raw,this,this@CompressionSliderFace,surfaceClip)?:rawelseraw' in face and
            'if(currentTextColor!=ink)setTextColor(ink)super.onDraw(canvas)' in face and
            'if(boundPalette&&!surfaceInkAdmitted){surfaceInkAdmitted=truefaster.invalidate()smaller.invalidate()}boundPalette=true' in face and
            'if(textSurface!==next)textSurface?.retire()textSurface=nextsurfaceClip=if(next==null)nullelseparentas?ViewGroupfaster.invalidate()smaller.invalidate()' in face and
            'nextPlacement()retireTextSurface()slider?.bindTextSurface(null)' in slot and
            'valattempt=nextPlacement()retireTextSurface()pendingTextSurface=textSurface' in slot and
            'if(placement==attempt&&slider===face&&published===item)face.bindTextSurface(textSurface)' in slot and
            'pendingTextSurface?.retire()pendingTextSurface=null' in slot and
            'if(placement!=attempt){it.close();returnnull}slider=it' in slot and
            'retireTextSurface()releaseFace()' in slot and
             'placeRow(layer,item,geometry,at,dark,admitted,alpha,textSurface,0,0)' in slot and
             'check(clip?.parent?.let{it!==layer}!=true)' in slot and
             'valleft=Math.subtractExact(geometry[at+1],originX)valtop=Math.subtractExact(geometry[at+2],originY)' in slot and
             'returnif(placement==attempt&&clip===wrapper&&slider===face&&published===item&&wrapper.parent===layer&&face.parent===wrapper)wrapperelsenull' in slot,
            'disconnected compression text surface label lifetime')
    require('self.compression_surface.borrow_mut().take();self.callbacks.rows_committed.set(false);' in native and
            'self.tokens.get(w.index)!=Some(&w.token)||!env.is_same_object(output,w.output.as_obj())?' in native and
            '!Rc::ptr_eq(&w.page,&self.page)' in native and
            'compression_group=Some((index,groups.len()-1));' in native and
            'if!ambiguous_compression&&!recording_layout.as_ref().is_some_and(|(_,_,owned)|compression_group.is_some_and(|(_,slot)|slot==*owned)){'  in native and
            '!parent.is_null()&&env.is_same_object(&content_parent,self.backdrop.as_obj())?&&env.is_same_object(&fields_parent,self.backdrop.as_obj())?' in native and
            'output:env.new_global_ref(&output)?,surface' in native and
            'self.callbacks.rows_committed.set(true);*self.recording_section.borrow_mut()=prepared_recording_section;*self.compression_surface.borrow_mut()=prepared_compression;Ok(output)' in native and
            native.index('output:env.new_global_ref(&output)?') < native.index('output.set_region(env,0,&geometry)?') and
            'try{compressionSlot.clearTextSurface()if(hadTrimKeys)' in window and
            'valtextSurface=RendererBridge.compressionTextSurface(filledHandle,geometry,geometry[offset])' in window and
            'fieldsHost!==savedFields||contentHost!==filledContent||surface!==filledLayers' in window and
            'textSurface?.retire()return}compressionSlot.place(checkNotNull(savedFields)' in window,
            'disconnected compression text surface presentation identity')
    keep = (root / 'native-components/platform/android/consumer-rules.pro').read_text()
    require('-keep class app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding$TextSurface {' in keep and
            'public <init>(android.view.ViewGroup, android.view.ViewGroup, android.view.ViewGroup, android.view.View, int, android.view.ViewGroup, android.view.ViewGroup);' in keep and
            'public boolean current();' in keep, 'disconnected compression text surface JNI keep')

    appearance = compact(root / RENDERER_SRC / 'appearance.rs')
    require('pubconstGROUP_RADIUS:f32=20.0;' in appearance and
            'pubconstRECORDING_GROUP_RADIUS:f32=16.0;' in appearance and
            'Self::RecordingGroup=>(theme.group,RECORDING_GROUP_RADIUS)' in appearance and
            'Self::RecordingGroup=>5' in appearance and
            'matches!(material,Material::Group|Material::RecordingGroup)' in appearance and
            'ifself.page.route=="settings"&&item.id=="audio.title"&&item.kind=="heading"{ifstd::mem::replace(&mutrecording_title_seen,true){recording_ambiguous=true;}ifscene.placements.get(ordinal+1).and_then(|&(i,_)|self.page.items.get(i)).is_some_and(recording_start){recording_pending=true;split_group=true;continue;}recording_ambiguous=true;}' in native and
            '(item.kind=="settings-dropdown"&&matches!(item.id.as_str(),"choice.channels"|"choice.sample"|"choice.rate"|"choice.source"|"choice.route"))||(item.id=="flac"&&item.kind=="toggle")' in native and
            'ifrecording_start(item){recording_group=Some(groups.len()-1);recording_members=Some(ordinal..ordinal);}' in native and
            'recording_group=Some(groups.len()-1);' in native and
            'letmaterial=ifrecording_group==Some(slot){Material::RecordingGroup}else{Material::Group};' in native and
            'intkind=applied.material>>>8;if((kind!=1&&kind!=5)||' in paint,
            'disconnected Recording group surface recipe or partition')

if __name__ == '__main__':
    try:
        main()
    except (KeyError, ValueError, OSError, BadZipFile, ET.ParseError) as error:
        sys.exit(str(error))
