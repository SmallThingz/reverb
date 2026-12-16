#!/usr/bin/env python3
"""Read-only Reverb QA endpoint sampler. Nothing is installed or started."""
import argparse
import json
import math
import os
from pathlib import Path
import shlex
import subprocess
import time

PKG = "app.smallthingz.reverb.reliability"


def parse_stat(line):
    # Linux task comm can contain whitespace and right parentheses.
    prefix, closing, suffix = line.rpartition(")")
    pid, opening, _ = prefix.partition(" (")
    tail = suffix.split()
    if not (opening and closing and len(tail) >= 20 and pid.isdecimal() and int(pid) > 0):
        raise ValueError("Invalid process stat; discard this trial")
    start, user, system = (int(tail[i]) for i in (19, 11, 12))
    if start <= 0 or min(user, system) < 0:
        raise ValueError("Invalid process stat counters; discard this trial")
    return {"pid": int(pid), "start_ticks": start, "cpu_ticks": user + system}


def parse_snapshot(raw):
    data = {"threads": {}}
    process = {}
    for line in raw.splitlines():
        key, _, val = line.strip().partition(" ")
        if key in ("PROC", "PROC_END"):
            if key in process:
                raise ValueError("Duplicate process stat; discard this trial")
            process[key] = parse_stat(val)
        elif key in ("pid", "hz", "pss_kib", "rss_kib", "uptime"):
            if key in data:
                raise ValueError("Duplicate endpoint counter; discard this trial")
            data[key] = float(val) if key == "uptime" else int(val)
        elif key == "THREAD":
            tid, name, voluntary, forced, stat = val.split(" ", 4)
            stats = parse_stat(stat)
            if not tid.isdecimal() or str(stats.pop("pid")) != tid or tid in data["threads"]:
                raise ValueError("Invalid thread identity; discard this trial")
            data["threads"][tid] = dict(stats, name=name, voluntary=int(voluntary), involuntary=int(forced))
    required = {"pid", "hz", "uptime", "pss_kib", "rss_kib"}
    if (not required.issubset(data) or data["hz"] <= 0 or
            not math.isfinite(data["uptime"]) or data["uptime"] <= 0 or
            min(data["pss_kib"], data["rss_kib"]) <= 0):
        raise ValueError("Missing CPU clock, process or memory counters; discard this trial")
    first, last = process.get("PROC"), process.get("PROC_END")
    if (not first or not last or first["pid"] != data["pid"] or last["pid"] != data["pid"] or
            first["start_ticks"] != last["start_ticks"] or first["cpu_ticks"] > last["cpu_ticks"]):
        raise ValueError("Process identity or counters changed during endpoint; discard this trial")
    data.update(first)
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
        if any(y[k] < x[k] or x[k] < 0 for k in ("cpu_ticks", "voluntary", "involuntary")):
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
dumpsys power | grep -Eq 'mWakefulness=Asleep([[:space:]]|$)' || exit 21
same=$(pidof %s) || exit 25
[ "$same" = "$p" ] || exit 25
last=$(run-as %s cat "/proc/$p/stat") || exit 24
echo PROC_END "$last"
""" % (PKG, PKG, shlex.quote(inner), PKG, PKG)
    result = subprocess.run(["adb", "-s", serial, "shell", "sh", "-s"], input=cmd,
                            text=True, capture_output=True, timeout=45)
    if result.returncode:
        reason = {21: "not Asleep", 22: "QA process absent", 23: "expected one QA process",
                  24: "run-as or proc access unavailable",
                  25: "QA process changed during endpoint"}.get(result.returncode, "adb/device error")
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
