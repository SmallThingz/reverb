import unittest
from unittest.mock import patch
from types import SimpleNamespace
import subprocess
import measure_screen_off as bench


def fixture(ticks, seconds, pid=125, identity=444, tid=126, voluntary=102):
    # Fields 3 through 22 from the kernel, with embedded whitespace and ')' in comm.
    stat = "S " + "0 " * 10 + f"{ticks} 3 " + "0 " * 6 + str(identity)
    return (f"pid {pid}\nhz 100\nuptime {seconds}\nPROC {pid} (a) b) {stat}\n"
            f"THREAD {tid} reverb-native-i {voluntary} 1 {tid} (t) {stat}\n"
            f"pss_kib 12345\nrss_kib 34567\nPROC_END {pid} (a) b) {stat}\n")


class ScreenOffTest(unittest.TestCase):
    def test_cpu_and_thread_scaling(self):
        a = bench.parse_snapshot(fixture(20, 123))
        b = bench.parse_snapshot(fixture(50, 243, voluntary=222))
        summary = bench.report(a, b)
        self.assertEqual(a["start_ticks"], 444)
        self.assertEqual(a["cpu_ticks"], 23)
        self.assertEqual(summary["cpu_ms_per_min"], 150)
        self.assertEqual(summary["matched_recorder_threads"]["126"]["voluntary_switches_per_min"], 60)
        self.assertEqual(summary["pss_kib"], [12345, 12345])
        self.assertEqual(summary["unmatched_recorder_threads"], 0)

    def test_unmatched_thread_not_counted(self):
        a = bench.parse_snapshot(fixture(20, 123))
        b = bench.parse_snapshot(fixture(50, 243, tid=127))
        self.assertEqual(bench.report(a, b)["unmatched_recorder_threads"], 2)

    def test_invalid_trials(self):
        a = bench.parse_snapshot(fixture(20, 123))
        for b in (fixture(50, 123), fixture(10, 135), fixture(50, 135, pid=9), fixture(50, 135, identity=22)):
            with self.assertRaises(ValueError):
                bench.report(a, bench.parse_snapshot(b))
        with self.assertRaises(ValueError):
            bench.parse_snapshot(fixture(20, 123).replace("pss_kib 12345", ""))

    def test_reject_pid_reuse_during_memory_sample(self):
        raw = fixture(20, 123)
        start, final = raw.rsplit("PROC_END", 1)
        with self.assertRaisesRegex(ValueError, "during endpoint"):
            bench.parse_snapshot(start + "PROC_END" + final.replace("444", "445"))
        with self.assertRaisesRegex(ValueError, "during endpoint"):
            bench.parse_snapshot(start + "PROC_END" + final.replace("125", "999"))
        with self.assertRaisesRegex(ValueError, "during endpoint"):
            bench.parse_snapshot(start + "PROC_END" + final.replace("20 3", "19 3"))
        with self.assertRaisesRegex(ValueError, "during endpoint"):
            bench.parse_snapshot(start)

    def test_trailing_identity_check_is_not_the_cpu_endpoint(self):
        raw = fixture(20, 123)
        start, final = raw.rsplit("PROC_END", 1)
        a = bench.parse_snapshot(start + "PROC_END" + final.replace("20 3", "31 3"))
        self.assertEqual(a["cpu_ticks"], 23)

    def test_duplicate_or_nonfinite_sample_is_not_a_measurement(self):
        raw = fixture(20, 123)
        for invalid in (raw + "pss_kib 9000\n", raw.replace("uptime 123", "uptime NaN"),
                        raw.replace("THREAD 126", "THREAD 226")):
            with self.assertRaises(ValueError):
                bench.parse_snapshot(invalid)

    def test_regressed_thread_counter_is_not_reported_as_negative_cpu(self):
        a = bench.parse_snapshot(fixture(20, 123))
        b = bench.parse_snapshot(fixture(50, 243, voluntary=80))
        result = bench.report(a, b)
        self.assertEqual(result["cpu_ms_per_min"], 150)
        self.assertEqual(result["matched_recorder_threads"], {})
        self.assertEqual(result["unmatched_recorder_threads"], 2)

    def test_no_device_shell(self):
        # Check shell syntax with -n only. The host does not run any Android command.
        check = subprocess.run
        def stub(argv, **kw):
            self.assertEqual(argv, ["adb", "-s", "test", "shell", "sh", "-s"])
            check(["sh", "-n"], text=True, input=kw["input"], check=True)
            self.assertEqual(kw["input"].count("mWakefulness=Asleep"), 2)
            self.assertLess(kw["input"].index("dumpsys meminfo"), kw["input"].index("echo PROC_END"))
            return SimpleNamespace(returncode=0, stdout=fixture(20, 123))
        with patch.object(bench.subprocess, "run", side_effect=stub):
            self.assertEqual(bench.snapshot("test")["pid"], 125)

    def test_reject_awake(self):
        with patch.object(bench.subprocess, "run", return_value=SimpleNamespace(returncode=21)):
            with self.assertRaisesRegex(RuntimeError, "not Asleep"):
                bench.snapshot("test")


if __name__ == "__main__":
    unittest.main()
