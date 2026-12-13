#!/usr/bin/env python3
"""Read-only Reverb QA endpoint sampler. Nothing is installed or started."""
import argparse
import json
import os
from pathlib import Path
import shlex
import subprocess
import time

PKG = "app.smallthingz.reverb.reliability"


def parse_stat(line):
    # Linux task comm can contain whitespace and right parentheses.
    tail = line.rsplit(")", 1)[1].split()
    return {"start_ticks": int(tail[19]), "cpu_ticks": int(tail[11]) + int(tail[12])}


def parse_snapshot(raw):
    data = {"threads": {}}
    for line in raw.splitlines():
        key, _, val = line.strip().partition(" ")
        if key == "PROC":
            data.update(parse_stat(val))
        elif key in ("pid", "hz", "pss_kib", "rss_kib"):
            data[key] = int(val)
        elif key == "uptime":
            data[key] = float(val)
        elif key == "THREAD":
            tid, name, voluntary, forced, stat = val.split(" ", 4)
            data["threads"][tid] = dict(parse_stat(stat), name=name,
                voluntary=int(voluntary), involuntary=int(forced))
    required = {"start_ticks", "cpu_ticks", "pid", "hz", "uptime", "pss_kib", "rss_kib"}
    if not required.issubset(data) or data["hz"] <= 0 or min(data["pss_kib"], data["rss_kib"]) <= 0:
        raise ValueError("Missing CPU clock, process or memory counters; discard this trial")
    return data


def report(a, b):
    if any(a[k] != b[k] for k in ("pid", "start_ticks", "hz")):
        raise ValueError("Process restarted or clock changed; discard this trial")
    seconds = b["uptime"] - a["uptime"]
    if seconds <= 0 or b["cpu_ticks"] < a["cpu_ticks"]:
        raise ValueError("Invalid elapsed time or CPU ticks")
    factor = 60 / seconds
    def cpu(x, y):
        return round((y["cpu_ticks"] - x["cpu_ticks"]) * 1000 * factor / a["hz"], 3)
    threads = {}
    for tid, x in a["threads"].items():
        y = b["threads"].get(tid)
        if not y or (x["name"], x["start_ticks"]) != (y["name"], y["start_ticks"]):
            continue
        threads[tid] = {"name": x["name"], "cpu_ms_per_min": cpu(x, y),
            "voluntary_switches_per_min": round((y["voluntary"] - x["voluntary"]) * factor, 3),
            "involuntary_switches_per_min": round((y["involuntary"] - x["involuntary"]) * factor, 3)}
    return {"seconds": round(seconds, 3), "cpu_ms_per_min": cpu(a, b),
            "rss_kib": [a["rss_kib"], b["rss_kib"]], "pss_kib": [a["pss_kib"], b["pss_kib"]],
            "matched_recorder_threads": threads,
            "unmatched_recorder_threads": len(a["threads"]) + len(b["threads"]) - 2 * len(threads)}


def snapshot(serial):
    # Collect aggregate metadata only, never audio, paths, notifications or logcat.
    inner = r"""
p=/proc/$1
echo PROC "$(cat "$p/stat")"
for t in "$p"/task/*; do
    name=$(cat "$t/comm" 2>/dev/null) || continue
    case "$name" in
        *native-i*|*udioThread*|*everbAudio*|*durability*|*reverb-dur*) ;;
        *) continue ;;
    esac
    switches=$(awk '/^voluntary_ctxt_switches:/ {v=$2} /^nonvoluntary_ctxt_switches:/ {n=$2}
        END {if (v!="" && n!="") print v,n}' "$t/status" 2>/dev/null)
    [ -n "$switches" ] || continue
    s=$(cat "$t/stat" 2>/dev/null) || continue
    echo THREAD "${t##*/}" "$name" "$switches" "$s"
done
"""
    cmd = r"""
set -e
dumpsys power | grep -Eq 'mWakefulness=Asleep([[:space:]]|$)' || exit 21
p=$(pidof %s) || exit 22
case "$p" in *[!0-9]*|'') exit 23;; esac
echo pid "$p"
echo hz "$(getconf CLK_TCK)"
awk '{print "uptime",$1}' /proc/uptime
run-as %s sh -c %s sampler "$p" || exit 24
dumpsys meminfo -s "$p" | awk '{
  for (i=1; i<=NF-2; i++) if ($i=="TOTAL") {
    if ($(i+1)=="PSS:") print "pss_kib", $(i+2)
    if ($(i+1)=="RSS:") print "rss_kib", $(i+2)
  }
}'
""" % (PKG, PKG, shlex.quote(inner))
    result = subprocess.run(["adb", "-s", serial, "shell", "sh", "-s"], input=cmd,
                            text=True, capture_output=True, timeout=45)
    if result.returncode:
        reason = {21: "not Asleep", 22: "QA process absent", 23: "expected one QA process",
                  24: "run-as or proc access unavailable"}.get(result.returncode, "adb/device error")
        raise RuntimeError(reason + "; discard trial")
    return parse_snapshot(result.stdout)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--label", required=True, help="baseline or candidate and run ID")
    parser.add_argument("--apk", type=Path, required=True, help="QA APK used for this run; hashed locally")
    parser.add_argument("--mode", choices=["idle", "one-shot", "loop"], required=True)
    parser.add_argument("--profile", required=True, help="Stable identifier for the controlled settings")
    parser.add_argument("--warmup", type=int, default=120)
    parser.add_argument("--seconds", type=int, default=600)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    serial = os.environ.get("ANDROID_SERIAL")
    if not serial or args.seconds < 60 or args.warmup < 30 or args.out.exists():
        parser.error("Need ANDROID_SERIAL, >=60 s sampling, >=30 s warmup and a new output path")
    import hashlib
    digest = hashlib.sha256(args.apk.read_bytes()).hexdigest()
    print("Set the requested mode manually and switch the screen fully off now.", flush=True)
    time.sleep(args.warmup)
    a = snapshot(serial)
    time.sleep(args.seconds)  # No adb polling, timers in the application or persistent shell.
    b = snapshot(serial)
    summary = report(a, b)
    if abs(summary["seconds"] - args.seconds) > max(5, args.seconds * .02):
        raise RuntimeError("Unexpected elapsed time; discard trial")
    data = dict(label=args.label, mode=args.mode, profile=args.profile,
                local_apk_sha256=digest, warmup_seconds=args.warmup, start=a, end=b, summary=summary)
    with args.out.open("x") as out:
        json.dump(data, out, indent=2)
        out.write("\n")
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
