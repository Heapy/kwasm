import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class IosCoreFootprintTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.report = self.root / "build/ios-footprint/report.json"
        script = Path(__file__).with_name("verify-ios-core-footprint.sh")
        self.script = self.root / "scripts" / script.name
        self.script.parent.mkdir()
        shutil.copyfile(script, self.script)
        self.tool("uname", "echo Darwin")
        self.tool("gradlew", "exit 0")
        for name in ("Baseline", "Core"):
            target = f"KwasmFootprint{name}"
            framework = self.root / f"benchmarks/footprint/{name.lower()}/build/bin/iosArm64/releaseFramework"
            binary = framework / f"{target}.framework" / target
            binary.parent.mkdir(parents=True)
            binary.write_bytes(b"framework")
        self.tool("xcrun", """
case "$1 $3" in
    "--sdk --show-sdk-path") echo /sdk; exit "$SDK_STATUS" ;;
    "--sdk clang")
        while [ "$1" != -o ]; do shift; done
        output="$2"
        case "$output" in
            */baseline) printf '123' > "$output" ;;
            */core) printf '12345678' > "$output" ;;
            *) exit 1 ;;
        esac ;;
    "lipo "*) echo arm64 ;;
    "strip "*) exit 0 ;;
    *) exit 1 ;;
esac
""")

    def tool(self, name, body):
        path = self.root / name
        path.write_text("#!/bin/sh\nset -e\n" + body + "\n")
        path.chmod(0o755)

    def measure(self, limit=5, sdk_status=0):
        env = {
            **os.environ,
            "PATH": f"{self.root}{os.pathsep}{os.environ['PATH']}",
            "KWASM_IOS_CORE_FOOTPRINT_LIMIT_BYTES": str(limit),
            "SDK_STATUS": str(sdk_status),
        }
        return subprocess.run(["bash", self.script], env=env, cwd=self.root, capture_output=True, text=True)

    def test_limit_applies_to_the_difference(self):
        for limit, status in ((5, "pass"), (4, "fail")):
            with self.subTest(limit=limit):
                result = self.measure(limit)
                self.assertEqual(result.returncode == 0, status == "pass", result.stderr)
                data = json.loads(self.report.read_text())
                self.assertEqual(data["status"], status)
                self.assertEqual(data["incrementalBytes"], 5)

    def test_failed_baseline_measurement_cannot_count_as_zero(self):
        self.tool("wc", 'if mkdir first-call 2>/dev/null; then exit 7; fi\nexec /usr/bin/wc "$@"')
        result = self.measure(limit=10)
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertNotIn("NFR-2 passed", result.stdout)
        self.assertFalse(self.report.exists())

    def test_missing_size_is_rejected_even_when_the_tool_succeeds(self):
        self.tool("wc", 'if mkdir first-call 2>/dev/null; then exit 0; fi\nexec /usr/bin/wc "$@"')
        self.assertNotEqual(self.measure(limit=10).returncode, 0)
        self.assertFalse(self.report.exists())

    def test_failed_sdk_lookup_stops_before_linking(self):
        self.assertEqual(self.measure(sdk_status=9).returncode, 9)
        self.assertFalse(self.report.exists())
