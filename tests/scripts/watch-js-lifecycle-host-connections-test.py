#!/usr/bin/env python3
"""Unit tests for scripts/watch-js-lifecycle-host-connections.py."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "scripts" / "watch-js-lifecycle-host-connections.py"

SPEC = importlib.util.spec_from_file_location("watch_js_lifecycle_host_connections", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
WATCHER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WATCHER)


class WatchJsLifecycleHostConnectionsTest(unittest.TestCase):
    def test_sampled_epoch_ms_is_stamped_after_connections_completes(self) -> None:
        clock_ns = [1_796_649_354_500_000_000]
        mono_ns = [10_000_000_000]

        def fake_time_ns() -> int:
            return clock_ns[0]

        def fake_monotonic_ns() -> int:
            return mono_ns[0]

        def fake_connections(container: str) -> tuple[list[dict[str, str]], str | None]:
            self.assertEqual(container, "agents-fixture")
            # Simulate 120ms docker exec latency during which the socket closes.
            clock_ns[0] += 120_000_000
            mono_ns[0] += 120_000_000
            WATCHER.stopping = True
            return [], None

        with tempfile.TemporaryDirectory() as tmpdir:
            output_path = Path(tmpdir) / "samples.jsonl"
            WATCHER.stopping = False
            with (
                mock.patch.object(WATCHER, "connections", side_effect=fake_connections),
                mock.patch.object(WATCHER.time, "time_ns", side_effect=fake_time_ns),
                mock.patch.object(WATCHER.time, "monotonic_ns", side_effect=fake_monotonic_ns),
                mock.patch.object(WATCHER.time, "sleep", return_value=None),
                mock.patch.object(
                    sys,
                    "argv",
                    [
                        str(SCRIPT_PATH),
                        "--container",
                        "agents-fixture",
                        "--output",
                        str(output_path),
                        "--interval",
                        "0.1",
                    ],
                ),
            ):
                rc = WATCHER.main()

            self.assertEqual(rc, 0)
            lines = output_path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            row = json.loads(lines[0])
            self.assertEqual(row["sampledBeforeEpochMs"], 1_796_649_354_500)
            self.assertEqual(row["sampledEpochMs"], 1_796_649_354_620)
            self.assertGreater(row["sampledEpochMs"], row["sampledBeforeEpochMs"])
            self.assertEqual(row["count"], 0)
            self.assertIsNone(row["error"])

    def test_connections_parses_established_port_22_tcp_and_tcp6_only(self) -> None:
        proc_output = "\n".join(
            [
                "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
                "   0: 02001EAC:0016 01001EAC:ADF0 01 00000000:00000000 02:00000000 00000000     0        0 12345",
                "   1: 00000000:0016 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 12346",
                "   2: 02001EAC:0050 01001EAC:ADF1 01 00000000:00000000 02:00000000 00000000     0        0 12347",
                "   3: 0000000000000000FFFF000002001EAC:0016 0000000000000000FFFF000001001EAC:ADF2 01 00000000:00000000 02:00000000 00000000 0 0 12348",
            ]
        )
        completed = subprocess.CompletedProcess(args=["docker"], returncode=0, stdout=proc_output, stderr="")
        with mock.patch.object(WATCHER.subprocess, "run", return_value=completed):
            sockets, error = WATCHER.connections("agents-fixture")

        self.assertIsNone(error)
        self.assertEqual(
            sockets,
            [
                {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:ADF0"},
                {
                    "family": "tcp6",
                    "local": "0000000000000000FFFF000002001EAC:0016",
                    "remote": "0000000000000000FFFF000001001EAC:ADF2",
                },
            ],
        )

    def test_connections_returns_error_on_docker_exec_failure(self) -> None:
        with mock.patch.object(
            WATCHER.subprocess,
            "run",
            side_effect=subprocess.CalledProcessError(1, ["docker", "exec"]),
        ):
            sockets, error = WATCHER.connections("agents-fixture")

        self.assertEqual(sockets, [])
        self.assertIsNotNone(error)


if __name__ == "__main__":
    unittest.main()
