#!/usr/bin/env python3
"""Inventory ordinary Debug/Release migration debt; not an APK provenance attestation.

No build is invoked. --receipts reads executed compiler task inputFiles JSON (both
tasks, absolute paths in this checkout); --apk uses SDK dexdump on each classes*.dex.
Use --details for paths, DEX definitions and named JNI implementation candidates.
Exit 1: known debt; 2: incomplete evidence or invalid input. Never equate an empty
source scan, package prefix, source symbol or optimized APK with a completed port.
"""
import argparse
import collections
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MANAGED = {'.kt', '.java'}
PACKAGE = r'[\w$]+(?:\.[\w$]+)*'


def files(root):
    return {p for p in root.rglob('*') if p.suffix in MANAGED and p.is_file()}


def source_model(root, variant):
    """Mirror native-core.gradle's relative Kotlin excludes, not a recursive app scan."""
    app = root / 'app'
    core = (root / 'scripts/native-core.gradle').read_text()
    gradle = (app / 'build.gradle').read_text()
    originals = app / 'src/main/java'
    adapters = app / 'src/nativeAndroid/java'
    platform = root / 'native-components/platform/android'
    retained = re.search(r"def retained = '''(.*?)'''\.trim\(\)\.readLines", core, re.S)
    choices = re.search(r'def choiceSources = \[([^\]]*)\]', core)
    if not retained or not choices or 'main.kotlin.exclude((excluded + otherComponentSources)' not in core:
        raise ValueError('unsupported source selection; use executed receipts')
    keep = {'app/smallthingz/reverb/' + s + '.kt' for s in retained[1].split()}
    choice = set(re.findall(r"'([^']+)'", choices[1]))
    excluded = {p.relative_to(originals).as_posix() for p in files(originals)} - keep
    excluded |= {p.relative_to(platform).as_posix() for p in files(platform)} - choice
    selected = set()
    variables = {'componentAndroid': platform}
    for name, val in re.findall(r"def (\w+) = rootProject.file\('([^']+)'\)", core):
        variables[name] = root / val
    for lang, ext in [('java', '.java'), ('kotlin', '.kt')]:
        roots = re.search(r'main\.' + lang + r'\.setSrcDirs\(\[([^\]]*)\]\)', core)
        if not roots:
            raise ValueError('unsupported main.' + lang + ' roots; use executed receipts')
        for item in map(str.strip, roots[1].split(',')):
            project_file = re.fullmatch(r"rootProject\.file\('([^']+)'\)", item)
            if project_file:
                directory = root / project_file[1]
            elif re.fullmatch(r"'[^']+'", item):
                directory = app / item[1:-1]
            else:
                directory = variables[item]
            selected.update(p for p in files(directory) if p.suffix == ext and
                            (ext == '.java' or p.relative_to(directory).as_posix() not in excluded))
        directories = [app / 'src' / variant / lang]
        if lang == 'kotlin':
            directories.append(app / 'src' / variant / 'java')
        for path in re.findall(rf"{variant}\.{lang}\.srcDir '([^']+)'", gradle):
            directories.append(app / path)
        for path in re.findall(rf"^\s*{variant}\.{lang}\.srcDir rootProject\.file\('([^']+)'\)\s*$", gradle, re.M):
            directories.append(root / path)
        for directory in directories:
            selected.update(p for p in files(directory) if p.suffix == ext)
    return {p.resolve() for p in selected}


def receipt_inputs(root, receipts, variant):
    selected = set()
    for suffix in ('Kotlin', 'JavaWithJavac'):
        task = f'compile{variant.capitalize()}{suffix}'
        data = json.loads((receipts / f'executed-{task}.json').read_text())
        if data['task'] != ':app:' + task or not isinstance(data['inputFiles'], list):
            raise ValueError('invalid executed task receipt: ' + task)
        for name in data['inputFiles']:
            p = Path(name)
            if p.suffix in MANAGED:
                if not p.is_absolute() or not p.is_file() or not p.resolve().is_relative_to(root):
                    raise ValueError(f'stale or external compiler source: {p}')
                selected.add(p.resolve())
    return selected


def lexical(text):
    # Mask literals before comments: a URL must not eat a declaration on the same line.
    return re.sub(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\\n])\'|//[^\n]*|/\*[\s\S]*?\*/',
                  lambda m: ' ' if m[0].startswith('/') else ' LITERAL ', text)


def declarations_only(code):
    """Deliberately narrow; other legitimate glue requires review, never silent allowance."""
    ident = r'[A-Za-z_$][\w$]*'
    shell = re.fullmatch(r'\s*package\s+' + PACKAGE + r'\s*;\s*(?:import\s+[\w.*]+\s*;\s*)*'
                         r'(?:@Keep\s+)?(?:public\s+)?(?:final\s+)?class\s+(' + ident + r')\s*\{(.*)\}\s*',
                         code, re.S)
    if not shell:
        return False
    body = re.sub(r'\bprivate\s+' + re.escape(shell[1]) + r'\s*\(\s*\)\s*\{\s*\}', '', shell[2])
    method = (r'\s*(?:@Keep\s+)?(?:(?:public|private|protected|static|final)\s+)*native\s+'
              r'[\w.$\[\]]+\s+' + ident + r'\s*\([\w.$\[\],\s]*\)\s*;')
    return bool(re.fullmatch('(?:' + method + r')+\s*', body))


def source_row(path, root):
    name = path.relative_to(root).as_posix()
    code = lexical(path.read_text())
    pkg = re.search(r'\bpackage\s+(' + PACKAGE + ')', code)
    native = re.findall(r'\bexternal\s+fun\s+(\w+)|\bnative\s+[\w.$\[\]]+\s+(\w+)\s*\(', code)
    if name.startswith(('native-components/', 'native-ui/')):
        role = 'supplier-declarations' if path.suffix == '.java' and declarations_only(code) else 'supplier-managed-review'
    elif name.startswith('app/build/generated/'):
        role = 'generated-review'
    elif re.match(r'app/src/(?:test[^/]*|androidTest[^/]*|reference[^/]*|reliability|currentUiSmoke)/', name):
        role = 'nonproduction-input-review'
    elif name.startswith('app/src/'):
        role = 'app-managed'
    else:
        role = 'unknown-review'
    # Deliberately detect modifier tokens as well as familiar method spellings:
    # Kotlin external properties and generic Java native return types are JNI too.
    keyword = 'external' if path.suffix == '.kt' else 'native'
    native_tokens = len(re.findall(r'\b' + keyword + r'\b', code))
    load_api = r'\b(?:System|Runtime\s*\.\s*getRuntime\s*\(\s*\))\s*\.\s*(?:loadLibrary|load)\b'
    return dict(path=name, role=role, package=pkg[1] if pkg else '', native_methods=[a or b for a, b in native],
                native_modifier_tokens=native_tokens, direct_vm_load_references=len(re.findall(load_api, code)))


def exports(root):
    # Source candidates only: cfg, macros, CMake selection and ELF visibility are not resolved.
    out = {}
    for base in ('app/src/main/cpp', 'app/src/main/rust', 'native-components/app/reverb',
                 'native-components/platform/android', 'native-ui/crates'):
        for p in (root / base).rglob('*'):
            if p.suffix not in {'.rs', '.cpp', '.cc', '.c'}:
                continue
            names = re.findall(r'\b(Java_[\w]+)\s*(?:<[^>]*>)?\s*\(', lexical(p.read_text()))
            if names:
                out[p.relative_to(root).as_posix()] = sorted(set(names))
    return out


def dex_classes(apk, dexdump):
    """Read class definitions, not string pool references or filenames."""
    classes = {}
    with zipfile.ZipFile(apk) as z, tempfile.TemporaryDirectory() as scratch:
        dex = [n for n in z.namelist() if re.fullmatch(r'classes(?:[2-9]|[1-9]\d+)?\.dex', n)]
        if 'classes.dex' not in dex or len(set(dex)) != len(dex):
            raise ValueError('missing or duplicate APK DEX')
        for n in sorted(dex):
            p = Path(scratch) / 'input.dex'
            with z.open(n) as src, p.open('wb') as dst:
                shutil.copyfileobj(src, dst, 128 * 1024)
            # dexdump text can dwarf the entire APK. Read definitions as they arrive;
            # a failed process must still invalidate even plausible partial output.
            count = len(classes)
            with subprocess.Popen([dexdump, str(p)], stdout=subprocess.PIPE) as proc, proc.stdout as lines:
                for line in lines:
                    m = re.fullmatch(rb"  Class descriptor\s*: '(L[^']+;)'\s*", line)
                    if not m:
                        continue
                    name = m[1].decode('utf-8')
                    if name in classes:
                        raise ValueError('duplicate class: ' + name)
                    classes[name] = n
                status = proc.wait()
                if status:
                    raise subprocess.CalledProcessError(status, proc.args)
            if len(classes) == count:
                raise ValueError(f'{n}: no class definitions')
    return classes


def jni_owner(symbol):
    # Short and overloaded names: escape sequences belong to an identifier,
    # while the last unescaped "_" before the argument suffix separates method.
    parts = []
    word = ''
    tail = symbol.removeprefix('Java_')
    i = 0
    while i < len(tail):
        if tail[i] != '_':
            word += tail[i]
            i += 1
            continue
        escape = re.match(r'_(?:[123]|0[0-9a-fA-F]{4})', tail[i:])
        if escape:
            key = escape[0][1:]
            word += {'1': '_', '2': ';', '3': '['}[key] if len(key) == 1 else chr(int(key[1:], 16))
            i += len(escape[0])
        elif tail.startswith('__', i):
            break
        else:
            parts.append(word)
            word = ''
            i += 1
    return 'L' + '/'.join(parts) + ';'


def dex_group(descriptor):
    # Names are evidence of a packaged class definition, not source attribution.
    if descriptor.startswith('Lapp/smallthingz/reverb/'):
        return 'app-namespace'
    if descriptor.startswith(('Lapp/smallthingz/nativecomponents/', 'Lorg/smallthingz/ui/', 'Lsmallthingz/ui/')):
        return 'supplier-namespace'
    return 'other-namespace'


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--variant', choices=('debug', 'release'), default='release')
    parser.add_argument('--receipts', type=Path)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--dexdump', default='dexdump')
    parser.add_argument('--details', action='store_true')
    args = parser.parse_args()
    sources = (receipt_inputs(ROOT, args.receipts, args.variant) if args.receipts else
               source_model(ROOT, args.variant))
    rows = [source_row(p, ROOT) for p in sorted(sources)]
    counts = collections.Counter(r['role'] for r in rows)
    symbols = exports(ROOT)
    dex = dex_classes(args.apk, args.dexdump) if args.apk else {}
    packages = {'app.smallthingz.reverb', 'app.smallthingz.nativecomponents', 'org.smallthingz.ui',
                'smallthingz.ui'} | {r['package'] for r in rows if r['package']}
    related = sorted(d for d in dex if any(d.startswith('L' + pkg.replace('.', '/') + '/') for pkg in packages))
    owners = sorted({jni_owner(name) for names in symbols.values() for name in names})
    bridge = ROOT / 'native-components/app/reverb/android/java'
    unselected = sorted(str(p.relative_to(ROOT)) for p in files(bridge) - sources)
    dex_groups = collections.Counter(dex_group(d) for d in dex)
    debt = counts['app-managed'] + counts['supplier-managed-review'] + counts['unknown-review'] + counts['nonproduction-input-review']
    report = dict(variant=args.variant, source_basis='executed task inputs' if args.receipts else 'modeled AGP sources',
                  sources=len(rows), roles=counts, supplier_bridge_files_not_selected=len(unselected),
                  app_native_modifier_tokens=sum(r['native_modifier_tokens'] for r in rows if r['role']=='app-managed'),
                  app_direct_vm_load_references=sum(r['direct_vm_load_references'] for r in rows if r['role']=='app-managed'),
                  named_jni_candidate_owners=len(owners),
                  candidate_owners_defined_in_dex=sum(o in dex for o in owners) if args.apk else None, named_jni_source_candidates=sum(map(len, symbols.values())),
                  dex_definitions=len(dex) if args.apk else None, dex_related_namespace=len(related) if args.apk else None,
                  dex_namespace_groups=dict(dex_groups) if args.apk else None,
                  status='BLOCKED' if debt else 'INCOMPLETE',
                  gaps=['APK/source provenance and variant linkage not attested; names are not build ownership',
                        'no ELF/ABI linkage proof; generated classes and other namespaces need attribution'])
    if not args.receipts:
        report['gaps'].append('no executed compiler inputs; static model does not evaluate Gradle')
    if not args.apk:
        report['gaps'].append('no APK DEX evidence')
    if args.details:
        report.update(source_files=rows, named_jni_by_file=symbols, dex_by_class=dex, related_descriptors=related,
                      jni_candidate_owners=owners, supplier_bridge_paths_not_selected=unselected)
    print(json.dumps(report, indent=2))
    return 1 if debt else 2


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError, zipfile.BadZipFile) as e:
        print('audit incomplete:', e, file=sys.stderr)
        sys.exit(2)
