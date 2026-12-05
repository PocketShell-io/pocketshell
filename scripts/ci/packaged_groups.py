#!/usr/bin/env python3
"""Disjoint APK jobs and same-run/same-head, complete-group aggregation across rerun attempts. No skipped lanes."""
import argparse
import json
import os
from pathlib import Path

GROUPS = {
    "baseline": ("smoke", "lifecycle", "usage", "files", "durable", "settings", "voice_settings", "account_sync", "account_picker"),
    "composer": ("composer",),
    "mobile": ("hotkeys", "shared_app", "s1_layout", "voice_composer", "forward_service", "background_hold"),
    "vaults": ("gateway", "account_vault", "key_vault", "signed_upgrade"),
}


def lanes(group):
    if group == "all":
        return tuple(lane for rows in GROUPS.values() for lane in rows)
    if group not in GROUPS:
        raise ValueError(f"unknown packaged group: {group}")
    return GROUPS[group]


ARTIFACT_PREFIX = "pocketshell-group-verdict-"


def verify(root, head, run, attempt):
    """Accept, per group, the latest passing verdict of this exact run and head.

    "Re-run failed jobs" only re-executes the failed matrix jobs, so the groups
    that already passed keep their verdict from an earlier attempt of the same
    run. Those verdicts still count, but only when they were produced on the
    exact same head SHA and run id, by an attempt no later than the current one,
    and their artifact directory matches the recorded group/run/attempt. Any
    failed, foreign, stale, malformed or duplicate verdict fails closed, and
    every group must be covered: no lane may be skipped.
    """
    current = int(attempt)
    latest = {}
    for path in sorted(Path(root).rglob("verdict.json")):
        row = json.loads(path.read_text())
        group = row.get("group")
        if group not in GROUPS:
            raise ValueError(f"unknown packaged group: {group}")
        row_attempt = row.get("attempt")
        if not isinstance(row_attempt, str) or not row_attempt.isdigit() or not 1 <= int(row_attempt) <= current:
            raise ValueError(f"group verdict from an invalid or future attempt: {path}")
        expected = {"group": group, "head": head, "run": run, "attempt": row_attempt,
                    "status": "passed", "lanes": list(GROUPS[group])}
        if row != expected:
            raise ValueError(f"failed, incomplete, foreign or stale group verdict: {path}")
        if path.parent.name != f"{ARTIFACT_PREFIX}{group}-{run}-{row_attempt}":
            raise ValueError(f"group verdict outside its own artifact: {path}")
        number = int(row_attempt)
        if group in latest and number in latest[group]:
            raise ValueError(f"duplicate group verdict: {group} attempt {number}")
        latest.setdefault(group, set()).add(number)
    if set(latest) != set(GROUPS):
        raise ValueError(f"missing packaged groups: {sorted(set(GROUPS) - set(latest))}")
    return {group: max(attempts) for group, attempts in sorted(latest.items())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("list", "write", "verify"))
    parser.add_argument("group_or_root")
    args = parser.parse_args()
    if args.command == "list":
        print(" ".join(lanes(args.group_or_root)))
        return
    head, run, attempt = (os.environ[key] for key in ("GITHUB_SHA", "GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT"))
    if args.command == "verify":
        accepted = verify(Path(args.group_or_root), head, run, attempt)
        detail = ", ".join(f"{group}@attempt{number}" for group, number in accepted.items())
        print(f"PASS: every packaged group passed on head {head}, run {run} (attempt <= {attempt}): {detail}")
    else:
        group = args.group_or_root
        row = {"group": group, "head": head, "run": run, "attempt": attempt,
               "status": "passed", "lanes": list(lanes(group))}
        target = Path("build/packaged-group/verdict.json")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(json.dumps(row) + "\n")


if __name__ == "__main__":
    main()
