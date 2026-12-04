#!/usr/bin/env python3
"""Check Reverb's production sources and the contents of a final universal Android APK."""
import argparse
from collections import Counter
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
    'nativePresent': '(J[BIIFZZF)[I',
    'nativeClose': '(J)V',
}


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


def check_sources(receipts, variant='release'):
    artifacts = set()
    sources = 0
    for suffix in ('Kotlin', 'JavaWithJavac'):
        task = f'compile{variant.capitalize()}{suffix}'
        receipt = receipts / f'executed-{task}.json'
        if not receipt.exists():
            receipt = receipts / f'configured-{task}.json'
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


def class_blocks(lines):
    descriptor = None
    body = []
    for line in lines:
        header = line.startswith("  Class descriptor") and re.fullmatch(r"  Class descriptor\s*: '([^']+)'\s*", line)
        if header:
            if descriptor:
                yield descriptor, ''.join(body)
            descriptor = header[1]
            body = []
        elif descriptor in (ACTIVITY, WINDOW, *BRIDGES) or ('invoke-' in line and WINDOW in line):
            body.append(line)
    require(descriptor, 'empty DEX class table')
    yield descriptor, ''.join(body)


def check_dex(blocks):
    classes = {}
    window_calls = set()
    call = re.compile(r'\|[0-9a-f]+: invoke-[^\n]+, ' + re.escape(WINDOW) + r'\.([^:]+):([^\s]+)')
    for descriptor, body in blocks:
        require(descriptor not in classes, f'duplicate DEX class {descriptor}')
        require(not descriptor.startswith('Lsmallthingz/ui/'), f'obsolete Kotlin UI class {descriptor}')
        classes[descriptor] = body if descriptor in (ACTIVITY, WINDOW, *BRIDGES) else ''
        window_calls.update(call.findall(body))
    require(any(name == '<init>' for name, _ in window_calls), 'missing invocation of native window constructor')
    for name, signature in WINDOW_METHODS.items():
        require((name, signature) in window_calls, f'missing invocation of {WINDOW}.{name}')
    require(APP + 'MainActivity;' in classes, 'missing MainActivity DEX definition')
    methods = {WINDOW: WINDOW_METHODS}
    for descriptor, (_, name, signature) in BRIDGES.items():
        methods[descriptor] = {name: signature}
    for descriptor, expected in methods.items():
        require(descriptor in classes, f'missing DEX definition {descriptor}')
        body = classes[descriptor]
        for name, signature in expected.items():
            method = re.search(r"name\s*: '" + name + r"'\s+type\s*: '" + re.escape(signature)
                               + r"'\s+access\s*: 0x[0-9a-fA-F]+ \(([^)]*)\)", body)
            require(method and 'NATIVE' in method[1].split() and 'STATIC' not in method[1].split(),
                    f'{descriptor} missing native instance method {name}{signature}')

    for descriptor, (interface, name, signature) in BRIDGES.items():
        body = classes[descriptor]
        require(re.search(r"^    #\d+\s*: '" + re.escape(interface) + "'$", body, re.M),
                f'{descriptor} missing interface {interface}')
        # Check the registered native call inside the framework callback.
        callback = name.removesuffix('WithToken')
        label = descriptor[1:-1].replace('/', '.') + '.' + callback + ':'
        block = re.search(r'\|\[[0-9a-f]+\] ' + re.escape(label)
                          + r'[^\n]*\n((?:[0-9a-f]+:[^\n]*\n)*)', body)
        target = f'{descriptor}.{name}:{signature}'
        require(block and re.search(r'\|[0-9a-f]+: invoke-[^\n]+, ' + re.escape(target), block[1]),
                f'{descriptor} missing invocation of {name} in {callback}')


def check_library(path, abi, ui):
    data = path.read_bytes()
    elf_class, machine = ABIS[abi]
    require(data[:6] == b'\x7fELF' + bytes((elf_class, 1)) and data[16:20] ==
            b'\x03\x00' + machine.to_bytes(2, 'little'), f'{abi}/{path.name}: wrong ELF type or ABI')
    symbols = run('readelf', '--wide', '--dyn-syms', path)
    defined = set(re.findall(r'\bFUNC\s+GLOBAL\s+DEFAULT\s+\d+\s+(\w+)$', symbols, re.M))
    if ui:
        for name in WINDOW_METHODS:
            symbol = 'Java_app_smallthingz_reverb_NativeReverbWindow_' + name
            require(symbol in defined, f'{abi}: missing JNI export {symbol}')
        for descriptor, (_, name, signature) in BRIDGES.items():
            class_name = descriptor[1:-1].replace('/', '.')
            for literal in (class_name, name, signature):
                require(literal.encode() + b'\0' in data,
                        f'{abi}: missing Rust bridge registration data {literal}')
    else:
        require('Java_app_smallthingz_reverb_NoReplaceMoveNative_renameNoReplace' in defined,
                f'{abi}: wrong file move library')


def check_reference(path, reference_libs, abi):
    # Use the trusted stripped link output supplied by the build owner. A stub
    # can reproduce an ELF's exports and JNI strings without mounting any Views.
    reference = reference_libs / abi / path.name
    require(reference.is_file(), f'missing reference library {reference}')
    require(path.read_bytes() == reference.read_bytes(),
            f'{abi}/{path.name} differs from the trusted native build')


def check_apk(apk, analyzer, dexdump, reference_libs=None):
    with ZipFile(apk) as archive, tempfile.TemporaryDirectory() as scratch:
        names = archive.namelist()
        require(all(count == 1 for count in Counter(names).values()), 'duplicate APK entries')
        check_manifest(run(analyzer, 'manifest', 'print', apk))
        libraries = {name for name in names if re.fullmatch(r'lib/[^/]+/[^/]+\.so', name)}
        require({name.split('/')[1] for name in libraries} == set(ABIS), 'unexpected or missing APK ABIs')
        for abi in ABIS:
            for library in ('libreverb_ui.so', 'libreverb_file_move.so'):
                name = f'lib/{abi}/{library}'
                require(name in libraries, f'missing {name}')
                path = Path(scratch) / library
                path.write_bytes(archive.read(name))
                if reference_libs is not None:
                    check_reference(path, reference_libs, abi)
                check_library(path, abi, library == 'libreverb_ui.so')
        dexes = [n for n in names if re.fullmatch(r'classes(?:[2-9]|[1-9]\d+)?\.dex', n)]
        require('classes.dex' in dexes, 'missing primary DEX')

        def dumps():
            for name in dexes:
                path = Path(scratch) / name
                path.write_bytes(archive.read(name))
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
        check_dex(dumps())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', nargs='?', type=Path)
    parser.add_argument('--source-only', action='store_true')
    parser.add_argument('--receipts', type=Path, help='qualification runner compiler and dependency receipt directory')
    parser.add_argument('--variant', choices=('debug', 'release'), default='release')
    parser.add_argument('--reference-libs', type=Path, metavar='DIR',
                        help='also compare packaged libraries byte-for-byte to trusted stripped DIR/<abi>/*.so')
    parser.add_argument('--apkanalyzer', default='apkanalyzer')
    parser.add_argument('--dexdump', default='dexdump')
    args = parser.parse_args()
    if args.source_only == bool(args.apk):
        parser.error('provide an APK or --source-only')
    if args.source_only and args.receipts is None:
        parser.error('--source-only needs --receipts from the qualification runner')
    if args.receipts is not None:
        check_sources(args.receipts, args.variant)
    if args.apk:
        check_apk(args.apk, args.apkanalyzer, args.dexdump, args.reference_libs)
    print('Native boundary check passed.')


if __name__ == '__main__':
    try:
        main()
    except (KeyError, ValueError, OSError, BadZipFile, ET.ParseError) as error:
        sys.exit(str(error))
