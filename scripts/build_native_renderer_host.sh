#!/usr/bin/env bash
# Linux JVM qualification only; never used by the Android link.
set -euo pipefail
export LC_ALL=C
if [[ ( ${1:-} != --output-dir && ${1:-} != --verify-dir ) || -z ${2:-} || $# -gt 3 || ($# == 3 && $3 != --fine-seek-host-probes) ]]; then
    echo "usage: $0 {--output-dir|--verify-dir} DIR [--fine-seek-host-probes]" >&2
    exit 2
fi
root=$(cd -- "$(dirname -- "$0")/.." && pwd)
export GIT_OPTIONAL_LOCKS=0
features=linux-jvm-host
[[ $# == 2 ]] || features+=,fine-seek-host-probes
renderer=libreverb_ui.so
material=libsmallthingz_ui_jni.so

# Dirty developer builds are usable locally but not reusable capture evidence.
capture() {
    python3 - "$root" <<'PY'
import json, subprocess, sys
from pathlib import Path
root = Path(sys.argv[1])
def git(repo,*args):
    return subprocess.check_output(['git','-C',repo,*args])
record = {}
for sub in ('.','native-components','native-ui'):
    repo = root/sub
    head = git(repo,'rev-parse','HEAD').decode().strip()
    clean = not git(repo,'status','--porcelain','--untracked-files=normal','--ignore-submodules=none')
    pinned = sub == '.' or git(root,'rev-parse','HEAD:'+sub).decode().strip() == head
    record[sub] = dict(head=head, clean=clean, pinned=pinned)
print(json.dumps(record,sort_keys=True))
PY
}
check_libraries() {
python3 - "$root" "$stage" "$features" <<'PY'
import re, runpy, subprocess, sys
from collections import Counter
from pathlib import Path
g = runpy.run_path(sys.argv[1] + '/scripts/check_native_apk.py')
tables, _ = g['contract_tables']('current')
stage = Path(sys.argv[2])
renderer, material = g['RENDERER_LIB'], g['SURFACE_LIB']
api = g['SURFACE_C_API']
probes = {'Java_app_smallthingz_reverb_NativeFineSeek' + cls + '_' + m
          for cls, methods in [('Probe', ('geometry','sampleHorizontal')),
                               ('PhaseProbe', ('arm','read','snapshot','clear'))] for m in methods}
for lib in (renderer, material):
    with (stage/lib).open('rb') as f, open('/proc/self/exe','rb') as process:
        elf, native = f.read(20), process.read(20)
    if elf[:6] != native[:6] or elf[16:18] != (3).to_bytes(2,sys.byteorder) or elf[18:20] != native[18:20]:
        sys.exit(f'{lib}: not a native Linux shared ELF')
    want = {'Java_' + owner[1:-1].replace('/', '_') + '_' + m
            for owner in g['library_owners'](lib,'current') for m in tables[owner]}
    if lib == renderer:
        want |= api
        if 'fine-seek-host-probes' in sys.argv[3].split(','):
            want |= probes
    report = subprocess.check_output(['readelf','-Wd','--dyn-syms',stage/lib], text=True)
    got, imports = Counter(), Counter()
    for line in report.splitlines():
        row = line.split()
        if len(row) < 8 or not row[0].endswith(':') or not row[7].startswith(('Java_', 'stui_')):
            continue
        kind, bind, vis, sec, name = row[3:8]
        if sec == 'UND' and name in api and (kind,bind,vis) in (
                ('FUNC','GLOBAL','DEFAULT'),('NOTYPE','GLOBAL','DEFAULT')):
            imports[name] += 1
        elif sec.isdecimal() and (kind,bind,vis) == ('FUNC','GLOBAL','DEFAULT'):
            got[name] += 1
        else:
            sys.exit(f'{lib}: invalid dynamic symbol: {line}')
    needed = Counter(api if lib == material else ())
    if got != Counter(want) or imports != needed:
        sys.exit(f'{lib}: missing={Counter(want)-got} extra={got-Counter(want)} imports={imports} expected={needed}')
    tags = lambda pattern: re.findall(r'\((?:' + pattern + r')\)[^\n]*\[([^\]]*)\]', report)
    if tags('SONAME') != [lib]:
        sys.exit(f'{lib}: invalid SONAME')
    edges = tags('NEEDED')
    if lib == material and (edges.count(renderer) != 1 or tags('RPATH|RUNPATH') != ['$ORIGIN']):
        sys.exit(f'{material}: missing renderer dependency or sibling search path')
    if lib == renderer and material in edges:
        sys.exit('renderer must not depend on material shim')
    print(f'{lib}: {sum(n for k,n in got.items() if k.startswith("Java_"))} JNI definitions; {len(imports)} material imports')
PY
}
receipt() {
python3 - "$stage" "$features" "$host" "$1" "$renderer" "$material" <<'PY'
import hashlib, json, sys
from pathlib import Path
stage = Path(sys.argv[1])
sources = json.loads(sys.argv[4])
def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1<<20), b''):
            h.update(chunk)
    return h.hexdigest()
record = dict(schema=1, target=sys.argv[3], features=sys.argv[2].split(','),
              sources=sources, reusable=all(v['clean'] and v['pinned'] for v in sources.values()),
              sha256={lib:digest(stage/lib) for lib in sys.argv[5:]})
print(json.dumps(record,sort_keys=True))
PY
}
if [[ $1 == --verify-dir ]]; then
    [[ $(uname -s) == Linux ]] || { echo "expected Linux host" >&2; exit 1; }
    host="$(uname -m)-unknown-linux-gnu"
    stage=$(cd -- "$2" && pwd)
    for f in renderer-host.json "$renderer" "$material"; do
        [[ -f $stage/$f && ! -L $stage/$f ]] || { echo "expected regular non-symlink $stage/$f" >&2; exit 1; }
    done
    state=$(capture)
    expected=$(receipt "$state")
    python3 - "$stage/renderer-host.json" "$expected" <<'PY'
import json, sys
from pathlib import Path
def unique(pairs):
    if len(dict(pairs)) != len(pairs):
        sys.exit('duplicate producer receipt key')
    return dict(pairs)
actual = json.loads(Path(sys.argv[1]).read_text(),object_pairs_hook=unique)
expected = json.loads(sys.argv[2])
if not expected['reusable']:
    sys.exit('reuse requires three clean current source HEADs and matching supplier gitlinks')
if json.dumps(actual,sort_keys=True) != json.dumps(expected,sort_keys=True):
    sys.exit('producer receipt mismatch: schema, sources, target, features, or artifact hashes')
PY
    check_libraries
    [[ $(capture) == "$state" ]] || { echo "sources changed during verification" >&2; exit 1; }
    exit 0
fi
: "${JAVA_HOME:?set JAVA_HOME to a Linux JDK}"
manifest=$root/app/src/main/rust/reverb-ui/Cargo.toml
cargo=${CARGO:-cargo}
host=$("${RUSTC:-rustc}" -vV | sed -n 's/^host: //p')
[[ $(uname -s) == Linux && $host == "$(uname -m)-unknown-linux-gnu" ]] || { echo "need native GNU/Linux toolchain" >&2; exit 1; }
mkdir -p -- "$2"
out=$(cd -- "$2" && pwd)
stage=$(mktemp -d "$out/.renderer.XXXXXXXX")
trap 'rm -r -- "$stage"' EXIT
trap 'exit 1' HUP INT TERM
capture > "$stage/source.json"
# Apply the production material C visibility boundary at the final rustc cdylib
# link. Keep *all* Java names visible so a stale owner is an error, not hidden.
python3 - "$root" "$stage" <<'PY'
import runpy, sys
from pathlib import Path
g = runpy.run_path(sys.argv[1] + '/scripts/check_native_apk.py')
Path(sys.argv[2], 'exports.map').write_text('{ global: Java_*; ' +
    '; '.join(sorted(g['SURFACE_C_API'])) + '; local: *; };\n')
PY
cat > "$stage/link" <<'LINK'
#!/usr/bin/env bash
set -euo pipefail
args=("$@")
found=0
for i in "${!args[@]}"; do
    if [[ ${args[i]} == -Wl,--version-script=* ]]; then
        args[i]="-Wl,--version-script=$(dirname -- "$0")/exports.map"
        ((++found))
    fi
done
[[ $found == 1 ]] || { echo "expected rustc's single cdylib export map; got $found" >&2; exit 1; }
exec "${CC:-cc}" "${args[@]}"
LINK
chmod +x "$stage/link"
# A private target avoids relinking against another checkout's cached objects.
"$cargo" rustc --frozen --release --lib --jobs 1 --manifest-path "$manifest" \
    --target "$host" --target-dir "$stage/target" --features "$features" \
    --crate-type cdylib --message-format=json-render-diagnostics -- \
    -C linker-flavor=gcc -C "linker=$stage/link" -C "link-arg=-Wl,-soname,$renderer" > "$stage/artifacts"
python3 - "$manifest" "$stage" "$renderer" <<'PY'
import json, sys
from pathlib import Path
manifest, stage, lib = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
paths = [Path(p) for line in (stage/'artifacts').open() if (r := json.loads(line))['reason'] == 'compiler-artifact'
         and Path(r['manifest_path']) == manifest and r['target']['name'] == 'reverb_ui'
         for p in r['filenames'] if Path(p).name == lib]
if len(paths) != 1 or not paths[0].resolve().is_relative_to(stage/'target'):
    sys.exit(f'unexpected renderer artifacts: {paths}')
paths[0].rename(stage/lib)
PY
"${CXX:-c++}" -O2 -fPIC -fvisibility=hidden -fno-exceptions -fno-rtti -shared \
    "-I$JAVA_HOME/include" "-I$JAVA_HOME/include/linux" "-I$root/native-components/platform/common/include" \
    "$root/native-components/platform/android/surface_material.cpp" "-L$stage" \
    "-Wl,-soname,$material" '-Wl,-rpath,$ORIGIN' -Wl,-z,defs "-l:$renderer" -o "$stage/$material"

check_libraries
capture > "$stage/source-after.json"
cmp "$stage/source.json" "$stage/source-after.json"
receipt "$(cat "$stage/source.json")" > "$stage/renderer-host.json"
for lib in "$renderer" "$material" renderer-host.json; do mv -fT -- "$stage/$lib" "$out/$lib"; done
