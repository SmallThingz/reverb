#!/usr/bin/env bash
# Run the unmodified Reverb API contract against the standalone historical Android library.
set -euo pipefail
if [[ $# != 2 ]]; then
    echo "Usage: $0 HISTORICAL_NATIVE_UI_GIT_REPOSITORY RESULTS_DIRECTORY" >&2
    exit 2
fi
here=$(cd -- "$(dirname -- "$0")" && pwd)
pin=c337da027e385bfa3d42523c822d0a35b3f414a0
spec=NativeSliderContinuousContractTest.kt
selector=app.smallthingz.reverb.nativeui.NativeSliderContinuousContractTest
source_hash=52ad5126c2321b5590a8882679a5722a423d6a879c437ab18318e9a329a8b5a7
# Read local objects only, including when the source is a partial clone.
export GIT_NO_LAZY_FETCH=1
if ! git -C "$1" cat-file -e "$pin^{commit}"; then
    echo "The source repository must contain the Kotlin native-ui commit $pin pinned by Reverb 142bae74." >&2
    exit 1
fi
(cd "$here" && echo "$source_hash  $spec" | sha256sum -c -)
results=$(realpath -m -- "$2")
protect_source() {
    local protected
    protected=$(realpath -m -- "$1")
    case "$results/" in
        "$protected/"*) echo "Use a results directory outside $protected" >&2; exit 2 ;;
    esac
}
if checkout=$(git -C "$1" rev-parse --show-toplevel 2>/dev/null); then
    protect_source "$checkout"
fi
superproject=$(git -C "$1" rev-parse --show-superproject-working-tree)
if [[ -n $superproject ]]; then protect_source "$superproject"; fi
protect_source "$(git -C "$1" rev-parse --path-format=absolute --git-common-dir)"
while IFS= read -r -d '' field; do
    if [[ $field == "worktree "* ]]; then protect_source "${field#worktree }"; fi
done < <(git -C "$1" worktree list --porcelain -z)
mkdir -p -- "$results"
scratch=$(mktemp -d "$results/slider-reference.XXXXXXXX")
git -C "$1" archive "$pin" | tar -x -C "$scratch"
fixture="$scratch/src/test/kotlin/app/smallthingz/reverb/nativeui"
mkdir -p "$fixture"
cp "$here/$spec" "$fixture/$spec"
# The wrapper, Android tools, Gradle workers and Robolectric ordinarily cache outside the project.
# The runner may supply GRADLE_RO_DEP_CACHE for read-only dependency reuse.
export GRADLE_USER_HOME="$scratch/.gradle-user"
export ANDROID_USER_HOME="$scratch/.android"
export TMPDIR="$scratch/.tmp"
export XDG_CACHE_HOME="$scratch/.cache"
export XDG_CONFIG_HOME="$scratch/.config"
export XDG_DATA_HOME="$scratch/.local/share"
export XDG_STATE_HOME="$scratch/.local/state"
mkdir -p -- "$TMPDIR" "$scratch/.jvm-user"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -XX:-UsePerfData \"-Duser.home=$scratch/.jvm-user\" \"-Djava.io.tmpdir=$TMPDIR\""
(cd "$scratch" && ./gradlew --no-daemon -Pkotlin.compiler.execution.strategy=in-process \
    -Pandroid.builder.sdkDownload=false testDebugUnitTest --tests "$selector")
report="$scratch/build/test-results/testDebugUnitTest/TEST-$selector.xml"
python3 - "$report" <<'PY'
import sys
import xml.etree.ElementTree as ET

suite = ET.parse(sys.argv[1]).getroot()
cases = suite.findall("testcase")
expected = {
    "authoritativeFractionalRebindDuringHeldKeySupersedesUserCommit",
    "rejectedNonfiniteBindsPreserveHeldUserDraftAndCommit",
    "accessibilityScrollUsesFractionalRangeAndStopsAtBounds",
}
if len(cases) != len(expected) or {case.get("name") for case in cases} != expected:
    raise SystemExit("Missing or unexpected slider reference case in " + sys.argv[1])
if any(case.find(tag) is not None for case in cases for tag in ("skipped", "error", "failure")):
    raise SystemExit("A historical slider reference case did not pass")
print("Three historical slider reference cases passed:", sys.argv[1])
PY
