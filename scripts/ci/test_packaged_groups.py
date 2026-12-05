"""Partition and fail-closed custody checks for independently executed APK jobs."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class PackagedGroupsTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("groups", ROOT / "scripts/ci/packaged_groups.py")
        self.groups = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.groups)

    def test_partition_executes_every_lane_once_and_keeps_upgrade_dependency(self):
        expected = {"smoke", "lifecycle", "usage", "files", "durable", "composer", "hotkeys",
                    "settings", "voice_settings", "account_sync", "account_picker", "gateway",
                    "shared_app", "s1_layout", "voice_composer", "account_vault", "forward_service", "background_hold", "key_vault", "signed_upgrade"}
        lanes = [lane for group in self.groups.GROUPS.values() for lane in group]
        self.assertEqual(expected, set(lanes))
        self.assertEqual(len(expected), len(lanes))
        vaults = next(group for group in self.groups.GROUPS.values() if "key_vault" in group)
        self.assertEqual(("key_vault", "signed_upgrade"), vaults[-2:])

    def write_verdict(self, root, group, attempt, **overrides):
        row = {"group": group, "head": "abc", "run": "12", "attempt": str(attempt),
               "lanes": list(self.groups.GROUPS[group]), "status": "passed"}
        row.update(overrides)
        name = f"pocketshell-group-verdict-{group}-{row['run']}-{row['attempt']}"
        target = root / name / "verdict.json"
        target.parent.mkdir(exist_ok=True)
        target.write_text(json.dumps(row))
        return target

    def test_aggregate_accepts_complete_current_attempt(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in self.groups.GROUPS:
                self.write_verdict(root, group, 3)
            self.assertEqual({group: 3 for group in self.groups.GROUPS},
                             self.groups.verify(root, "abc", "12", "3"))

    def test_rerun_of_one_failed_group_counts_earlier_passing_attempts(self):
        # Run 47563821499: attempt 1 passed baseline/composer/vaults and flaked
        # mobile; "Re-run failed jobs" re-ran only mobile as attempt 2.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in ("baseline", "composer", "vaults"):
                self.write_verdict(root, group, 1)
            self.write_verdict(root, "mobile", 2)
            self.assertEqual({"baseline": 1, "composer": 1, "mobile": 2, "vaults": 1},
                             self.groups.verify(root, "abc", "12", "2"))

    def test_full_rerun_keeps_latest_passing_attempt_per_group(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in self.groups.GROUPS:
                self.write_verdict(root, group, 1)
                self.write_verdict(root, group, 2)
            self.assertEqual({group: 2 for group in self.groups.GROUPS},
                             self.groups.verify(root, "abc", "12", "3"))

    def test_rerun_still_requires_every_group(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in ("baseline", "composer", "vaults"):
                self.write_verdict(root, group, 1)
            # The failed mobile group never wrote a verdict on attempt 1 and
            # produced none on attempt 2 either: it must not be skipped.
            with self.assertRaisesRegex(ValueError, r"missing packaged groups: \['mobile'\]"):
                self.groups.verify(root, "abc", "12", "2")

    def test_aggregate_rejects_stale_head_other_run_failed_or_incomplete_verdict(self):
        cases = {
            "stale head": {"head": "old"},
            "other run": {"run": "11"},
            "failed": {"status": "failed"},
            "incomplete lanes": {"lanes": []},
            "future attempt": {"attempt": "4"},
            "zero attempt": {"attempt": "0"},
            "non-numeric attempt": {"attempt": "x"},
            "extra field": {"skipped": ["smoke"]},
        }
        for label, overrides in cases.items():
            for attempt in (1, 3):
                with self.subTest(case=label, attempt=attempt), tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    for group in self.groups.GROUPS:
                        self.write_verdict(root, group, 3 if group != "baseline" else attempt)
                    if "attempt" not in overrides:
                        # Same artifact slot, poisoned content.
                        self.write_verdict(root, "baseline", attempt, **overrides)
                    else:
                        self.write_verdict(root, "baseline", overrides["attempt"],
                                           **{k: v for k, v in overrides.items() if k != "attempt"})
                    with self.assertRaises(ValueError):
                        self.groups.verify(root, "abc", "12", "3")

    def test_stale_failure_cannot_hide_behind_a_passing_attempt(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in self.groups.GROUPS:
                self.write_verdict(root, group, 2)
            self.write_verdict(root, "mobile", 1, head="old")
            with self.assertRaises(ValueError):
                self.groups.verify(root, "abc", "12", "2")

    def test_aggregate_rejects_missing_unknown_duplicate_or_misplaced_verdict(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for group in self.groups.GROUPS:
                self.write_verdict(root, group, 3)
            target = root / "pocketshell-group-verdict-baseline-12-3/verdict.json"
            original = target.read_text()
            target.unlink()
            with self.assertRaisesRegex(ValueError, "missing packaged groups"):
                self.groups.verify(root, "abc", "12", "3")
            target.write_text(original)

            # Same group and attempt twice (e.g. copied artifact) is a duplicate.
            (root / "nested/pocketshell-group-verdict-baseline-12-3").mkdir(parents=True)
            (root / "nested/pocketshell-group-verdict-baseline-12-3/verdict.json").write_text(original)
            with self.assertRaisesRegex(ValueError, "duplicate"):
                self.groups.verify(root, "abc", "12", "3")
            shutil.rmtree(root / "nested")

            # A verdict outside its own artifact directory is refused.
            (root / "loose").mkdir()
            (root / "loose/verdict.json").write_text(original)
            with self.assertRaisesRegex(ValueError, "outside its own artifact"):
                self.groups.verify(root, "abc", "12", "3")
            shutil.rmtree(root / "loose")

            # A verdict relabelled into another attempt's artifact is refused.
            relabelled = root / "pocketshell-group-verdict-baseline-12-2"
            relabelled.mkdir()
            (relabelled / "verdict.json").write_text(original)
            with self.assertRaisesRegex(ValueError, "outside its own artifact"):
                self.groups.verify(root, "abc", "12", "3")
            shutil.rmtree(relabelled)

            unknown = self.write_verdict(root, "baseline", 2)
            unknown.write_text(json.dumps(dict(json.loads(unknown.read_text()), group="extra")))
            with self.assertRaisesRegex(ValueError, "unknown packaged group"):
                self.groups.verify(root, "abc", "12", "3")
            shutil.rmtree(unknown.parent)
            self.groups.verify(root, "abc", "12", "3")

    def test_real_dispatcher_runs_only_its_complete_group_and_propagates_failure(self):
        runner_names = {
            "usage": "usage-ports", "durable": "durable-storage", "composer": "composer-docker",
            "hotkeys": "hotkeys-docker", "voice_settings": "voice-settings", "account_sync": "account-sync",
            "account_picker": "account-picker", "gateway": "gateway-docker", "shared_app": "shared-app", "s1_layout": "s1-layout", "voice_composer": "voice-composer",
            "account_vault": "account-vault-docker", "forward_service": "forward-service", "background_hold": "background-hold",
            "key_vault": "key-vault-docker", "signed_upgrade": "key-vault-signed-upgrade", "files": "files-docker",
        }
        stub = """#!/usr/bin/env bash
set -eu
name="$(basename "$0")"
printf '%s\\n' "$name" >> "$RECORD"
case "$name" in
  connected-js-smoke.sh)
    mkdir -p android/app/build/outputs/androidTest-results/connected/debug
    touch android/app/build/outputs/androidTest-results/connected/debug/TEST-stub.xml ;;
  connected-js-composer-docker.sh)
    for phase in production no-speech prepare resume; do
      mkdir -p "android/app/build/outputs/js-composer/js2891-12-3-stub/phase-$phase"
      printf "<testsuite/>" > "android/app/build/outputs/js-composer/js2891-12-3-stub/phase-$phase/TEST-composer.xml"
    done ;;
  connected-js-hotkeys-docker.sh) mkdir -p android/app/build/outputs/js-hotkeys/js2884-12-3-stub ;;
esac
[[ "${FAIL_LANE:-}" != "$name" ]]
"""
        for group, expected in self.groups.GROUPS.items():
            for fail in (False, True):
                with self.subTest(group=group, fail=fail), tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    for relative in ("scripts/ci-js-first-packaged-lanes.sh", "scripts/lib/packaged-group.sh", "scripts/ci/packaged_groups.py"):
                        target = root / relative
                        target.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copyfile(ROOT / relative, target)
                    (root / "scripts/android-network-preflight.py").write_text("# No device use in dispatcher contract test.\n")
                    for lane in (item for rows in self.groups.GROUPS.values() for item in rows):
                        target = root / f"scripts/connected-js-{runner_names.get(lane, lane)}.sh"
                        target.write_text(stub)
                        target.chmod(0o755)
                    for name in ("composer-journey", "hotkeys-journey"):
                        target = root / f"scripts/check-js-{name}-results.py"
                        target.write_text("#!/usr/bin/env bash\nexit 0\n")
                        target.chmod(0o755)
                    names = {f"connected-js-{runner_names.get(lane, lane)}.sh" for lane in expected}
                    env = dict(os.environ, GITHUB_RUN_ID="12", GITHUB_RUN_ATTEMPT="3",
                               POCKETSHELL_PACKAGED_GROUP=group, RECORD=str(root / "calls"),
                               FAIL_LANE=sorted(names)[0] if fail else "")
                    result = subprocess.run(["bash", "scripts/ci-js-first-packaged-lanes.sh"], cwd=root,
                                            env=env, text=True, capture_output=True, timeout=20)
                    self.assertEqual(1 if fail else 0, result.returncode, result.stdout + result.stderr)
                    calls = (root / "calls").read_text().splitlines()
                    self.assertEqual(names, set(calls))
                    self.assertEqual(len(names), len(calls))

    def test_required_aggregate_covers_all_isolated_jobs(self):
        workflow = (ROOT / ".github/workflows/js-first-rewrite.yml").read_text()
        self.assertIn("group: [baseline, composer, mobile, vaults]", workflow)
        self.assertIn("fail-fast: false", workflow)
        aggregate = workflow.split("  web-and-android:\n", 1)[1].split("  docker-agents-fixture:", 1)[0]
        self.assertIn("needs: [source-and-android, packaged]", aggregate)
        self.assertIn("if: always()", aggregate)
        self.assertIn('test "$SOURCE_RESULT" = success && test "$PACKAGED_RESULT" = success', aggregate)
        self.assertIn("packaged_groups.py verify build/packaged-verdicts", aggregate)
        # Reruns keep earlier-attempt verdicts of this run: download every attempt
        # of this run id (never other runs) into per-artifact directories.
        self.assertIn("pattern: pocketshell-group-verdict-*-${{ github.run_id }}-*\n", aggregate)
        self.assertIn("merge-multiple: false", aggregate)
        self.assertNotIn("${{ github.run_attempt }}", aggregate)
        upload = workflow.split("      - name: Upload complete group verdict\n", 1)[1].split("\n  web-and-android:", 1)[0]
        self.assertIn("name: pocketshell-group-verdict-${{ matrix.group }}-${{ github.run_id }}-${{ github.run_attempt }}", upload)

    def test_exact_report_guard_checks_every_assigned_lane_and_no_other_group(self):
        workflow = (ROOT / ".github/workflows/js-first-rewrite.yml").read_text()
        block = workflow.split("      - name: Require exact reports for every packaged JS lane\n", 1)[1]
        block = block.split("\n      - name:", 1)[0].split("        run: |\n", 1)[1]
        script = "\n".join(line[10:] if line.startswith(" " * 10) else line for line in block.splitlines())
        checker_names = {
            "usage": "usage-ports", "durable": "durable-storage", "composer": "composer-journey",
            "voice_settings": "voice-settings", "account_sync": "account-sync", "account_picker": "account-picker",
            "shared_app": "shared-app", "s1_layout": "s1-layout", "voice_composer": "voice-composer", "account_vault": "account-vault", "forward_service": "forward-service",
            "background_hold": "background-hold",
            "key_vault": "key-vault", "signed_upgrade": "signed-upgrade",
        }
        for group, lanes in self.groups.GROUPS.items():
            with self.subTest(group=group), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                for relative in ("scripts/lib/packaged-group.sh", "scripts/ci/packaged_groups.py"):
                    target = root / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(ROOT / relative, target)
                for lane in (item for rows in self.groups.GROUPS.values() for item in rows if item != "hotkeys"):
                    target = root / f"scripts/check-js-{checker_names.get(lane, lane)}-results.py"
                    target.write_text("#!/usr/bin/env bash\nprintf '%s\\n' \"$(basename \"$0\")\" >> \"$RECORD\"\n")
                    target.chmod(0o755)
                for phase in ("production", "no-speech", "prepare", "resume"):
                    (root / f"android/app/build/outputs/js-composer/js2891-12-3-fixture/phase-{phase}").mkdir(parents=True)
                env = dict(os.environ, GITHUB_RUN_ID="12", GITHUB_RUN_ATTEMPT="3",
                           POCKETSHELL_PACKAGED_GROUP=group, RECORD=str(root / "checks"))
                result = subprocess.run(["bash", "-e", "-u", "-o", "pipefail"], cwd=root, env=env,
                                        input=script, text=True, capture_output=True, timeout=20)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                expected = [f"check-js-{checker_names.get(lane, lane)}-results.py"
                            for lane in lanes if lane != "hotkeys" for _ in range(4 if lane == "composer" else 1)]
                self.assertCountEqual(expected, (root / "checks").read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
