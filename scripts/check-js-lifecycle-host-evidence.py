#!/usr/bin/python3 -I
"""Join packaged viewport evidence to independent aplexer host state."""

from __future__ import annotations

import argparse
import csv
import hashlib
import ipaddress
import io
import json
import os
import re
import struct
import subprocess
import sys
import shutil
import tempfile
import unicodedata
from pathlib import Path
from typing import Any


RUN_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{2,38}$")
CHECKPOINTS = {
    "switch-a": "a",
    "switch-b": "b",
    "switch-c": "c",
    "switch-a-return": "a",
}
MARKER_PHASES = {
    "switch-a": "AS",
    "switch-b": "BS",
    "switch-c": "CS",
    "switch-a-return": "AR",
    "background-within-grace": "AG",
    "reconnected-after-expiry": "AE",
}
MAX_NATIVE_CLOSE_COMPLETION_LAG_MS = 2_000
MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS = 8_000
MAX_FINAL_NATIVE_CLOSE_MS = 2_000
FINAL_CLOSE_CLOCK_JITTER_MS = 250
MIN_HOST_ZERO_SOCKET_STABILITY_MS = 1_000
MIN_SCREENSHOT_OCR_CONFIDENCE = 75.0
MIN_SCREENSHOT_MARKER_ACCENT_PIXELS = 4_096
SCREENSHOT_MARKER_ACCENT_TOLERANCE = 12
# Tesseract's OpenMP pool oversubscribes a loaded host: at load average ~74 on 12
# cores a one-line marker crop took up to 52 s with default threading and under
# 1 s single-threaded (issue #2975). Pin OCR to one thread; keep a bounded timeout
# so a genuinely hung OCR/crop still fails.
OCR_SUBPROCESS_TIMEOUT_SECONDS = 120


def _ocr_environment() -> dict[str, str]:
    return {**os.environ, "OMP_THREAD_LIMIT": "1"}
ANSI_ESCAPE_RE = re.compile(
    r"\x1B(?:\[[0-?]*[ -/]*[@-~]|\][^\x07]*(?:\x07|\x1B\\)|[@-_])"
)
CONTROL_RE = re.compile(r"[\x00-\x08\x0B-\x1F\x7F-\x9F]")


class EvidenceFailure(ValueError):
    pass


def _read_json(path: Path) -> Any:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise EvidenceFailure(f"could not read JSON evidence {path}: {error}") from error


def _run(command: list[str]) -> str:
    try:
        result = subprocess.run(command, check=True, text=True, capture_output=True, timeout=30)
    except (OSError, subprocess.SubprocessError) as error:
        raise EvidenceFailure(f"host oracle failed: {' '.join(command[:5])}: {error}") from error
    return result.stdout


def _png_dimensions(path: Path) -> tuple[int, int]:
    try:
        data = path.read_bytes()
    except OSError as error:
        raise EvidenceFailure(f"missing viewport PNG {path}: {error}") from error
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
        raise EvidenceFailure(f"viewport artifact is not a valid PNG: {path}")
    width, height = struct.unpack(">II", data[16:24])
    if width < 100 or height < 40:
        raise EvidenceFailure(f"viewport PNG is blank or too small ({width}x{height}): {path}")
    return width, height


def _canonical_ocr_token(text: str) -> str:
    token = unicodedata.normalize("NFKC", text).upper()
    if not re.fullmatch(r"[A-Z0-9_]+", token):
        return ""
    # Tesseract can read the fixed REMOTE_OUTPUT prefix's O as zero.
    return token.replace("O", "0")


def _screenshot_marker_accent_rgb(run_id: str, marker: str) -> str:
    digest = hashlib.sha256(f"{run_id}\0{marker}".encode("utf-8")).digest()
    # Match the packaged marker's bright yellow palette so black ANSI text is
    # easy to read while retaining a marker/run-specific screenshot color.
    rgb = [240 + (digest[2] & 0x0F), 224 + (digest[3] & 0x1F), digest[4] & 0x3F]
    return ",".join(str(component) for component in rgb)


def _pixel_matches_marker_accent(pixel: tuple[int, int, int], run_id: str, marker: str) -> bool:
    expected = tuple(int(component) for component in _screenshot_marker_accent_rgb(run_id, marker).split(","))
    return all(
        abs(actual - target) <= SCREENSHOT_MARKER_ACCENT_TOLERANCE
        for actual, target in zip(pixel, expected)
    )


def has_confident_screenshot_marker(
    words: list[dict[str, Any]], marker: str, marker_bounds: tuple[int, int, int, int]
) -> tuple[bool, dict[str, Any] | None]:
    expected = _canonical_ocr_token(marker)
    left, top, right, bottom = marker_bounds
    row_words = [
        word for word in words
        if isinstance(word.get("text"), str)
        and word["text"].strip()
        and isinstance(word.get("left"), int)
        and isinstance(word.get("top"), int)
        and isinstance(word.get("width"), int)
        and isinstance(word.get("height"), int)
        and top - 3 <= word["top"] + word["height"] / 2 < bottom + 3
    ]
    # A command echo can OCR as two separate words ("printf" and the literal
    # marker), so the marker must be the only recognized word centered on the
    # measured terminal output row.
    if len(row_words) != 1:
        return False, None
    target_word = row_words[0]
    for candidate in words:
        text = candidate.get("text")
        word_left = candidate.get("left")
        word_top = candidate.get("top")
        confidence = candidate.get("confidence")
        word_right = word_left + candidate.get("width", 0) if isinstance(word_left, int) else None
        word_bottom = word_top + candidate.get("height", 0) if isinstance(word_top, int) else None
        if (
            isinstance(text, str)
            and isinstance(confidence, (int, float))
            and confidence >= MIN_SCREENSHOT_OCR_CONFIDENCE
            and _canonical_ocr_token(text) == expected
            and isinstance(word_left, int)
            and isinstance(word_top, int)
            and isinstance(word_right, int)
            and isinstance(word_bottom, int)
            and left - 3 <= word_left < right
            and top - 3 <= word_top < bottom
            and word_right <= right + 3
            and word_bottom <= bottom + 3
            and candidate is target_word
        ):
            return True, candidate
    return False, None


def validate_screenshot_marker_evidence(
    words: list[dict[str, Any]], marker: str, marker_bounds: tuple[int, int, int, int],
    accent_color: Any, accent_pixels: Any, accent_tolerance: Any, run_id: str,
) -> dict[str, Any]:
    expected_accent = _screenshot_marker_accent_rgb(run_id, marker)
    if accent_color != expected_accent:
        raise EvidenceFailure("screenshot lacks the expected terminal-output accent color")
    if accent_tolerance != SCREENSHOT_MARKER_ACCENT_TOLERANCE:
        raise EvidenceFailure("screenshot marker accent tolerance is missing or inconsistent")
    if not isinstance(accent_pixels, int) or accent_pixels < MIN_SCREENSHOT_MARKER_ACCENT_PIXELS:
        raise EvidenceFailure("screenshot lacks enough current marker-row accent pixels")
    found, match = has_confident_screenshot_marker(words, marker, marker_bounds)
    if not found or match is None:
        raise EvidenceFailure(
            f"screenshot lacks the standalone marker {marker!r} inside its measured terminal row "
            f"at confidence >= {MIN_SCREENSHOT_OCR_CONFIDENCE:g}"
        )
    return {
        "marker": marker,
        "recognized": match["text"],
        "confidence": round(match["confidence"], 1),
        "pixelBounds": list(marker_bounds),
        "recognizedBounds": [match["left"], match["top"], match["left"] + match["width"], match["top"] + match["height"]],
        "accentColor": accent_color,
        "accentPixels": accent_pixels,
        "accentTolerance": accent_tolerance,
    }


def _marker_pixel_bounds(viewport: dict[str, Any], marker_rect: dict[str, Any]) -> tuple[int, int, int, int]:
    dpr = viewport.get("devicePixelRatio")
    keys = ("left", "top", "right", "bottom")
    if not isinstance(dpr, (int, float)) or dpr <= 0 or any(
        not isinstance(rect.get(key), (int, float)) for rect in (viewport, marker_rect) for key in keys
    ):
        raise EvidenceFailure("screenshot marker OCR needs finite viewport and marker-row geometry")
    bounds = (
        round((marker_rect["left"] - viewport["left"]) * dpr),
        round((marker_rect["top"] - viewport["top"]) * dpr),
        round((marker_rect["right"] - viewport["left"]) * dpr),
        round((marker_rect["bottom"] - viewport["top"]) * dpr),
    )
    if bounds[0] < 0 or bounds[1] < 0 or bounds[2] <= bounds[0] or bounds[3] <= bounds[1]:
        raise EvidenceFailure("screenshot marker OCR geometry is outside the captured terminal viewport")
    return bounds


def _marker_text_pixel_bounds(
    viewport: dict[str, Any], marker_row: dict[str, Any], marker: str, terminal_columns: Any,
) -> tuple[int, int, int, int]:
    if (
        not isinstance(terminal_columns, int) or isinstance(terminal_columns, bool)
        or terminal_columns <= 0 or len(marker) > terminal_columns
    ):
        raise EvidenceFailure("screenshot marker crop needs positive xterm columns and a one-row marker")
    row_left = marker_row.get("left")
    row_top = marker_row.get("top")
    row_bottom = marker_row.get("bottom")
    row_width = marker_row.get("width")
    if (
        not isinstance(row_width, (int, float)) or isinstance(row_width, bool) or row_width <= 0
        or not isinstance(row_left, (int, float)) or isinstance(row_left, bool)
        or not isinstance(row_top, (int, float)) or isinstance(row_top, bool)
        or not isinstance(row_bottom, (int, float)) or isinstance(row_bottom, bool)
    ):
        raise EvidenceFailure("screenshot marker crop needs the measured xterm row width")
    cell_width = row_width / terminal_columns
    text_width = cell_width * len(marker)
    if not 0 < text_width <= row_width:
        raise EvidenceFailure("screenshot marker text width is outside its measured xterm row")
    text_rect = {
        "left": row_left,
        "top": row_top,
        "right": row_left + text_width,
        "bottom": row_bottom,
    }
    return _marker_pixel_bounds(viewport, text_rect)


def _screenshot_marker_ocr(
    path: Path, marker: str, marker_bounds: tuple[int, int, int, int],
    accent_color: Any, accent_pixels: Any, accent_tolerance: Any, run_id: str,
) -> dict[str, Any]:
    if shutil.which("tesseract") is None:
        raise EvidenceFailure("Tesseract is required to verify that each packaged screenshot visibly contains its exact terminal marker")
    convert = shutil.which("convert")
    if convert is None:
        raise EvidenceFailure("ImageMagick convert is required to crop the measured xterm marker text run for OCR")
    image_width, image_height = _png_dimensions(path)
    padding = 2
    crop_left = max(0, marker_bounds[0] - padding)
    crop_top = max(0, marker_bounds[1] - padding)
    crop_right = min(image_width, marker_bounds[2] + padding)
    crop_bottom = min(image_height, marker_bounds[3] + padding)
    crop_width = crop_right - crop_left
    crop_height = crop_bottom - crop_top
    if crop_width <= 0 or crop_height <= 0 or marker_bounds[0] < crop_left or marker_bounds[1] < crop_top:
        raise EvidenceFailure("measured xterm marker crop is outside the viewport PNG")
    with tempfile.TemporaryDirectory(prefix="pocketshell-marker-ocr-") as temporary_directory:
        crop_path = Path(temporary_directory) / "marker.png"
        try:
            subprocess.run(
                [convert, str(path), "-crop", f"{crop_width}x{crop_height}+{crop_left}+{crop_top}", "+repage", str(crop_path)],
                check=True, text=True, capture_output=True, timeout=OCR_SUBPROCESS_TIMEOUT_SECONDS,
                env=_ocr_environment(),
            )
        except (OSError, subprocess.SubprocessError) as error:
            raise EvidenceFailure(f"could not crop measured marker text from screenshot {path}: {error}") from error
        if not crop_path.is_file():
            raise EvidenceFailure(f"ImageMagick did not produce the marker OCR crop for {path}")
        try:
            # Use single-text-line mode (--psm 7) rather than single-word (--psm 8):
            # line-level segmentation gives reliable confidence on long snake_case
            # markers while still splitting any stray extra words on the row.
            result = subprocess.run(
                [
                    "tesseract", str(crop_path), "stdout", "--psm", "7", "tsv",
                    "-c", "tessedit_char_whitelist=ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_",
                ],
                check=True,
                text=True,
                capture_output=True,
                timeout=OCR_SUBPROCESS_TIMEOUT_SECONDS,
                env=_ocr_environment(),
            )
        except (OSError, subprocess.SubprocessError) as error:
            raise EvidenceFailure(f"could not OCR screenshot {path}: {error}") from error
    words: list[dict[str, Any]] = []
    try:
        for row in csv.DictReader(io.StringIO(result.stdout), delimiter="\t"):
            if row.get("level") != "5" or not row.get("text"):
                continue
            words.append({
                "text": row["text"],
                "confidence": float(row.get("conf", "-1")),
                "left": int(row["left"]) + crop_left,
                "top": int(row["top"]) + crop_top,
                "width": int(row["width"]),
                "height": int(row["height"]),
            })
    except (ValueError, csv.Error) as error:
        raise EvidenceFailure(f"Tesseract returned malformed TSV for {path}: {error}") from error
    try:
        return validate_screenshot_marker_evidence(
            words, marker, marker_bounds, accent_color, accent_pixels, accent_tolerance, run_id
        )
    except EvidenceFailure as error:
        recognized = [
            {"text": word["text"], "confidence": round(word["confidence"], 1),
             "left": word["left"], "top": word["top"], "width": word["width"], "height": word["height"]}
            for word in words if word["confidence"] >= 0
        ]
        raise EvidenceFailure(f"screenshot {path.name}: {error}; recognized={recognized[:20]}") from error


def normalized_terminal_lines(text: str) -> list[str]:
    text = ANSI_ESCAPE_RE.sub("", text.replace("\r\n", "\n").replace("\r", "\n"))
    text = CONTROL_RE.sub("", text)
    lines: list[str] = []
    for line in text.split("\n"):
        normalized = unicodedata.normalize("NFKC", line.replace("\u00a0", " "))
        normalized = " ".join(normalized.split())
        if normalized:
            lines.append(normalized)
    return lines


def has_exact_terminal_line(text: str, marker: str) -> bool:
    return marker in normalized_terminal_lines(text)


def validate_independent_session_captures(
    history: str,
    screen: str,
    markers: set[str],
    latest_marker: str,
    tag: str,
) -> None:
    if not markers or any(not has_exact_terminal_line(history, marker) for marker in markers):
        raise EvidenceFailure(f"independent a history capture for {tag} lacks a standalone remote output line for every packaged checkpoint")
    if not latest_marker or not has_exact_terminal_line(screen, latest_marker):
        raise EvidenceFailure(f"independent a current-screen capture for {tag} lacks its latest packaged output marker")


def _validate_resize_checkpoint(checkpoint: dict[str, Any], name: str) -> int:
    if checkpoint.get("terminalResizePending") != 0 or checkpoint.get("terminalResizeFailureCount") != 0:
        raise EvidenceFailure(f"{name}: native PTY resize was pending or failed at the screenshot checkpoint")
    resize_acks = checkpoint.get("terminalResizeAckCount")
    if not isinstance(resize_acks, int) or isinstance(resize_acks, bool) or resize_acks < 1:
        raise EvidenceFailure(f"{name}: native PTY resize acknowledgement is missing")
    resize_status = checkpoint.get("terminalResizeStatus")
    if not isinstance(resize_status, str) or not resize_status.endswith("accepted by SSH"):
        raise EvidenceFailure(f"{name}: screenshot was captured before SSH accepted the terminal dimensions")
    return resize_acks


def _validate_fresh_resize_ack_progress(resize_ack_counts: list[int]) -> None:
    if len(resize_ack_counts) < 4:
        raise EvidenceFailure("A→B→C→A resize evidence is incomplete")
    if any(after <= before for before, after in zip(resize_ack_counts[:4], resize_ack_counts[1:4])):
        raise EvidenceFailure("each A→B→C→A attach must receive a fresh native PTY resize acknowledgement")
    if any(after < before for before, after in zip(resize_ack_counts, resize_ack_counts[1:])):
        raise EvidenceFailure("native PTY resize acknowledgement counts must not move backwards")


def _validate_reconnected_resize_ack(checkpoint: dict[str, Any], before_reconnect: int) -> None:
    resize_acks = checkpoint.get("terminalResizeAckCount")
    if not isinstance(resize_acks, int) or isinstance(resize_acks, bool) or resize_acks <= before_reconnect:
        raise EvidenceFailure("reconnected A viewport lacks a fresh native PTY resize acknowledgement")


def _validate_native_expiry_event_timing(timing: dict[str, Any], event: dict[str, Any]) -> None:
    timestamp_keys = (
        "nativeGraceDeadlineEpochMs", "nativeGraceDeadlineElapsedRealtimeMs", "nativeClosedAtElapsedRealtimeMs",
        "nativeGraceExpiryDispatchedAtEpochMs", "nativeGraceExpiryDispatchedAtElapsedRealtimeMs",
        "nativeClosedAtEpochMs", "nativeTransportCloseCompletedAtEpochMs",
        "nativeTransportCloseCompletedAtElapsedRealtimeMs", "atEpochMs",
    )
    timing_keys = (
        "beyondGraceForegroundRequestedElapsedMs", "beyondGraceForegroundRequestedEpochMs",
        "beyondGraceExpiryEventObservedAfterForegroundElapsedMs",
        "beyondGraceExpiryEventObservedAfterForegroundEpochMs",
        "nativeGraceDeadlineEpochMs", "nativeGraceDeadlineElapsedRealtimeMs",
        "nativeGraceExpiryDispatchedAtEpochMs", "nativeGraceExpiryDispatchedAtElapsedRealtimeMs",
        "nativeTransportCloseCompletedAtEpochMs", "nativeTransportCloseCompletedAtElapsedRealtimeMs",
    )
    for key in timestamp_keys:
        if not isinstance(event.get(key), int) or isinstance(event.get(key), bool):
            raise EvidenceFailure(f"native grace event is missing integer timestamp {key}")
    for key in timing_keys:
        if not isinstance(timing.get(key), int) or isinstance(timing.get(key), bool):
            raise EvidenceFailure(f"journey is missing integer timestamp {key}")
    if event.get("nativeSocketClosedAfterClose") is not True:
        raise EvidenceFailure("native SSH socket is not closed after transport close completion")
    if not isinstance(event.get("nativeClientReportedConnectedAfterClose"), bool):
        raise EvidenceFailure("native grace event is missing the diagnostic SSHJ connected state")
    if not isinstance(event.get("nativeRawSocketCloseFallbackUsed"), bool):
        raise EvidenceFailure("native grace event is missing raw socket close fallback evidence")
    for key in (
        "nativeSshjDisconnectErrorClass", "nativeSshjClientCloseErrorClass", "nativeRawSocketCloseErrorClass",
    ):
        if not isinstance(event.get(key), str):
            raise EvidenceFailure(f"native grace event is missing exception class diagnostic {key}")
    if event["nativeSshjDisconnectErrorClass"]:
        raise EvidenceFailure("native grace expiry reported an SSHJ disconnect exception")
    if event["nativeSshjClientCloseErrorClass"]:
        raise EvidenceFailure("native grace expiry reported an SSHJ close exception")
    if event["nativeRawSocketCloseErrorClass"]:
        raise EvidenceFailure("native raw socket close fallback reported an exception")
    if event.get("nativeCleanupExecutorRejectErrorClass") != "":
        raise EvidenceFailure("native grace cleanup executor rejected the close task")
    if event["nativeClosedAtElapsedRealtimeMs"] < event["nativeGraceDeadlineElapsedRealtimeMs"]:
        raise EvidenceFailure("native close handler started before its monotonic grace deadline")
    if event["nativeGraceExpiryDispatchedAtElapsedRealtimeMs"] < event["nativeGraceDeadlineElapsedRealtimeMs"]:
        raise EvidenceFailure("native grace close was dispatched before its monotonic deadline")
    if event["nativeClosedAtElapsedRealtimeMs"] < event["nativeGraceExpiryDispatchedAtElapsedRealtimeMs"]:
        raise EvidenceFailure("native cleanup worker started before grace expiry was dispatched")
    if event["nativeTransportCloseCompletedAtElapsedRealtimeMs"] < event["nativeClosedAtElapsedRealtimeMs"]:
        raise EvidenceFailure("native transport close completion predates the close handler")
    if event["nativeTransportCloseCompletedAtElapsedRealtimeMs"] > timing["beyondGraceForegroundRequestedElapsedMs"]:
        raise EvidenceFailure("native transport close did not complete before foreground was requested")
    if event["nativeTransportCloseCompletedAtElapsedRealtimeMs"] - event["nativeGraceDeadlineElapsedRealtimeMs"] > MAX_NATIVE_CLOSE_COMPLETION_LAG_MS:
        raise EvidenceFailure("native transport close completed more than two seconds after its grace deadline")
    if (
        timing["nativeGraceDeadlineEpochMs"] != event["nativeGraceDeadlineEpochMs"]
        or timing["nativeGraceDeadlineElapsedRealtimeMs"] != event["nativeGraceDeadlineElapsedRealtimeMs"]
        or timing["nativeTransportCloseCompletedAtEpochMs"] != event["nativeTransportCloseCompletedAtEpochMs"]
        or timing["nativeTransportCloseCompletedAtElapsedRealtimeMs"] != event["nativeTransportCloseCompletedAtElapsedRealtimeMs"]
    ):
        raise EvidenceFailure("journey timing did not preserve native deadline and transport close completion values")
    if timing["beyondGraceExpiryEventObservedAfterForegroundElapsedMs"] < timing["beyondGraceForegroundRequestedElapsedMs"]:
        raise EvidenceFailure("the test did not observe the native expiry event after foreground was requested")
    if timing["beyondGraceExpiryEventObservedAfterForegroundEpochMs"] < timing["beyondGraceForegroundRequestedEpochMs"]:
        raise EvidenceFailure("the test did not observe the native expiry event after foreground was requested")
    if not (
        event["nativeClosedAtEpochMs"] <= event["nativeTransportCloseCompletedAtEpochMs"]
        <= event["atEpochMs"]
        <= timing["beyondGraceExpiryEventObservedAfterForegroundEpochMs"]
    ):
        raise EvidenceFailure("native expiry bridge delivery timestamp is outside close completion and post-foreground observation")


def _self_test() -> int:
    with tempfile.TemporaryDirectory(prefix="pocketshell-lifecycle-host-output-") as scratch:
        device_directory = Path(scratch) / "js-selftest"
        device_directory.mkdir()
        default_output = _host_evidence_output_directory(device_directory)
        explicit_output = _host_evidence_output_directory(device_directory, Path(scratch) / "host-evidence")
        if default_output != Path(scratch) / "host-evidence" or explicit_output != default_output:
            print("FAIL: host evidence sidecars do not resolve to the run-level host-evidence directory", file=sys.stderr)
            return 1
        for nested_output in (device_directory, device_directory / "host-evidence"):
            try:
                _host_evidence_output_directory(device_directory, nested_output)
            except EvidenceFailure:
                continue
            print("FAIL: host evidence sidecars were allowed inside the exact device artifact directory", file=sys.stderr)
            return 1
    print("ok [host output 1/3] sidecars default to a sibling host-evidence directory")
    print("ok [host output 2/3] explicit run-level host-evidence directory is accepted")
    print("ok [host output 3/3] sidecars inside device artifact directory are rejected")

    marker = "REMOTE_OUTPUT_JS2861FIX0923_A_SWITCH"
    probes = [
        ("standalone output accepted", f"prompt$ printf '\\n%s\\n' '{marker}'\r\n{marker}\r\nprompt$", True),
        ("ANSI-wrapped standalone output accepted", f"\x1b[32m{marker}\x1b[0m\r\n", True),
        ("command echo alone rejected", f"prompt$ printf '\\n%s\\n' '{marker}'\r\n", False),
        ("unfinished continuation rejected", f"prompt> {marker}\r\n", False),
        ("marker substring rejected", f"prefix-{marker}-suffix\r\n", False),
        ("wrap-split marker rejected", f"{marker[:17]}\r\n{marker[17:]}\r\n", False),
    ]
    for index, (label, text, expected) in enumerate(probes, 1):
        passed = has_exact_terminal_line(text, marker) == expected
        if not passed:
            print(f"FAIL: host marker oracle mutation probe {index}: {label}", file=sys.stderr)
            return 1
        print(f"ok [{index}/{len(probes)}] {label}")

    test_run_id = "lifecycle-marker-self-test"
    screenshot_marker = "REMOTE_OUTPUT_TREASURE_AS"
    marker_bounds = (10, 20, 703, 80)
    screenshot_probes = [
        ("exact standalone screenshot marker accepted", [
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], True),
        ("one-pixel marker-row bottom boundary rejected", [
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 26, "top": 80, "width": 675, "height": 2},
        ], False),
        ("lookalike digit inside readable run token rejected", [
            {"text": "REMOTE_OUTPUT_TREA5URE_AS", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("stale session-list screenshot rejected", [
            {"text": "testuser:js2861-review-0923-a", "confidence": 91.0,
             "left": 31, "top": 31, "width": 600, "height": 37},
        ], False),
        ("command echo outside marker row rejected", [
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 26, "top": 120, "width": 675, "height": 37},
        ], False),
        ("command echo in marker row rejected when not standalone", [
            {"text": "PRINTF_REMOTE_OUTPUT_TREASURE_AS", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("OCR-split printf echo rejected on marker row", [
            {"text": "printf", "confidence": 91.0,
             "left": 26, "top": 31, "width": 80, "height": 37},
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 116, "top": 31, "width": 675, "height": 37},
        ], False),
        ("marker substring rejected", [
            {"text": "REMOTE_OUTPUT_TREASURE_AS_EXTRA", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("arbitrary trailing underscore rejected", [
            {"text": "REMOTE_OUTPUT_TREASURE_AS_", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("punctuation attached to marker rejected", [
            {"text": "REMOTE_OUTPUT_TREASURE_AS.", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("wrong lifecycle phase rejected", [
            {"text": "REMOTE_OUTPUT_TREASURE_BS", "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
        ("trailing cursor recognized as extra token rejected", [
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
            {"text": "I", "confidence": 84.0,
             "left": 704, "top": 31, "width": 7, "height": 37},
        ], False),
        ("edge artifact on marker rejected", [
            {"text": "BREMOTE_OUTPUT_TREASURE_AS", "confidence": 91.0,
             "left": 26, "top": 31, "width": 681, "height": 37},
        ], False),
        ("recognized glyph outside measured crop rejected", [
            {"text": screenshot_marker, "confidence": 91.0,
             "left": 26, "top": 31, "width": 681, "height": 37},
        ], False),
        ("wrap-split marker rejected", [
            {"text": "REMOTE_OUTPUT_0CA", "confidence": 91.0,
             "left": 26, "top": 31, "width": 300, "height": 37},
            {"text": "60FF4FA_AS", "confidence": 91.0,
             "left": 26, "top": 61, "width": 300, "height": 37},
        ], False),
        ("low-confidence OCR rejected", [
            {"text": screenshot_marker, "confidence": 42.0,
             "left": 26, "top": 31, "width": 675, "height": 37},
        ], False),
    ]
    for index, (label, words, expected) in enumerate(screenshot_probes, 1):
        actual, _match = has_confident_screenshot_marker(words, screenshot_marker, marker_bounds)
        if actual != expected:
            print(f"FAIL: screenshot OCR mutation probe {index}: {label}", file=sys.stderr)
            return 1
        print(f"ok [screenshot {index}/{len(screenshot_probes)}] {label}")

    try:
        measured_crop = _marker_text_pixel_bounds(
            {"left": 30.0, "top": 150.0, "right": 381.0, "bottom": 483.0, "devicePixelRatio": 2.625},
            {"left": 39.5, "top": 233.5, "right": 375.5, "bottom": 257.1, "width": 336.0},
            "REMOTE_OUTPUT_TREASUREXX_AS",
            35,
        )
    except EvidenceFailure as error:
        print(f"FAIL: marker text crop geometry self-test: {error}", file=sys.stderr)
        return 1
    expected_crop = (25, 219, 705, 281)
    if measured_crop != expected_crop:
        print(f"FAIL: marker crop was not derived from xterm columns/marker length: {measured_crop}", file=sys.stderr)
        return 1
    print("ok [marker crop] text-only bounds derive from captured xterm row, columns, and marker length")

    expected_accent = _screenshot_marker_accent_rgb(test_run_id, screenshot_marker)
    expected_accent_rgb = tuple(int(channel) for channel in expected_accent.split(","))
    stale_run_accent = _screenshot_marker_accent_rgb(test_run_id + "-stale", screenshot_marker)
    if stale_run_accent == expected_accent:
        print("FAIL: marker accent must differ across run IDs", file=sys.stderr)
        return 1
    print("ok [accent identity] screenshot marker accent is keyed to this run and phase")
    valid_marker_crop = [expected_accent_rgb] * MIN_SCREENSHOT_MARKER_ACCENT_PIXELS
    stale_light_text_crop = [(224, 224, 232)] * (MIN_SCREENSHOT_MARKER_ACCENT_PIXELS * 4)
    if not (
        expected_accent_rgb[0] >= 240
        and expected_accent_rgb[1] >= 224
        and expected_accent_rgb[2] <= 63
    ):
        print("FAIL: screenshot marker accent palette is not bright enough for black marker text", file=sys.stderr)
        return 1
    if sum(_pixel_matches_marker_accent(pixel, test_run_id, screenshot_marker) for pixel in valid_marker_crop) < MIN_SCREENSHOT_MARKER_ACCENT_PIXELS:
        print("FAIL: valid marker crop did not meet the screenshot accent pixel minimum", file=sys.stderr)
        return 1
    if sum(_pixel_matches_marker_accent(pixel, test_run_id, screenshot_marker) for pixel in stale_light_text_crop) >= MIN_SCREENSHOT_MARKER_ACCENT_PIXELS:
        print("FAIL: stale light session-card text met the screenshot accent pixel minimum", file=sys.stderr)
        return 1
    print("ok [accent pixels] valid marker crop passes; stale light session-list crop remains below threshold")

    combined_screenshot_probes = [
        ("accent plus exact standalone marker accepted", screenshot_probes[0][1], expected_accent, 5_000, SCREENSHOT_MARKER_ACCENT_TOLERANCE, True),
        ("blank accent rectangle rejected without OCR text", [], expected_accent, 5_000, SCREENSHOT_MARKER_ACCENT_TOLERANCE, False),
        ("stale session-list OCR rejected despite accent pixels", screenshot_probes[1][1], expected_accent, 5_000, SCREENSHOT_MARKER_ACCENT_TOLERANCE, False),
        ("stale-run screenshot accent rejected", screenshot_probes[0][1], stale_run_accent, 5_000, SCREENSHOT_MARKER_ACCENT_TOLERANCE, False),
        ("exact marker OCR rejected without enough accent pixels", screenshot_probes[0][1], expected_accent, 12, SCREENSHOT_MARKER_ACCENT_TOLERANCE, False),
        ("split printf echo rejected despite accent pixels", screenshot_probes[4][1], expected_accent, 5_000, SCREENSHOT_MARKER_ACCENT_TOLERANCE, False),
        ("wide legacy accent tolerance rejected", screenshot_probes[0][1], expected_accent, 5_000, 24, False),
    ]
    for index, (label, words, accent_color, accent_pixels, accent_tolerance, expected) in enumerate(combined_screenshot_probes, 1):
        try:
            validate_screenshot_marker_evidence(
                words, screenshot_marker, marker_bounds, accent_color, accent_pixels, accent_tolerance, test_run_id
            )
            actual = True
        except EvidenceFailure:
            actual = False
        if actual != expected:
            print(f"FAIL: combined screenshot evidence mutation probe {index}: {label}", file=sys.stderr)
            return 1
        print(f"ok [combined screenshot {index}/{len(combined_screenshot_probes)}] {label}")

    history_markers = {"REMOTE_OUTPUT_JS2861FIX0923_AS", "REMOTE_OUTPUT_JS2861FIX0923_AR"}
    try:
        validate_independent_session_captures(
            "REMOTE_OUTPUT_JS2861FIX0923_AS\nREMOTE_OUTPUT_JS2861FIX0923_AR\n",
            "REMOTE_OUTPUT_JS2861FIX0923_AR\n",
            history_markers,
            "REMOTE_OUTPUT_JS2861FIX0923_AR",
            "self-test-session",
        )
        print("ok [capture 1/2] full history passes while older marker is absent from current screen")
    except EvidenceFailure as error:
        print(f"FAIL: full-history capture positive probe: {error}", file=sys.stderr)
        return 1
    try:
        validate_independent_session_captures(
            "REMOTE_OUTPUT_JS2861FIX0923_AR\n",
            "REMOTE_OUTPUT_JS2861FIX0923_AR\n",
            history_markers,
            "REMOTE_OUTPUT_JS2861FIX0923_AR",
            "self-test-session",
        )
    except EvidenceFailure:
        print("ok [capture 2/2] current-screen-only capture rejected when older output scrolled off")
    else:
        print("FAIL: current-screen-only output satisfied full-history marker gate", file=sys.stderr)
        return 1

    epoch_offset = 0
    timing = {
        "selectedGraceMs": 30_000,
        "sshConnectRequestedEpochMs": 1_000,
        "sshConnectedEpochMs": 2_000,
        "withinGraceBackgroundEpochMs": 10_000,
        "withinGraceForegroundRequestedEpochMs": 11_500,
        "beyondGraceBackgroundEpochMs": 20_000,
        "beyondGraceDeadlineEpochMs": 50_000,
        "nativeGraceDeadlineEpochMs": 50_000,
        "nativeTransportCloseCompletedAtEpochMs": 50_050,
        "beyondGraceForegroundRequestedEpochMs": 62_000,
        "beyondGraceLiveEpochMs": 62_500,
    }
    initial_live_checkpoint_epoch_ms = 8_000
    def sample(at: int, count: int, remote: str = "01001EAC:AAC6") -> dict[str, Any]:
        return {
            "sampledEpochMs": at,
            "count": count,
            "establishedSshConnections": [
                {"family": "tcp", "local": "02001EAC:0016", "remote": remote}
                for _ in range(count)
            ],
            "error": None,
        }

    good_samples = [
        sample(500, 0), sample(900, 0),
        sample(1_300, 1, "01001EAC:CE34"), sample(1_800, 1, "01001EAC:CE34"),
        sample(2_100, 1, "01001EAC:CE42"), sample(5_000, 0),
        sample(6_000, 1, "01001EAC:D55C"), sample(7_500, 1, "01001EAC:D55C"),
        sample(8_500, 1, "01001EAC:D55C"), sample(9_200, 1, "01001EAC:D55C"),
        sample(9_900, 1, "01001EAC:D55C"), sample(10_500, 1, "01001EAC:D55C"),
        sample(11_000, 1, "01001EAC:D55C"), sample(21_000, 1, "01001EAC:D55C"),
        sample(49_000, 1, "01001EAC:D55C"),
        sample(50_500, 1, "01001EAC:D55C"), sample(51_000, 1, "01001EAC:D55C"),
        sample(54_000, 1, "01001EAC:D55C"), sample(54_500, 1, "01001EAC:D55C"),
        sample(55_000, 0), sample(55_500, 0), sample(56_000, 0), sample(60_000, 0), sample(61_000, 0),
        sample(62_800, 1, "01001EAC:ADF0"), sample(63_200, 1, "01001EAC:ADF0"),
        sample(63_600, 1, "01001EAC:ADF0"), sample(64_000, 1, "01001EAC:ADF0"),
        sample(64_500, 0), sample(65_000, 0), sample(65_500, 0),
    ]
    native_resource_close = {
        "connectionId": "reconnected-connection",
        "generationId": "reconnected-generation",
        "disconnectRequestedAtEpochMs": 64_000,
        "disconnectRequestedAtElapsedRealtimeMs": 200_000,
        "snapshotVerifiedAtEpochMs": 64_100,
        "snapshotVerifiedAtElapsedRealtimeMs": 200_100,
        "nativeCloseBoundMs": 2_000,
        "snapshot": {
            "connections": 0, "ptys": 0, "sftpClients": 0, "forwards": 0,
            "activeForwardWorkers": 0, "activeExecStreamReaders": 0,
        },
        "forward": {
            "forwardId": "forward-1", "localPort": 41235,
            "sshBannerVerified": True, "connectionRefusedAfterClose": True,
        },
    }
    validate_host_transport_timeline(
        timing, good_samples, epoch_offset, 0, initial_live_checkpoint_epoch_ms, 64_000
    )
    print("ok [7/15] serialized pin probe and uncertain-mutation reconnect precede stable socket timeline")
    final_close = validate_final_native_resource_close(native_resource_close, good_samples, epoch_offset)
    if final_close["hostSocketCloseLagAfterDisconnectRequestMs"] != 500:
        print("FAIL: final native resource-close timeline did not use the first host zero-socket sample", file=sys.stderr)
        return 1
    jitter_boundary_samples = [
        sample(63_992, 0) if row["sampledEpochMs"] == 64_000 else row
        for row in good_samples
    ]
    jitter_close = validate_final_native_resource_close(native_resource_close, jitter_boundary_samples, epoch_offset)
    if jitter_close["hostSocketCloseLagAfterDisconnectRequestMs"] != -8:
        print("FAIL: final native resource-close timeline did not tolerate boundary clock-offset jitter", file=sys.stderr)
        return 1
    print("ok [native close] physical SSH, PTY, SFTP, forward and worker closure is joined to the Docker socket timeline")
    final_close_mutations = [
        ("native channel leak rejected", {**native_resource_close, "snapshot": {**native_resource_close["snapshot"], "ptys": 1}}, good_samples),
        ("native worker leak rejected", {**native_resource_close, "snapshot": {**native_resource_close["snapshot"], "activeForwardWorkers": 1}}, good_samples),
        ("native close outside two-second bound rejected", {
            **native_resource_close,
            "snapshotVerifiedAtElapsedRealtimeMs": 202_001,
            "snapshotVerifiedAtEpochMs": 66_001,
        }, good_samples),
        ("host socket persisting beyond eight-second close bound rejected", native_resource_close, [
            {**row, "count": 1, "establishedSshConnections": [{"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:ADF0"}]}
            if 64_500 <= row["sampledEpochMs"] <= 73_000 else row
            for row in good_samples
        ]),
        ("SSH socket reopening after final close rejected", native_resource_close, [
            {**row, "count": 1, "establishedSshConnections": [
                {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:ADF0"}
            ]}
            if row["sampledEpochMs"] == 65_000 else row
            for row in good_samples
        ]),
        ("early socket drop outside clock-jitter guard rejected", native_resource_close, [
            sample(63_600, 0) if row["sampledEpochMs"] == 63_600 else row
            for row in good_samples
        ]),
        ("socket reopening after jitter-window close rejected", native_resource_close, [
            sample(63_992, 0) if row["sampledEpochMs"] == 64_000 else (
                sample(64_500, 1, "01001EAC:ADF0") if row["sampledEpochMs"] == 64_500 else row
            )
            for row in good_samples
        ]),
    ]
    for index, (label, altered_close, altered_samples) in enumerate(final_close_mutations, 1):
        try:
            validate_final_native_resource_close(altered_close, altered_samples, epoch_offset)
        except EvidenceFailure:
            print(f"ok [native close {index}/{len(final_close_mutations)}] {label}")
        else:
            print(f"FAIL: final native close mutation probe {index}: {label}", file=sys.stderr)
            return 1

    boundary_summary = {
        "uncertainMutation": {
            "kind": "create-session",
            "oldConnectionId": "old-connection",
            "newConnectionId": "new-connection",
            "initialControllerState": "unknown",
            "reconciledControllerState": "observed-applied",
            "reconnectingPhaseCount": 1,
            "freshListPhaseCount": 1,
            "freshListObservedAtEpochMs": 10,
        },
    }
    boundary_checkpoint = {"connectionId": "new-connection", "capturedAtEpochMs": 20}
    if _validate_uncertain_mutation_live_checkpoint(boundary_summary, "new-connection", boundary_checkpoint) != 20:
        print("FAIL: uncertain-mutation checkpoint validator returned the wrong stable-identity start", file=sys.stderr)
        return 1
    print("ok [uncertain boundary 1/5] first checkpoint binds to the reconciled mutation connection")
    boundary_mutations = [
        (
            "mutation reconnect connection matches the controller snapshot",
            {**boundary_summary, "uncertainMutation": {**boundary_summary["uncertainMutation"], "newConnectionId": "other-connection"}},
            boundary_checkpoint,
        ),
        (
            "checkpoint connection matches the reconciled connection",
            boundary_summary,
            {**boundary_checkpoint, "connectionId": "old-connection"},
        ),
        (
            "only one reconnect and fresh list are allowed",
            {**boundary_summary, "uncertainMutation": {**boundary_summary["uncertainMutation"], "reconnectingPhaseCount": 2}},
            boundary_checkpoint,
        ),
        (
            "checkpoint follows completed fresh list",
            boundary_summary,
            {**boundary_checkpoint, "capturedAtEpochMs": 10},
        ),
    ]
    for index, (label, changed_summary, changed_checkpoint) in enumerate(boundary_mutations, 2):
        try:
            _validate_uncertain_mutation_live_checkpoint(changed_summary, "new-connection", changed_checkpoint)
        except EvidenceFailure:
            print(f"ok [uncertain boundary {index}/5] {label}")
        else:
            print(f"FAIL: uncertain-mutation boundary probe {index}: {label}", file=sys.stderr)
            return 1

    nonzero_device_to_host_offset_ms = 2_762
    shifted_host_samples = [
        {**row, "sampledEpochMs": row["sampledEpochMs"] + nonzero_device_to_host_offset_ms}
        for row in good_samples
    ]
    adjusted_timeline = validate_host_transport_timeline(
        timing,
        shifted_host_samples,
        nonzero_device_to_host_offset_ms,
        0,
        initial_live_checkpoint_epoch_ms,
        64_000,
    )
    if (
        adjusted_timeline["nativeGraceDeadlineHostEpochMs"] != 52_762
        or adjusted_timeline["nativeTransportCloseCompletedHostEpochMs"] != 52_812
        or adjusted_timeline["hostServerSocketDisappearedAtEpochMs"] != 57_762
        or adjusted_timeline["nativeDeadlineToHostSocketDisappearedMs"] != 5_000
    ):
        print("FAIL: nonzero device-to-host offset was mixed into lifecycle elapsed time", file=sys.stderr)
        return 1
    rendered_timeline = render_clock_adjusted_timeline_report(adjusted_timeline)
    if "+5,000 ms after deadline" not in rendered_timeline:
        print("FAIL: generated lifecycle report did not use the clock-adjusted interval", file=sys.stderr)
        return 1
    print("ok [clock] nonzero device-to-host offset keeps deadline and host disappearance in one clock domain")

    def mutate_count(sampled_at: int | tuple[int, ...], count: int) -> list[dict[str, Any]]:
        targets = {sampled_at} if isinstance(sampled_at, int) else set(sampled_at)
        return [
            {
                **row,
                "count": count,
                "establishedSshConnections": [
                    {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:AAC6"}
                    for _ in range(count)
                ],
            } if row["sampledEpochMs"] in targets else row
            for row in good_samples
        ]

    def replace_sample(at: int, sockets: list[dict[str, str]]) -> list[dict[str, Any]]:
        return [
            {**row, "count": len(sockets), "establishedSshConnections": sockets}
            if row["sampledEpochMs"] == at else row
            for row in good_samples
        ]

    original_socket = {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:D55C"}
    reopened_socket = {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:ADF0"}
    duplicate_socket = {"family": "tcp", "local": "02001EAC:0016", "remote": "01001EAC:9ABC"}
    no_close_samples = [
        {**row, "count": 1, "establishedSshConnections": [original_socket]}
        if 50_500 <= row["sampledEpochMs"] <= 61_000 else row
        for row in good_samples
    ]
    late_close_samples = [
        {**row, "count": 1, "establishedSshConnections": [original_socket]}
        if 50_500 <= row["sampledEpochMs"] < 60_000 else row
        for row in good_samples
    ]
    late_close_samples = [
        ({**row, "count": 0, "establishedSshConnections": []}
         if row["sampledEpochMs"] in (60_000, 61_000) else row)
        for row in late_close_samples
    ]
    reopened_after_close = replace_sample(56_000, [reopened_socket])
    steady_identity_switch = replace_sample(10_500, [reopened_socket])
    overlapping_setup_sockets = replace_sample(6_000, [original_socket, duplicate_socket])
    reconnect_before_foreground = replace_sample(54_500, [original_socket, reopened_socket])
    mutations = [
        ("within-grace socket drop or stable identity switch rejected", [
            mutate_count(10_500, 0), steady_identity_switch,
        ]),
        ("socket still open until foreground rejected", [no_close_samples]),
        ("server-side close beyond eight-second bound rejected", [late_close_samples]),
        ("simultaneous sockets rejected during setup and before foreground", [
            overlapping_setup_sockets, reconnect_before_foreground,
        ]),
        ("socket reopening in background after close rejected", [reopened_after_close]),
        ("missing post-expiry reconnect rejected", [mutate_count((62_800, 63_200), 0)]),
        ("loopback-only stream rejected", [[
            dict(row, establishedSshConnections=[
                {"family": "tcp", "local": "02001EAC:0016", "remote": "0100007F:0016"}
                for _ in row["establishedSshConnections"]
            ]) if row["count"] else row
            for row in good_samples
        ]]),
        ("early selected deadline rejected", [dict(timing, nativeGraceDeadlineEpochMs=47_000)]),
    ]
    for index, (label, scenarios) in enumerate(mutations, 8):
        for altered in scenarios:
            try:
                if label == "early selected deadline rejected":
                    validate_host_transport_timeline(
                        altered, good_samples, epoch_offset, 0, initial_live_checkpoint_epoch_ms, 64_000
                    )
                else:
                    validate_host_transport_timeline(
                        timing, altered, epoch_offset, 0, initial_live_checkpoint_epoch_ms, 64_000
                    )
            except EvidenceFailure:
                continue
            print(f"FAIL: host socket timeline mutation probe {index}: {label}", file=sys.stderr)
            return 1
        print(f"ok [{index}/15] {label}")
    resize_checkpoint = {
        "terminalResizePending": 0,
        "terminalResizeAckCount": 5,
        "terminalResizeFailureCount": 0,
        "terminalResizeStatus": "35 × 13 accepted by SSH",
    }
    try:
        _validate_resize_checkpoint(resize_checkpoint, "switch-a")
        _validate_fresh_resize_ack_progress([5, 6, 7, 8, 8, 8])
    except EvidenceFailure as error:
        print(f"FAIL: fresh native resize acknowledgement accepted case: {error}", file=sys.stderr)
        return 1
    print("ok [16/23] accepted native resize and fresh attach/reconnect acknowledgements pass")
    resize_mutations = [
        ("missing resize acknowledgement rejected", {**resize_checkpoint, "terminalResizeAckCount": 0}),
        ("pending resize rejected", {**resize_checkpoint, "terminalResizePending": 1}),
        ("failed resize rejected", {**resize_checkpoint, "terminalResizeFailureCount": 1}),
        ("local fit without SSH acknowledgement rejected", {**resize_checkpoint, "terminalResizeStatus": "35 × 13 (local fit)"}),
    ]
    for index, (label, altered) in enumerate(resize_mutations, 17):
        try:
            _validate_resize_checkpoint(altered, "switch-a")
        except EvidenceFailure:
            print(f"ok [{index}/23] {label}")
        else:
            print(f"FAIL: host resize evidence mutation probe {index}: {label}", file=sys.stderr)
            return 1
    try:
        _validate_fresh_resize_ack_progress([5, 6, 6, 8])
    except EvidenceFailure:
        print("ok [21/23] reused resize acknowledgement across A→B→C→A rejected")
    else:
        print("FAIL: host resize evidence accepted a reused A→B→C→A acknowledgement", file=sys.stderr)
        return 1
    _validate_reconnected_resize_ack({"terminalResizeAckCount": 9}, 8)
    print("ok [22/23] fresh native resize acknowledgement after reconnect passes")
    try:
        _validate_reconnected_resize_ack({"terminalResizeAckCount": 8}, 8)
    except EvidenceFailure:
        print("ok [23/23] stale pre-expiry resize acknowledgement rejected after reconnect")
    else:
        print("FAIL: host resize evidence accepted a pre-expiry acknowledgement after reconnect", file=sys.stderr)
        return 1
    synthetic_timing = {
        "beyondGraceForegroundRequestedElapsedMs": 4_000,
        "beyondGraceForegroundRequestedEpochMs": 4_000,
        "beyondGraceExpiryEventObservedAfterForegroundElapsedMs": 4_100,
        "beyondGraceExpiryEventObservedAfterForegroundEpochMs": 4_100,
        "nativeGraceDeadlineEpochMs": 3_000,
        "nativeGraceDeadlineElapsedRealtimeMs": 3_000,
        "nativeGraceExpiryDispatchedAtEpochMs": 3_000,
        "nativeGraceExpiryDispatchedAtElapsedRealtimeMs": 3_000,
        "nativeTransportCloseCompletedAtEpochMs": 3_002,
        "nativeTransportCloseCompletedAtElapsedRealtimeMs": 3_002,
    }
    synthetic_event = {
        "nativeGraceDeadlineEpochMs": 3_000,
        "nativeGraceDeadlineElapsedRealtimeMs": 3_000,
        "nativeGraceExpiryDispatchedAtEpochMs": 3_000,
        "nativeGraceExpiryDispatchedAtElapsedRealtimeMs": 3_000,
        "nativeClosedAtEpochMs": 3_001,
        "nativeClosedAtElapsedRealtimeMs": 3_001,
        "nativeTransportCloseCompletedAtEpochMs": 3_002,
        "nativeTransportCloseCompletedAtElapsedRealtimeMs": 3_002,
        "nativeSocketClosedAfterClose": True,
        "nativeClientReportedConnectedAfterClose": True,
        "nativeRawSocketCloseFallbackUsed": True,
        "nativeSshjDisconnectErrorClass": "",
        "nativeSshjClientCloseErrorClass": "",
        "nativeRawSocketCloseErrorClass": "",
        "nativeCleanupExecutorRejectErrorClass": "",
        "atEpochMs": 3_003,
    }
    _validate_native_expiry_event_timing(synthetic_timing, synthetic_event)
    print("ok [24/32] background event timing and physical socket closure pass despite SSHJ's connected-state diagnostic")
    late_close_event = {
        **synthetic_event,
        "nativeTransportCloseCompletedAtEpochMs": 5_001,
        "nativeTransportCloseCompletedAtElapsedRealtimeMs": 5_001,
        "atEpochMs": 5_002,
    }
    late_close_timing = {
        **synthetic_timing,
        "beyondGraceForegroundRequestedElapsedMs": 6_000,
        "beyondGraceForegroundRequestedEpochMs": 6_000,
        "beyondGraceExpiryEventObservedAfterForegroundElapsedMs": 6_100,
        "beyondGraceExpiryEventObservedAfterForegroundEpochMs": 6_100,
        "nativeTransportCloseCompletedAtEpochMs": 5_001,
        "nativeTransportCloseCompletedAtElapsedRealtimeMs": 5_001,
    }
    for index, (label, altered_timing, altered_event) in enumerate((
        ("bridge delivery before transport close completion rejected", synthetic_timing, {**synthetic_event, "atEpochMs": 3_001}),
        ("grace expiry dispatch before deadline rejected", synthetic_timing, {
            **synthetic_event,
            "nativeGraceExpiryDispatchedAtElapsedRealtimeMs": 2_999,
            "nativeGraceExpiryDispatchedAtEpochMs": 2_999,
        }),
        ("cleanup worker started before dispatch rejected", synthetic_timing, {
            **synthetic_event,
            "nativeClosedAtElapsedRealtimeMs": 2_999,
        }),
        ("observation before foreground rejected", {
            **synthetic_timing,
            "beyondGraceExpiryEventObservedAfterForegroundElapsedMs": 3_999,
        }, synthetic_event),
        ("native close completion over two seconds late rejected", late_close_timing, late_close_event),
        ("native socket still open after close rejected", synthetic_timing, {**synthetic_event, "nativeSocketClosedAfterClose": False}),
        ("SSHJ main-thread network exception rejected", synthetic_timing, {**synthetic_event, "nativeSshjDisconnectErrorClass": "NetworkOnMainThreadException"}),
        ("cleanup executor rejection rejected", synthetic_timing, {**synthetic_event, "nativeCleanupExecutorRejectErrorClass": "RejectedExecutionException"}),
    ), 25):
        try:
            _validate_native_expiry_event_timing(altered_timing, altered_event)
        except EvidenceFailure:
            print(f"ok [{index}/32] {label}")
        else:
            print(f"FAIL: native grace timestamp mutation probe {index}: {label}", file=sys.stderr)
            return 1
    print("PASS: exact output/history, native resize, physical socket close timing, and host transport timeline guards (32/32)")
    ocr_calls: list[tuple[list[str], dict[str, Any]]] = []
    real_subprocess_run, real_which = subprocess.run, shutil.which

    def recording_run(command: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
        ocr_calls.append((command, kwargs))
        if command[0].endswith("convert"):
            Path(command[-1]).write_bytes(b"crop")
        return subprocess.CompletedProcess(command, 0, "level\tleft\ttop\twidth\theight\tconf\ttext\n", "")

    with tempfile.TemporaryDirectory(prefix="pocketshell-ocr-env-self-test-") as temporary:
        screenshot = Path(temporary) / "viewport.png"
        screenshot.write_bytes(b"\x89PNG\r\n\x1a\n" + struct.pack(">I", 13) + b"IHDR" + struct.pack(">II", 1080, 2400)
                               + b"\x08\x02\x00\x00\x00" + bytes(64))
        subprocess.run, shutil.which = recording_run, (lambda name: f"/usr/bin/{name}")  # type: ignore[assignment]
        try:
            _screenshot_marker_ocr(screenshot, "MARKER", (10, 10, 200, 40), "#000000", 1, 0, "ocr-env-self-test")
        except EvidenceFailure:
            pass
        finally:
            subprocess.run, shutil.which = real_subprocess_run, real_which  # type: ignore[assignment]
    ocr_commands = [(command[0].rsplit("/", 1)[-1], command, kwargs) for command, kwargs in ocr_calls]
    tesseract_commands = [command for name, command, _ in ocr_commands if name == "tesseract"]
    if (
        [name for name, _, _ in ocr_commands] != ["convert", "tesseract"]
        or len(tesseract_commands) != 1
        or "--psm" not in tesseract_commands[0]
        or tesseract_commands[0][tesseract_commands[0].index("--psm") + 1] != "7"
        or any(
            kwargs.get("env", {}).get("OMP_THREAD_LIMIT") != "1"
            or not 60 <= kwargs.get("timeout", 0) <= OCR_SUBPROCESS_TIMEOUT_SECONDS
            for _, _, kwargs in ocr_commands
        )
    ):
        print(f"FAIL: screenshot OCR must run single-threaded single-line (--psm 7) with a bounded load-tolerant timeout: {ocr_commands}",
              file=sys.stderr)
        return 1
    print("ok [ocr under load] marker crop and Tesseract (--psm 7) run with OMP_THREAD_LIMIT=1 and a bounded timeout")
    tag_a, tag_b, tag_c = "metadata-a", "metadata-b", "metadata-c"
    rows = {
        tag: {"tag": tag, "id": f"00000000-0000-4000-8000-00000000000{index}"}
        for index, tag in enumerate((tag_a, tag_b, tag_c), 1)
    }
    metadata_rows = [
        {
            "stage": "initial-a-unknown", "rowPresent": True, "rowId": rows[tag_a]["id"], "tag": tag_a,
            "agent": "", "rowIdentity": "", "rowState": "", "rowIdentityAria": "", "rowStateAria": "",
            "selectedAgent": "", "selectedState": "", "contextIdentity": "", "contextState": "",
            "contextIdentityAria": "", "contextStateAria": "",
        },
        {
            "stage": "initial-b-unknown", "rowPresent": True, "rowId": rows[tag_b]["id"], "tag": tag_b,
            "agent": "", "rowIdentity": "", "rowState": "", "rowIdentityAria": "", "rowStateAria": "",
            "selectedAgent": "", "selectedState": "", "contextIdentity": "", "contextState": "",
            "contextIdentityAria": "", "contextStateAria": "",
        },
        {"stage": "initial-c-unknown", "rowPresent": True, "rowId": rows[tag_c]["id"], "tag": tag_c, "agent": "",
         "rowIdentity": "", "rowState": "", "rowIdentityAria": "", "rowStateAria": ""},
        {
            "stage": "late-a-reported", "rowPresent": True, "rowId": rows[tag_a]["id"], "tag": tag_a,
            "agent": "claude", "state": "waiting", "source": "reported", "rowIdentity": "Claude Code",
            "rowState": "Waiting", "rowIdentityAria": "Claude Code agent", "rowStateAria": "Agent state: Waiting",
            "selectedTag": tag_a, "selectedAgent": "Claude Code", "selectedState": "waiting",
            "contextIdentity": "Claude Code", "contextState": "Waiting",
            "contextIdentityAria": "Claude Code agent", "contextStateAria": "Agent state: Waiting",
        },
        {
            "stage": "list-a-and-b-reported", "rowPresent": True, "rowId": rows[tag_b]["id"], "tag": tag_b,
            "agent": "codex", "state": "idle", "source": "reported", "rowIdentity": "Codex", "rowState": "Idle",
            "rowIdentityAria": "Codex agent", "rowStateAria": "Agent state: Idle",
            "selectedTag": tag_b, "selectedAgent": "Codex", "selectedState": "idle",
            "contextIdentity": "Codex", "contextState": "Idle",
            "contextIdentityAria": "Codex agent", "contextStateAria": "Agent state: Idle",
            "otherSession": {"tag": tag_a, "agent": "claude", "state": "waiting", "source": "reported",
                              "identity": "Claude Code", "stateLabel": "Waiting",
                              "identityAria": "Claude Code agent", "stateAria": "Agent state: Waiting"},
        },
        {
            "stage": "selected-b-codex-idle", "rowPresent": False, "tag": tag_b, "selectedTag": tag_b,
            "agent": "codex", "state": "idle", "source": "reported", "selectedKind": "codex",
            "selectedAgent": "Codex", "selectedState": "idle", "contextIdentity": "Codex", "contextState": "Idle",
            "contextIdentityAria": "Codex agent", "contextStateAria": "Agent state: Idle",
        },
        {
            "stage": "selected-a-claude-waiting", "rowPresent": False, "tag": tag_a, "selectedTag": tag_a,
            "agent": "claude", "state": "waiting", "source": "reported", "selectedKind": "claude",
            "selectedAgent": "Claude Code", "selectedState": "waiting", "contextIdentity": "Claude Code",
            "contextState": "Waiting", "contextIdentityAria": "Claude Code agent",
            "contextStateAria": "Agent state: Waiting",
        },
        {
            "stage": "selected-c-unknown", "rowPresent": False, "tag": tag_c, "selectedTag": tag_c,
            "agent": "", "source": "heuristic", "rowIdentity": "", "rowState": "", "selectedKind": "",
            "selectedAgent": "", "selectedState": "", "contextIdentity": "", "contextState": "",
            "rowIdentityAria": "", "rowStateAria": "", "contextIdentityAria": "", "contextStateAria": "",
        },
    ]
    screenshot_expectations = {
        "agent-list-a-b-reported.png": (tag_b, "sessions-list"),
        "agent-selected-codex-idle.png": (tag_b, "selected-terminal"),
        "agent-selected-claude-waiting.png": (tag_a, "selected-terminal"),
        "agent-selected-unknown-shell.png": (tag_c, "selected-terminal"),
    }
    screenshot_records: list[dict[str, Any]] = []
    png_header = b"\x89PNG\r\n\x1a\n" + struct.pack(">I", 13) + b"IHDR" + struct.pack(">II", 1080, 2400) + b"\x08\x02\x00\x00\x00"
    with tempfile.TemporaryDirectory(prefix="pocketshell-agent-metadata-self-test-") as temporary:
        directory = Path(temporary)
        for name, (tag, surface) in screenshot_expectations.items():
            data = png_header + bytes(1_024)
            (directory / name).write_bytes(data)
            screenshot_records.append({
                "file": name, "tag": tag, "surface": surface, "width": 1080, "height": 2400,
                "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest(), "capturedAtEpochMs": 1,
            })
        metadata_summary = {"agentMetadata": metadata_rows, "agentMetadataScreenshots": screenshot_records}
        try:
            _validate_agent_metadata(metadata_summary, rows, directory)
        except EvidenceFailure as error:
            print(f"FAIL: host agent metadata positive evidence probe: {error}", file=sys.stderr)
            return 1
        wrong_target = json.loads(json.dumps(metadata_summary))
        next(record for record in wrong_target["agentMetadata"] if record["stage"] == "selected-b-codex-idle")["selectedTag"] = tag_a
        try:
            _validate_agent_metadata(wrong_target, rows, directory)
        except EvidenceFailure:
            print("ok [agent metadata] host-reported A/B states, unknown C, target binding, and full-screen artifact set pass")
            print("ok [agent metadata mutation] B evidence carrying A's selected tag is rejected")
        else:
            print("FAIL: agent metadata checker accepted B evidence carrying A's selected tag", file=sys.stderr)
            return 1
    return 0


def _remote_address(socket: dict[str, Any]) -> str:
    family = socket.get("family")
    remote = socket.get("remote")
    if family not in ("tcp", "tcp6") or not isinstance(remote, str) or ":" not in remote:
        raise EvidenceFailure("host socket sample contains an invalid remote address")
    encoded = remote.rsplit(":", 1)[0]
    try:
        if family == "tcp":
            if len(encoded) != 8:
                raise ValueError("IPv4 address must be eight hex digits")
            address = ipaddress.IPv4Address(bytes.fromhex(encoded)[::-1])
        else:
            if len(encoded) != 32:
                raise ValueError("IPv6 address must be 32 hex digits")
            packed = b"".join(bytes.fromhex(encoded[index:index + 8])[::-1] for index in range(0, 32, 8))
            address = ipaddress.IPv6Address(packed)
    except (ValueError, ipaddress.AddressValueError) as error:
        raise EvidenceFailure(f"host socket sample has a malformed remote address: {remote}") from error
    return str(address)


def _is_loopback_socket(socket: dict[str, Any]) -> bool:
    address = ipaddress.ip_address(_remote_address(socket))
    return address.is_loopback or (isinstance(address, ipaddress.IPv6Address)
                                   and address.ipv4_mapped is not None
                                   and address.ipv4_mapped.is_loopback)


def _socket_identity(socket: dict[str, Any]) -> tuple[str, str, str]:
    family = socket.get("family")
    local = socket.get("local")
    remote = socket.get("remote")
    if any(not isinstance(value, str) or not value for value in (family, local, remote)):
        raise EvidenceFailure("host socket sample contains an incomplete established connection")
    return family, local, remote


def _validate_uncertain_mutation_live_checkpoint(
    summary: dict[str, Any], initial_connection: str, checkpoint: dict[str, Any]
) -> int:
    mutation = summary.get("uncertainMutation")
    if not isinstance(mutation, dict):
        raise EvidenceFailure("uncertain-mutation reconciliation is missing from the lifecycle summary")
    old_connection = mutation.get("oldConnectionId")
    new_connection = mutation.get("newConnectionId")
    if (
        not isinstance(old_connection, str)
        or not old_connection
        or not isinstance(new_connection, str)
        or not new_connection
        or old_connection == new_connection
        or new_connection != initial_connection
        or checkpoint.get("connectionId") != initial_connection
    ):
        raise EvidenceFailure("first live-session connection is not the uncertain-mutation reconnect")
    if (
        mutation.get("kind") != "create-session"
        or mutation.get("initialControllerState") != "unknown"
        or mutation.get("reconciledControllerState") != "observed-applied"
        or mutation.get("reconnectingPhaseCount") != 1
        or mutation.get("freshListPhaseCount") != 1
    ):
        raise EvidenceFailure("uncertain mutation did not reconcile through exactly one reconnect and fresh list")
    checkpoint_epoch = checkpoint.get("capturedAtEpochMs")
    fresh_list_observed_epoch = mutation.get("freshListObservedAtEpochMs")
    if (
        not isinstance(checkpoint_epoch, int)
        or isinstance(checkpoint_epoch, bool)
        or not isinstance(fresh_list_observed_epoch, int)
        or isinstance(fresh_list_observed_epoch, bool)
        or checkpoint_epoch <= fresh_list_observed_epoch
    ):
        raise EvidenceFailure("initial live-session checkpoint does not follow uncertain-mutation reconciliation")
    return checkpoint_epoch


def validate_host_transport_timeline(
    timing: dict[str, Any],
    samples: list[dict[str, Any]],
    device_to_host_offset_ms: int,
    selected_grace_ms: int,
    initial_live_checkpoint_epoch_ms: int,
    reconnected_checkpoint_epoch_ms: int,
) -> dict[str, Any]:
    def number(key: str) -> int:
        value = timing.get(key)
        if not isinstance(value, int) or isinstance(value, bool):
            raise EvidenceFailure(f"lifecycle timeline is missing integer {key}")
        return value

    grace = number("selectedGraceMs")
    if grace != 30_000 or selected_grace_ms not in (0, grace):
        raise EvidenceFailure("host timeline must prove the persisted selected 30-second grace setting")
    connect_requested = number("sshConnectRequestedEpochMs") + device_to_host_offset_ms
    connected = number("sshConnectedEpochMs") + device_to_host_offset_ms
    initial_live_checkpoint = initial_live_checkpoint_epoch_ms + device_to_host_offset_ms
    within_background = number("withinGraceBackgroundEpochMs") + device_to_host_offset_ms
    within_foreground = number("withinGraceForegroundRequestedEpochMs") + device_to_host_offset_ms
    beyond_background = number("beyondGraceBackgroundEpochMs") + device_to_host_offset_ms
    beyond_deadline = number("nativeGraceDeadlineEpochMs") + device_to_host_offset_ms
    native_close_completed = number("nativeTransportCloseCompletedAtEpochMs") + device_to_host_offset_ms
    beyond_foreground = number("beyondGraceForegroundRequestedEpochMs") + device_to_host_offset_ms
    beyond_live = number("beyondGraceLiveEpochMs") + device_to_host_offset_ms

    if not 0 < connected - connect_requested < 120_000:
        raise EvidenceFailure("the initial SSH socket must be opened after the packaged connect request")
    if not connected <= initial_live_checkpoint < within_background - 250:
        raise EvidenceFailure("the first post-mutation live-session checkpoint must precede backgrounding")
    if not 0 < within_foreground - within_background < grace:
        raise EvidenceFailure("the within-grace return must happen before the selected grace deadline")
    if not grace - 1_000 <= beyond_deadline - beyond_background <= grace + 1_000:
        raise EvidenceFailure("the beyond-grace deadline does not match the selected grace window")
    if abs(number("nativeGraceDeadlineEpochMs") - number("beyondGraceDeadlineEpochMs")) > 2_000:
        raise EvidenceFailure("native transport deadline does not match the selected grace window")
    if beyond_foreground < beyond_deadline + 1_000:
        raise EvidenceFailure("the beyond-grace foreground request did not cross the selected deadline")
    if not 0 <= native_close_completed - beyond_deadline <= MAX_NATIVE_CLOSE_COMPLETION_LAG_MS:
        raise EvidenceFailure("native transport close completion was outside the bounded grace-deadline window")
    if beyond_foreground < native_close_completed + MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS + MIN_HOST_ZERO_SOCKET_STABILITY_MS:
        raise EvidenceFailure("foreground began before the bounded host close-observation window had enough time")
    if beyond_live <= beyond_foreground:
        raise EvidenceFailure("the app reported a live reconnect before foreground was requested")

    ordered = sorted(samples, key=lambda row: row.get("sampledEpochMs", -1))
    if len(ordered) < 8:
        raise EvidenceFailure("the independent Docker socket watcher recorded too few samples")
    previous_epoch = -1
    normalized: list[dict[str, Any]] = []
    for raw_sample in ordered:
        sample = dict(raw_sample)
        sampled_at = sample.get("sampledEpochMs")
        count = sample.get("count")
        if not isinstance(sampled_at, int) or sampled_at <= previous_epoch:
            raise EvidenceFailure("host socket samples have missing or non-increasing timestamps")
        previous_epoch = sampled_at
        if sample.get("error"):
            raise EvidenceFailure(f"host socket watcher had an error: {sample['error']}")
        sockets = sample.get("establishedSshConnections")
        if not isinstance(count, int) or count < 0 or not isinstance(sockets, list) or count != len(sockets):
            raise EvidenceFailure("host socket watcher sample has an invalid established SSH count")
        if any(not isinstance(sock, dict) for sock in sockets):
            raise EvidenceFailure("host socket watcher sample contains a malformed socket")
        nonloopback = [sock for sock in sockets if not _is_loopback_socket(sock)]
        sample["lifecycleSockets"] = nonloopback
        sample["lifecycleSocketIds"] = {_socket_identity(sock) for sock in nonloopback}
        sample["lifecycleCount"] = len(nonloopback)
        sample["ignoredLoopbackCount"] = len(sockets) - len(nonloopback)
        normalized.append(sample)
    ordered = normalized

    baseline_samples = [row for row in ordered if row["sampledEpochMs"] < connect_requested]
    if len(baseline_samples) < 2:
        raise EvidenceFailure("socket watcher must record a stable baseline before the app SSH connect")
    baseline = baseline_samples[-1]["lifecycleCount"]
    baseline_set = baseline_samples[-1]["lifecycleSocketIds"]
    if baseline_samples[-2]["lifecycleCount"] != baseline or baseline_samples[-2]["lifecycleSocketIds"] != baseline_set:
        raise EvidenceFailure("Docker SSH baseline changed before the packaged app connected")
    if baseline != 0:
        raise EvidenceFailure("a non-loopback SSH client was already connected to the dedicated fixture before this run")

    def interval(start: int, end: int) -> list[dict[str, Any]]:
        return [row for row in ordered if start <= row["sampledEpochMs"] <= end]

    setup_samples = interval(connect_requested, initial_live_checkpoint)
    if len(setup_samples) < 2:
        raise EvidenceFailure("host socket watcher has too few samples during connect and mutation reconciliation")
    overlapping_setup = [row for row in setup_samples if row["lifecycleCount"] > baseline + 1]
    if overlapping_setup:
        raise EvidenceFailure(
            "connect and mutation reconciliation opened multiple simultaneous non-loopback SSH sockets: "
            f"{[(row['sampledEpochMs'], row['lifecycleCount']) for row in overlapping_setup[:3]]}"
        )
    if not any(row["lifecycleCount"] == baseline + 1 for row in setup_samples):
        raise EvidenceFailure("no packaged SSH socket was observed before the first live-session checkpoint")

    setup_socket_handoffs: list[dict[str, Any]] = []
    previous_setup_identities: set[tuple[str, str, str]] | None = None
    for row in setup_samples:
        identities = row["lifecycleSocketIds"] - baseline_set
        if identities != previous_setup_identities:
            setup_socket_handoffs.append({
                "sampledHostEpochMs": row["sampledEpochMs"],
                "socketIdentities": [list(identity) for identity in sorted(identities)],
            })
            previous_setup_identities = identities

    def require_count(label: str, start: int, end: int, expected: int, minimum: int) -> list[dict[str, Any]]:
        observed = interval(start, end)
        if len(observed) < minimum:
            raise EvidenceFailure(f"host socket watcher has too few samples for {label}")
        wrong = [row for row in observed if row["lifecycleCount"] != expected]
        if wrong:
            raise EvidenceFailure(
                f"host SSH connection count changed during {label}: expected {expected}, observed "
                f"{[(row['sampledEpochMs'], row['lifecycleCount']) for row in wrong[:3]]}"
            )
        return observed

    def require_original_socket(label: str, start: int, end: int, minimum: int, expected: set[tuple[str, str, str]] | None = None) -> set[tuple[str, str, str]]:
        observed = interval(start, end)
        if len(observed) < minimum:
            raise EvidenceFailure(f"host socket watcher has too few samples for {label}")
        identity = expected
        for row in observed:
            socket_ids = row["lifecycleSocketIds"]
            added = socket_ids - baseline_set
            if len(added) != 1 or len(socket_ids) != baseline + 1:
                raise EvidenceFailure(f"{label} did not have exactly one new non-loopback SSH socket")
            if identity is None:
                identity = added
            if added != identity:
                raise EvidenceFailure(f"{label} changed the original SSH socket identity")
        assert identity is not None
        return identity

    original_socket = require_original_socket(
        "steady live session after uncertain-mutation reconciliation",
        initial_live_checkpoint,
        within_background - 250,
        2,
    )
    require_original_socket("within-grace background", within_background - 250, within_foreground + 250, 2, original_socket)
    require_original_socket("beyond-grace session before deadline", beyond_background + 1_000, beyond_deadline - 500, 2, original_socket)
    expiry_observation_start = beyond_deadline + 500
    expiry_observation_end = beyond_foreground - 250
    expiry_samples = interval(expiry_observation_start, expiry_observation_end)
    if len(expiry_samples) < 4:
        raise EvidenceFailure("host socket watcher has too few samples to observe expiry and pre-foreground disconnect")
    original_identity = next(iter(original_socket))
    socket_gone_at: int | None = None
    zero_socket_samples: list[dict[str, Any]] = []
    for row in expiry_samples:
        identities = row["lifecycleSocketIds"] - baseline_set
        if row["lifecycleCount"] == baseline:
            socket_gone_at = row["sampledEpochMs"] if socket_gone_at is None else socket_gone_at
            zero_socket_samples.append(row)
            continue
        if socket_gone_at is not None:
            raise EvidenceFailure("an SSH socket reopened while the app was still backgrounded after the expired socket closed")
        if row["lifecycleCount"] != baseline + 1 or identities != {original_identity}:
            raise EvidenceFailure("background expiry opened a new or ambiguous SSH socket before foreground")
    if socket_gone_at is None:
        raise EvidenceFailure("the original Docker SSH socket remained ESTABLISHED until foreground was requested")
    host_close_lag = socket_gone_at - native_close_completed
    if host_close_lag < 0:
        raise EvidenceFailure("host socket disappeared before native transport close completed")
    if host_close_lag > MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS:
        raise EvidenceFailure(
            f"host SSH socket remained ESTABLISHED for {host_close_lag}ms after native close completion "
            f"(limit {MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS}ms)"
        )
    if len(zero_socket_samples) < 3 or zero_socket_samples[-1]["sampledEpochMs"] - zero_socket_samples[0]["sampledEpochMs"] < MIN_HOST_ZERO_SOCKET_STABILITY_MS:
        raise EvidenceFailure("the fixture had fewer than one second of stable zero-socket samples before foreground")
    reconnected_checkpoint = reconnected_checkpoint_epoch_ms + device_to_host_offset_ms
    if reconnected_checkpoint <= beyond_live:
        raise EvidenceFailure("reconnected terminal checkpoint predates the foreground reconnect")
    reconnected_samples = require_count("reconnected SSH session", beyond_live - 500, reconnected_checkpoint, baseline + 1, 1)
    reconnected_sockets = {
        tuple(sorted(row["lifecycleSocketIds"] - baseline_set))
        for row in reconnected_samples
    }


    if len(reconnected_sockets) != 1 or len(next(iter(reconnected_sockets))) != 1:
        raise EvidenceFailure("post-expiry SSH socket identity changed or was ambiguous")
    reconnected_identity = next(iter(reconnected_sockets))[0]
    if reconnected_identity == original_identity:
        raise EvidenceFailure("post-expiry reconnect reused the expired TCP socket identity")
    original_peer = _remote_address({"family": original_identity[0], "remote": original_identity[2]})
    reconnected_peer = _remote_address({"family": reconnected_identity[0], "remote": reconnected_identity[2]})
    if original_peer != reconnected_peer:
        raise EvidenceFailure("post-expiry SSH reconnect used a different Docker gateway peer")
    clock_adjusted_timeline = {
        "deviceToHostEpochOffsetMs": device_to_host_offset_ms,
        "nativeGraceDeadlineHostEpochMs": beyond_deadline,
        "nativeTransportCloseCompletedHostEpochMs": native_close_completed,
        "hostServerSocketDisappearedAtEpochMs": socket_gone_at,
        "nativeDeadlineToNativeCloseCompleteMs": native_close_completed - beyond_deadline,
        "nativeDeadlineToHostSocketDisappearedMs": socket_gone_at - beyond_deadline,
        "nativeCloseCompleteToHostSocketDisappearedMs": socket_gone_at - native_close_completed,
    }
    clock_adjusted_timeline["summary"] = (
        "Applied device-to-host epoch offset of "
        f"{device_to_host_offset_ms} ms: native deadline {beyond_deadline}, "
        f"transport close completion {native_close_completed}, server ESTABLISHED disappearance {socket_gone_at}; "
        f"deadline-to-disappearance {socket_gone_at - beyond_deadline} ms "
        f"({socket_gone_at - native_close_completed} ms after transport close completion)."
    )
    return {
        "source": "Docker container /proc/net/tcp and /proc/net/tcp6, ESTABLISHED local port 22",
        "deviceToHostEpochOffsetMs": device_to_host_offset_ms,
        "initialLiveSessionCheckpointHostEpochMs": initial_live_checkpoint,
        "setupSocketHandoffs": setup_socket_handoffs,
        "maximumSetupEstablishedConnections": max(row["lifecycleCount"] for row in setup_samples),
        "baselineEstablishedConnections": baseline,
        "liveEstablishedConnections": baseline + 1,
        "ignoredLoopbackHealthChecks": sum(row["ignoredLoopbackCount"] for row in ordered),
        "expiredSocketIdentity": list(original_identity),
        "reconnectedSocketIdentity": list(reconnected_identity),
        "dockerGatewayPeer": original_peer,
        "withinGraceSamples": len(interval(within_background - 250, within_foreground + 250)),
        "expiredBeforeForegroundSamples": len(expiry_samples),
        "nativeGraceDeadlineHostEpochMs": beyond_deadline,
        "nativeTransportCloseCompletedHostEpochMs": native_close_completed,
        "hostServerSocketDisappearedAtEpochMs": socket_gone_at,
        "nativeDeadlineToNativeCloseCompleteMs": number("nativeTransportCloseCompletedAtEpochMs") - number("nativeGraceDeadlineEpochMs"),
        "nativeCloseCompleteToHostSocketDisappearedMs": host_close_lag,
        "nativeDeadlineToHostSocketDisappearedMs": socket_gone_at - beyond_deadline,
        "clockAdjustedTimeline": clock_adjusted_timeline,
        "zeroSocketBeforeForegroundStableMs": zero_socket_samples[-1]["sampledEpochMs"] - zero_socket_samples[0]["sampledEpochMs"],
        "hostSocketCloseLagLimitMs": MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS,
        "reconnectedSamples": len(reconnected_samples),
        "sampleCount": len(ordered),
        "samples": [
            {
                "sampledHostEpochMs": row["sampledEpochMs"],
                "rawEstablishedCount": row["count"],
                "ignoredLoopbackCount": row["ignoredLoopbackCount"],
                "nonLoopbackEstablishedCount": row["lifecycleCount"],
                "nonLoopbackSockets": row["lifecycleSockets"],
            }
            for row in ordered
        ],
        "result": "PASS",
    }


def validate_final_native_resource_close(
    close: dict[str, Any], samples: list[dict[str, Any]], device_to_host_offset_ms: int,
) -> dict[str, Any]:
    def timestamp(key: str) -> int:
        value = close.get(key)
        if not isinstance(value, int) or isinstance(value, bool):
            raise EvidenceFailure(f"final native close evidence is missing integer {key}")
        return value

    connection_id = close.get("connectionId")
    generation_id = close.get("generationId")
    if not isinstance(connection_id, str) or not connection_id or not isinstance(generation_id, str) or not generation_id:
        raise EvidenceFailure("final native close evidence is not bound to the JS-owned SSH connection generation")
    bound = close.get("nativeCloseBoundMs")
    if bound != MAX_FINAL_NATIVE_CLOSE_MS:
        raise EvidenceFailure("final native close evidence must use the two-second bound")
    request_epoch = timestamp("disconnectRequestedAtEpochMs")
    request_elapsed = timestamp("disconnectRequestedAtElapsedRealtimeMs")
    verified_epoch = timestamp("snapshotVerifiedAtEpochMs")
    verified_elapsed = timestamp("snapshotVerifiedAtElapsedRealtimeMs")
    epoch_lag = verified_epoch - request_epoch
    elapsed_lag = verified_elapsed - request_elapsed
    if not 0 <= epoch_lag <= MAX_FINAL_NATIVE_CLOSE_MS or not 0 <= elapsed_lag <= MAX_FINAL_NATIVE_CLOSE_MS:
        raise EvidenceFailure("native resource snapshot did not reach zero within two seconds of JS disconnect")

    snapshot = close.get("snapshot")
    resource_counts = (
        "connections", "ptys", "sftpClients", "forwards",
        "activeForwardWorkers", "activeExecStreamReaders",
    )
    if not isinstance(snapshot, dict):
        raise EvidenceFailure("final native close evidence is missing the native resource snapshot")
    for key in resource_counts:
        value = snapshot.get(key)
        if not isinstance(value, int) or isinstance(value, bool) or value != 0:
            raise EvidenceFailure(f"native resource or worker {key} remains after disconnect")

    forward = close.get("forward")
    if (
        not isinstance(forward, dict)
        or not isinstance(forward.get("forwardId"), str)
        or not forward.get("forwardId")
        or not isinstance(forward.get("localPort"), int)
        or isinstance(forward.get("localPort"), bool)
        or not 1 <= forward["localPort"] <= 65_535
        or forward.get("sshBannerVerified") is not True
        or forward.get("connectionRefusedAfterClose") is not True
    ):
        raise EvidenceFailure("final close did not prove a live SSH forward became unreachable")

    host_request_epoch = request_epoch + device_to_host_offset_ms
    ordered = sorted(samples, key=lambda row: row.get("sampledEpochMs", -1))
    normalized: list[dict[str, Any]] = []
    for sample in ordered:
        sampled_at = sample.get("sampledEpochMs")
        sockets = sample.get("establishedSshConnections")
        count = sample.get("count")
        if not isinstance(sampled_at, int) or sample.get("error"):
            raise EvidenceFailure("final native close host samples have an invalid timestamp or watcher error")
        if not isinstance(sockets, list) or not isinstance(count, int) or count != len(sockets):
            raise EvidenceFailure("final native close host sample has an invalid SSH socket count")
        nonloopback = [row for row in sockets if isinstance(row, dict) and not _is_loopback_socket(row)]
        normalized.append({
            "sampledEpochMs": sampled_at,
            "lifecycleCount": len(nonloopback),
            "lifecycleSocketIds": {_socket_identity(row) for row in nonloopback},
        })

    # Leave a small clock-domain guard band (matching the 250ms guard used on
    # other lifecycle boundaries) so device-to-host offset RTT/drift cannot
    # misclassify a post-disconnect zero-socket sample as preceding disconnect.
    before_cutoff = host_request_epoch - FINAL_CLOSE_CLOCK_JITTER_MS
    before = [row for row in normalized if host_request_epoch - 2_000 <= row["sampledEpochMs"] <= before_cutoff]
    if not before or any(row["lifecycleCount"] != 1 for row in before):
        raise EvidenceFailure("Docker must show exactly one established app SSH socket immediately before disconnect")
    socket_identity = next(iter(before[-1]["lifecycleSocketIds"]))
    if not socket_identity or any(row["lifecycleSocketIds"] != {socket_identity} for row in before):
        raise EvidenceFailure("the final close must target one stable Docker SSH socket identity")

    after = [row for row in normalized if row["sampledEpochMs"] > before_cutoff]
    gone_at: int | None = None
    zero_samples: list[dict[str, Any]] = []
    for row in after:
        if row["lifecycleCount"] == 0:
            gone_at = row["sampledEpochMs"] if gone_at is None else gone_at
            zero_samples.append(row)
            continue
        if gone_at is not None:
            raise EvidenceFailure("Docker observed the app SSH socket reopen after final disconnect")
        if row["lifecycleCount"] != 1 or row["lifecycleSocketIds"] != {socket_identity}:
            raise EvidenceFailure("the final app SSH socket changed identity or became ambiguous during close")
    if gone_at is None:
        raise EvidenceFailure("Docker still observes the app SSH socket after the packaged disconnect")
    close_lag = gone_at - host_request_epoch
    if close_lag < -FINAL_CLOSE_CLOCK_JITTER_MS or close_lag > MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS:
        raise EvidenceFailure(
            f"Docker SSH socket remained established {close_lag}ms after disconnect request "
            f"(limit {MAX_HOST_SOCKET_CLOSE_LAG_AFTER_NATIVE_MS}ms)"
        )
    if (
        len(zero_samples) < 3
        or zero_samples[-1]["sampledEpochMs"] - zero_samples[0]["sampledEpochMs"] < MIN_HOST_ZERO_SOCKET_STABILITY_MS
    ):
        raise EvidenceFailure("Docker did not retain stable zero-app-socket evidence after final disconnect")
    return {
        "connectionId": connection_id,
        "generationId": generation_id,
        "nativeCloseBoundMs": bound,
        "nativeSnapshotLagEpochMs": epoch_lag,
        "nativeSnapshotLagElapsedRealtimeMs": elapsed_lag,
        "hostDisconnectRequestedAtEpochMs": host_request_epoch,
        "hostSocketDisappearedAtEpochMs": gone_at,
        "hostSocketCloseLagAfterDisconnectRequestMs": close_lag,
        "hostSocketZeroStableMs": zero_samples[-1]["sampledEpochMs"] - zero_samples[0]["sampledEpochMs"],
        "hostZeroSocketSamples": len(zero_samples),
        "result": "PASS",
    }
def render_clock_adjusted_timeline_report(timeline: dict[str, Any]) -> str:
    adjusted = timeline.get("clockAdjustedTimeline")
    if not isinstance(adjusted, dict):
        raise EvidenceFailure("cannot render the lifecycle report without the clock-adjusted host timeline")
    required = (
        "deviceToHostEpochOffsetMs", "nativeGraceDeadlineHostEpochMs",
        "nativeTransportCloseCompletedHostEpochMs", "hostServerSocketDisappearedAtEpochMs",
        "nativeDeadlineToNativeCloseCompleteMs", "nativeDeadlineToHostSocketDisappearedMs",
        "nativeCloseCompleteToHostSocketDisappearedMs",
    )
    if any(not isinstance(adjusted.get(key), int) for key in required):
        raise EvidenceFailure("clock-adjusted host timeline report is missing integer timestamps or intervals")
    return "\n".join((
        "Clock domain: host epoch throughout; device-to-host offset applied: "
        f"+{adjusted['deviceToHostEpochOffsetMs']:,} ms.",
        f"- Native grace deadline: {adjusted['nativeGraceDeadlineHostEpochMs']:,} ms.",
        f"- Native transport close complete: {adjusted['nativeTransportCloseCompletedHostEpochMs']:,} ms "
        f"(+{adjusted['nativeDeadlineToNativeCloseCompleteMs']:,} ms after deadline).",
        f"- Docker ESTABLISHED socket disappeared: {adjusted['hostServerSocketDisappearedAtEpochMs']:,} ms "
        f"(+{adjusted['nativeDeadlineToHostSocketDisappearedMs']:,} ms after deadline, "
        f"+{adjusted['nativeCloseCompleteToHostSocketDisappearedMs']:,} ms after native close).",
    )) + "\n"


def _read_socket_samples(path: Path) -> list[dict[str, Any]]:
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError as error:
        raise EvidenceFailure(f"could not read independent Docker socket samples {path}: {error}") from error
    samples: list[dict[str, Any]] = []
    for index, line in enumerate(lines, 1):
        try:
            value = json.loads(line)
        except json.JSONDecodeError as error:
            raise EvidenceFailure(f"Docker socket sample {index} is malformed: {error}") from error
        if not isinstance(value, dict):
            raise EvidenceFailure(f"Docker socket sample {index} is not an object")
        samples.append(value)
    return samples


def _device_to_host_epoch_offset(path: Path) -> int:
    timebase = _read_json(path)
    if timebase.get("schema") != 1:
        raise EvidenceFailure("host/device clock evidence has an unsupported schema")
    before = timebase.get("before")
    after = timebase.get("after")
    if not isinstance(before, dict) or not isinstance(after, dict):
        raise EvidenceFailure("host/device clock evidence needs before and after samples")
    offsets = [before.get("offsetMs"), after.get("offsetMs")]
    if any(not isinstance(offset, int) or isinstance(offset, bool) for offset in offsets):
        raise EvidenceFailure("host/device clock offset is missing from the timebase evidence")
    if abs(offsets[1] - offsets[0]) > 1_000:
        raise EvidenceFailure("host/device clock offset changed by more than one second during the packaged journey")
    return round((offsets[0] + offsets[1]) / 2)


def _host_evidence_output_directory(
    artifact_directory: Path, requested_directory: Path | None = None
) -> Path:
    device_directory = artifact_directory.resolve()
    output_directory = (
        requested_directory if requested_directory is not None
        else device_directory.parent / "host-evidence"
    ).resolve()
    try:
        output_directory.relative_to(device_directory)
    except ValueError:
        return output_directory
    raise EvidenceFailure("host evidence sidecars must be written outside the exact device artifact directory")


def validate(
    run_id: str, container: str, artifact_directory: Path, host_connections_path: Path,
    timebase_path: Path, host_evidence_directory: Path | None = None,
) -> dict[str, Any]:
    if not RUN_ID_RE.fullmatch(run_id):
        raise EvidenceFailure("run ID has an invalid tag-safe format")
    summary_path = artifact_directory / "journey-summary.json"
    summary = _read_json(summary_path)
    if summary.get("schema") != 1 or summary.get("runId") != run_id:
        raise EvidenceFailure("packaged summary has the wrong schema or run ID")
    if summary.get("graceMs") != 30_000:
        raise EvidenceFailure("journey did not exercise the selected 30-second grace setting")
    if summary.get("terminalInputPending") != 0 or summary.get("terminalInputFailures") != 0:
        raise EvidenceFailure("journey ended with pending terminal input or a terminal input failure")

    sessions = summary.get("sessions")
    if not isinstance(sessions, list) or len(sessions) != 3:
        raise EvidenceFailure("packaged journey must report exactly three live host session rows")
    expected_tags = {f"{run_id}-{letter}" for letter in "abc"}
    rows = {row.get("tag"): row for row in sessions if isinstance(row, dict)}
    if set(rows) != expected_tags:
        raise EvidenceFailure(f"packaged host rows do not match the A/B/C run tags: {sorted(rows)}")
    identities = [row.get("id") for row in sessions]
    if any(not isinstance(identity, str) or not re.fullmatch(r"[a-f0-9-]{36}", identity) for identity in identities):
        raise EvidenceFailure("packaged host rows are missing immutable aplexer UUIDs")
    if len(set(identities)) != 3:
        raise EvidenceFailure("A, B, and C must have distinct host session identities")

    agent_metadata, agent_screenshots = _validate_agent_metadata(summary, rows, artifact_directory)

    checkpoints = summary.get("checkpoints")
    if not isinstance(checkpoints, list):
        raise EvidenceFailure("packaged journey is missing checkpoint evidence")
    by_checkpoint = {entry.get("checkpoint"): entry for entry in checkpoints if isinstance(entry, dict)}
    expected_names = set(CHECKPOINTS) | {"background-within-grace", "reconnected-after-expiry"}
    if set(by_checkpoint) != expected_names:
        raise EvidenceFailure(f"missing or unexpected checkpoints: expected {sorted(expected_names)}, found {sorted(by_checkpoint)}")
    checkpoint_order = [entry.get("checkpoint") for entry in checkpoints if isinstance(entry, dict)]
    expected_order = ["switch-a", "switch-b", "switch-c", "switch-a-return", "background-within-grace", "reconnected-after-expiry"]
    if checkpoint_order != expected_order:
        raise EvidenceFailure(f"packaged checkpoints were not captured in the required A→B→C→A→grace order: {checkpoint_order}")
    expected_marker_prefix = "REMOTE_OUTPUT_TREASURE_"
    markers = [by_checkpoint[name].get("marker") for name in expected_order]
    if any(not isinstance(marker, str) for marker in markers) or len(set(markers)) != len(expected_order):
        raise EvidenceFailure("each lifecycle checkpoint must have its own unique remote output marker")
    for name, marker in zip(expected_order, markers, strict=True):
        if marker != expected_marker_prefix + MARKER_PHASES[name]:
            raise EvidenceFailure(f"{name}: remote marker does not identify its unique lifecycle phase")
    ack_counts: list[int] = []
    resize_ack_counts: list[int] = []
    for name in expected_order:
        checkpoint = by_checkpoint[name]
        if checkpoint.get("inputPending") != 0 or checkpoint.get("inputFailureCount") != 0:
            raise EvidenceFailure(f"{name}: terminal input was pending or failed at the checkpoint")
        ack = checkpoint.get("inputAckCount")
        if not isinstance(ack, int) or ack < 1:
            raise EvidenceFailure(f"{name}: native terminal input acknowledgement is missing")
        ack_counts.append(ack)
        columns = checkpoint.get("terminalColumns")
        marker = checkpoint.get("marker")
        if not isinstance(columns, int) or columns < 1 or not isinstance(marker, str) or len(marker) > columns:
            raise EvidenceFailure(f"{name}: marker must fit within the recorded PTY column count")
        resize_ack_counts.append(_validate_resize_checkpoint(checkpoint, name))
    if any(after <= before for before, after in zip(ack_counts, ack_counts[1:])):
        raise EvidenceFailure("each checkpoint must follow a newly acknowledged native terminal input")
    _validate_fresh_resize_ack_progress(resize_ack_counts)

    initial_connection = summary.get("initialConnectionId")
    if not isinstance(initial_connection, str) or not initial_connection:
        raise EvidenceFailure("initial live SSH connection ID is missing")
    initial_live_checkpoint_epoch_ms = _validate_uncertain_mutation_live_checkpoint(
        summary, initial_connection, by_checkpoint["switch-a"]
    )
    screenshot_marker_evidence: dict[str, dict[str, Any]] = {}
    for checkpoint_name, session_letter in CHECKPOINTS.items():
        checkpoint = by_checkpoint[checkpoint_name]
        session = rows[f"{run_id}-{session_letter}"]
        screenshot_marker_evidence[checkpoint_name] = _validate_checkpoint(
            artifact_directory, checkpoint, session, initial_connection, run_id
        )
    within = by_checkpoint["background-within-grace"]
    screenshot_marker_evidence["background-within-grace"] = _validate_checkpoint(
        artifact_directory, within, rows[f"{run_id}-a"], initial_connection, run_id
    )
    if summary.get("connectionAfterWithinGrace") != initial_connection:
        raise EvidenceFailure("within-grace foreground return changed the SSH connection ID")
    if summary.get("expiredConnectionId") != initial_connection or summary.get("expiryBridgeEventObserved") is not True:
        raise EvidenceFailure("journey did not observe the native grace-expired bridge event for the original connection")
    timing = summary.get("graceTiming")
    if not isinstance(timing, dict):
        raise EvidenceFailure("journey is missing its monotonic lifecycle timing record")
    expected_timing_fields = (
        "selectedGraceMs", "sshConnectRequestedEpochMs", "sshConnectedEpochMs",
        "withinGraceBackgroundEpochMs", "withinGraceForegroundRequestedEpochMs",
        "beyondGraceBackgroundEpochMs", "beyondGraceDeadlineEpochMs", "beyondGraceDeadlineElapsedMs",
        "beyondGraceWaitCompleteElapsedMs", "beyondGraceForegroundRequestedEpochMs",
        "beyondGraceForegroundRequestedElapsedMs", "beyondGraceLiveEpochMs",
        "nativeGraceDeadlineEpochMs", "nativeGraceDeadlineElapsedRealtimeMs",
        "nativeTransportCloseCompletedAtEpochMs", "nativeTransportCloseCompletedAtElapsedRealtimeMs",
        "beyondGraceResizeAckBefore",
        "beyondGraceExpiryEventObservedAfterForegroundElapsedMs",
        "beyondGraceExpiryEventObservedAfterForegroundEpochMs",
    )
    if any(not isinstance(timing.get(key), int) for key in expected_timing_fields):
        raise EvidenceFailure("journey lifecycle timing is incomplete")
    if timing["beyondGraceWaitCompleteElapsedMs"] < timing["beyondGraceDeadlineElapsedMs"] + 10_000:
        raise EvidenceFailure("journey did not wait ten seconds past the monotonic grace deadline for host-side teardown")
    bridge_events = summary.get("bridgeEvents")
    if not isinstance(bridge_events, list):
        raise EvidenceFailure("raw native SSH bridge events are missing")
    expiry_events = [
        event for event in bridge_events
        if isinstance(event, dict) and event.get("state") == "closed"
        and event.get("reason") == "grace-expired" and event.get("connectionId") == initial_connection
    ]
    if len(expiry_events) != 1:
        raise EvidenceFailure("exactly one native grace-expired event for the original connection must be recorded")
    native_expiry = expiry_events[0]
    native_timestamp_keys = (
        "nativeGraceScheduledAtEpochMs", "nativeGraceScheduledAtElapsedRealtimeMs",
        "nativeGraceDeadlineEpochMs", "nativeGraceDeadlineElapsedRealtimeMs",
        "nativeClosedAtEpochMs", "nativeClosedAtElapsedRealtimeMs",
        "nativeTransportCloseCompletedAtEpochMs", "nativeTransportCloseCompletedAtElapsedRealtimeMs", "atEpochMs",
    )
    if any(not isinstance(native_expiry.get(key), int) for key in native_timestamp_keys):
        raise EvidenceFailure("native grace event is missing schedule, deadline, close, or bridge-delivery timestamps")
    if native_expiry.get("generationId") != by_checkpoint["switch-a-return"].get("generationId"):
        raise EvidenceFailure("native expiry event belongs to a different SSH transport generation")
    _validate_native_expiry_event_timing(timing, native_expiry)
    if abs(native_expiry["nativeGraceDeadlineEpochMs"] - (
        timing["beyondGraceDeadlineEpochMs"]
    )) > 2_000:
        raise EvidenceFailure("native epoch deadline does not match the selected grace period")
    host_socket_samples = _read_socket_samples(host_connections_path)
    device_to_host_offset_ms = _device_to_host_epoch_offset(timebase_path)
    socket_timeline = validate_host_transport_timeline(
        timing,
        host_socket_samples,
        device_to_host_offset_ms,
        summary.get("graceMs", 0),
        initial_live_checkpoint_epoch_ms,
        by_checkpoint["reconnected-after-expiry"].get("capturedAtEpochMs", 0),
    )
    native_resource_close = validate_final_native_resource_close(
        summary.get("nativeResourceClose"), host_socket_samples, device_to_host_offset_ms,
    )
    socket_samples = socket_timeline.pop("samples")
    host_evidence_directory = _host_evidence_output_directory(artifact_directory, host_evidence_directory)
    host_evidence_directory.mkdir(parents=True, exist_ok=True)
    socket_timeline_path = host_evidence_directory / "host-socket-timeline.json"
    socket_timeline_path.write_text(json.dumps({
        "schema": 1,
        "runId": run_id,
        **socket_timeline,
        "samples": socket_samples,
    }, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    copied_socket_samples = host_evidence_directory / "host-ssh-connections.jsonl"
    shutil.copy2(host_connections_path, copied_socket_samples)
    copied_timebase = host_evidence_directory / "host-time-offset.json"
    shutil.copy2(timebase_path, copied_timebase)

    after = by_checkpoint["reconnected-after-expiry"]
    screenshot_marker_evidence["reconnected-after-expiry"] = _validate_checkpoint(
        artifact_directory, after, rows[f"{run_id}-a"], None, run_id
    )
    _validate_reconnected_resize_ack(after, timing["beyondGraceResizeAckBefore"])
    expired_connection = summary.get("connectionAfterExpiry")
    if not isinstance(expired_connection, str) or not expired_connection or expired_connection == initial_connection:
        raise EvidenceFailure("beyond-grace foreground return did not create a new SSH connection")
    if after.get("connectionId") != expired_connection or after.get("generationId") == by_checkpoint["switch-a-return"].get("generationId"):
        raise EvidenceFailure("post-expiry viewport is not bound to the reconnected transport generation")

    phase_events = summary.get("phaseEvents")
    if not isinstance(phase_events, list):
        raise EvidenceFailure("phase history is missing")
    recorded_events = [event for event in phase_events if isinstance(event, dict)]
    if sum(event.get("phase") == "background" for event in recorded_events) < 2:
        raise EvidenceFailure("phase history must show both requested app backgrounds")
    original_generation = by_checkpoint["switch-a-return"].get("generationId")
    if not any(
        event.get("phase") == "background"
        and not event.get("connectionId")
        and event.get("generationId") == original_generation
        for event in recorded_events
    ):
        raise EvidenceFailure("phase history is missing the native bridge event that cleared the expired transport")
    if not any(
        event.get("phase") == "live"
        and event.get("connectionId") == expired_connection
        and event.get("tag") == f"{run_id}-a"
        and event.get("selectedId") == rows[f"{run_id}-a"].get("id")
        for event in recorded_events
    ):
        raise EvidenceFailure("phase history is missing the reconnected live A session")
    diagnostic_events = summary.get("diagnosticEvents")
    if not isinstance(diagnostic_events, list):
        raise EvidenceFailure("lifecycle diagnostics are missing")
    kinds = [event.get("kind") for event in diagnostic_events if isinstance(event, dict)]
    if kinds.count("app-backgrounded") < 2 or kinds.count("app-foregrounded") < 2:
        raise EvidenceFailure("diagnostics must record both backgrounds and both foreground returns")

    raw_snapshot = _run([
        "docker", "exec", "-u", "testuser", "-e", "HOME=/home/testuser", container,
        "/usr/bin/a", "snapshot", "--json",
    ])
    snapshot_path = host_evidence_directory / "host-aplexer-snapshot.json"
    snapshot_path.write_text(raw_snapshot, encoding="utf-8")
    try:
        host_rows = json.loads(raw_snapshot)
    except json.JSONDecodeError as error:
        raise EvidenceFailure(f"independent a snapshot was malformed: {error}") from error
    if not isinstance(host_rows, list):
        raise EvidenceFailure("independent a snapshot did not return a row array")

    raw_session_list = _run([
        "docker", "exec", "-u", "testuser", "-e", "HOME=/home/testuser", container,
        "/usr/local/bin/pocketshell-real", "sessions", "list", "--json",
    ])
    session_list_path = host_evidence_directory / "host-pocketshell-sessions-list.json"
    session_list_path.write_text(raw_session_list, encoding="utf-8")
    try:
        host_listing = json.loads(raw_session_list)
    except json.JSONDecodeError as error:
        raise EvidenceFailure(f"independent pocketshell sessions list was malformed: {error}") from error
    if not isinstance(host_listing, dict) or host_listing.get("schema") != 3 or not isinstance(host_listing.get("sessions"), list):
        raise EvidenceFailure("independent pocketshell sessions list did not return schema-3 session rows")

    host_metadata_rows: dict[str, dict[str, Any]] = {}
    for letter in "abc":
        tag = f"{run_id}-{letter}"
        expected = rows[tag]
        matches = [
            row for row in host_listing["sessions"]
            if isinstance(row, dict)
            and row.get("id") == expected.get("id")
            and row.get("workspace") == expected.get("workspace")
            and row.get("tag") == tag
        ]
        if len(matches) != 1:
            raise EvidenceFailure(
                f"independent pocketshell session list must contain exactly one matching row for {tag}; found {len(matches)}"
            )
        host_row = matches[0]
        host_metadata_rows[tag] = host_row
        if letter == "a":
            expected_agent, expected_state = "claude", "waiting"
        elif letter == "b":
            expected_agent, expected_state = "codex", "idle"
        else:
            expected_agent, expected_state = None, None
        if host_row.get("agent") != expected_agent:
            raise EvidenceFailure(f"independent host CLI reported agent {host_row.get('agent')!r} for {tag}, expected {expected_agent!r}")
        if letter in "ab":
            if host_row.get("agent_state") != expected_state or host_row.get("agent_state_source") != "reported":
                raise EvidenceFailure(
                    f"independent host CLI did not report fresh {expected_state} state for {tag}: "
                    f"{host_row.get('agent_state')!r}/{host_row.get('agent_state_source')!r}"
                )
        elif host_row.get("agent_state_source") == "reported":
            raise EvidenceFailure("plain-shell C unexpectedly carried a host-reported agent state")

    joined_rows: list[dict[str, Any]] = []
    captures: dict[str, str] = {}
    for tag in sorted(expected_tags):
        expected = rows[tag]
        matches = [
            row for row in host_rows
            if isinstance(row, dict)
            and row.get("workspace") == expected.get("workspace")
            and row.get("tag") == tag
            and row.get("id") == expected.get("id")
        ]
        if len(matches) != 1:
            raise EvidenceFailure(f"independent a snapshot must contain exactly one matching host row for {tag}; found {len(matches)}")
        host_row = matches[0]
        if host_row.get("state") != "running" or host_row.get("worker_alive") is not True:
            raise EvidenceFailure(f"host session {tag} is not running with a live aplexer worker")
        joined_rows.append(host_row)

        raw_history = _run([
            "docker", "exec", "-u", "testuser", "-e", "HOME=/home/testuser", container,
            "/usr/bin/a", "capture", "--bytes", "65536", str(expected["id"]),
        ])
        history_capture_path = host_evidence_directory / f"host-aplexer-history-capture-{tag}.txt"
        history_capture_path.write_text(raw_history, encoding="utf-8")
        raw_screen = _run([
            "docker", "exec", "-u", "testuser", "-e", "HOME=/home/testuser", container,
            "/usr/bin/a", "capture", str(expected["id"]), "--screen", "--plain",
        ])
        screen_capture_path = host_evidence_directory / f"host-aplexer-screen-capture-{tag}.txt"
        screen_capture_path.write_text(raw_screen, encoding="utf-8")
        markers = {
            checkpoint.get("marker") for checkpoint in checkpoints
            if isinstance(checkpoint, dict) and checkpoint.get("tag") == tag
            and isinstance(checkpoint.get("marker"), str)
        }
        latest_checkpoint = max(
            (checkpoint for checkpoint in checkpoints if isinstance(checkpoint, dict) and checkpoint.get("tag") == tag),
            key=lambda checkpoint: checkpoint.get("capturedAtEpochMs", 0),
        )
        latest_marker = latest_checkpoint.get("marker") if isinstance(latest_checkpoint.get("marker"), str) else ""
        validate_independent_session_captures(raw_history, raw_screen, markers, latest_marker, tag)
        captures[tag] = {
            "history": history_capture_path.name,
            "currentScreen": screen_capture_path.name,
        }

    oracle = {
        "schema": 1,
        "runId": run_id,
        "source": "independent Docker exec: /usr/bin/a snapshot --json, a capture --bytes 65536 by session UUID, and a capture --screen --plain by session UUID",
        "matchedRows": joined_rows,
        "captures": captures,
        "agentMetadata": agent_metadata,
        "agentMetadataScreenshots": agent_screenshots,
        "independentSessionList": session_list_path.name,
        "independentAgentRows": host_metadata_rows,
        "packagedCheckpoints": sorted(expected_names),
        "screenshotMarkerOcr": screenshot_marker_evidence,
        "nativeGraceExpiry": native_expiry,
        "nativeResourceClose": native_resource_close,
        "hostSocketTimeline": socket_timeline,
        "hostSocketTimelineFile": socket_timeline_path.name,
        "rawHostSocketSamplesFile": copied_socket_samples.name,
        "hostDeviceTimebaseFile": copied_timebase.name,
        "result": "PASS",
    }
    timeline_report_path = host_evidence_directory / "clock-adjusted-timeline.md"
    timeline_report_path.write_text(render_clock_adjusted_timeline_report(socket_timeline), encoding="utf-8")
    oracle["clockAdjustedTimelineReportFile"] = timeline_report_path.name
    oracle_path = host_evidence_directory / "host-oracle-summary.json"
    oracle_path.write_text(json.dumps(oracle, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return oracle


def _validate_agent_metadata(
    summary: dict[str, Any], rows: dict[str, dict[str, Any]], artifact_directory: Path
) -> tuple[dict[str, dict[str, Any]], list[dict[str, Any]]]:
    evidence = summary.get("agentMetadata")
    if not isinstance(evidence, list):
        raise EvidenceFailure("packaged agent journey metadata evidence is missing")
    by_stage = {
        item.get("stage"): item for item in evidence
        if isinstance(item, dict) and isinstance(item.get("stage"), str)
    }
    required_stages = {
        "initial-a-unknown",
        "initial-b-unknown",
        "initial-c-unknown",
        "late-a-reported",
        "list-a-and-b-reported",
        "selected-b-codex-idle",
        "selected-a-claude-waiting",
        "selected-c-unknown",
    }
    if not required_stages.issubset(by_stage):
        raise EvidenceFailure(f"packaged agent metadata evidence lacks stages: {sorted(required_stages - set(by_stage))}")

    def field(record: dict[str, Any], key: str, expected: Any, label: str) -> None:
        if record.get(key) != expected:
            raise EvidenceFailure(f"{label} expected {key}={expected!r}, got {record.get(key)!r}")

    tag_a = rows[next(tag for tag in rows if tag.endswith("-a"))]["tag"]
    tag_b = rows[next(tag for tag in rows if tag.endswith("-b"))]["tag"]
    tag_c = rows[next(tag for tag in rows if tag.endswith("-c"))]["tag"]
    ids = {row["tag"]: row["id"] for row in rows.values()}

    for letter, tag in (("a", tag_a), ("b", tag_b)):
        initial = by_stage[f"initial-{letter}-unknown"]
        field(initial, "rowPresent", True, f"initial {letter.upper()} session row")
        field(initial, "rowId", ids[tag], f"initial {letter.upper()} session ID")
        field(initial, "tag", tag, f"initial {letter.upper()} metadata")
        field(initial, "agent", "", f"initial {letter.upper()} metadata")
        field(initial, "rowIdentity", "", f"initial {letter.upper()} UI")
        field(initial, "rowState", "", f"initial {letter.upper()} UI")
        field(initial, "rowIdentityAria", "", f"initial {letter.upper()} accessibility")
        field(initial, "rowStateAria", "", f"initial {letter.upper()} accessibility")
        field(initial, "selectedAgent", "", f"initial {letter.upper()} selected chrome")
        field(initial, "selectedState", "", f"initial {letter.upper()} selected chrome")
        field(initial, "contextIdentity", "", f"initial {letter.upper()} selected chrome")
        field(initial, "contextState", "", f"initial {letter.upper()} selected chrome")
        field(initial, "contextIdentityAria", "", f"initial {letter.upper()} accessibility")
        field(initial, "contextStateAria", "", f"initial {letter.upper()} accessibility")
        if initial.get("source") == "reported":
            raise EvidenceFailure(f"new plain-shell session {tag} unexpectedly reported agent state before metadata arrived")

    initial_c = by_stage["initial-c-unknown"]
    field(initial_c, "rowPresent", True, "initial C session row")
    field(initial_c, "tag", tag_c, "initial C metadata")
    field(initial_c, "agent", "", "initial C metadata")
    if initial_c.get("source") == "reported":
        raise EvidenceFailure("plain-shell C reported an agent state before its unknown metadata check")
    field(initial_c, "rowIdentity", "", "initial C UI")
    field(initial_c, "rowState", "", "initial C UI")
    field(initial_c, "rowIdentityAria", "", "initial C accessibility")
    field(initial_c, "rowStateAria", "", "initial C accessibility")

    late_a = by_stage["late-a-reported"]
    field(late_a, "rowPresent", True, "late A metadata")
    field(late_a, "rowId", ids[tag_a], "late A metadata")
    field(late_a, "tag", tag_a, "late A metadata")
    field(late_a, "agent", "claude", "late A host row")
    field(late_a, "state", "waiting", "late A host row")
    field(late_a, "source", "reported", "late A host row")
    field(late_a, "rowIdentity", "Claude Code", "late A session-list identity")
    field(late_a, "rowState", "Waiting", "late A session-list state")
    field(late_a, "rowIdentityAria", "Claude Code agent", "late A identity accessibility")
    field(late_a, "rowStateAria", "Agent state: Waiting", "late A state accessibility")
    field(late_a, "selectedTag", tag_a, "late A selected target")
    field(late_a, "selectedAgent", "Claude Code", "late A selected context")
    field(late_a, "selectedState", "waiting", "late A selected context")
    field(late_a, "contextIdentity", "Claude Code", "late A selected chrome")
    field(late_a, "contextState", "Waiting", "late A selected chrome")
    field(late_a, "contextIdentityAria", "Claude Code agent", "late A selected accessibility")
    field(late_a, "contextStateAria", "Agent state: Waiting", "late A selected accessibility")

    list_rows = by_stage["list-a-and-b-reported"]
    field(list_rows, "rowPresent", True, "A/B session list")
    field(list_rows, "rowId", ids[tag_b], "B session list row")
    field(list_rows, "tag", tag_b, "B session list row")
    field(list_rows, "agent", "codex", "B session list row")
    field(list_rows, "state", "idle", "B session list row")
    field(list_rows, "source", "reported", "B session list row")
    field(list_rows, "rowIdentity", "Codex", "B session-list identity")
    field(list_rows, "rowState", "Idle", "B session-list state")
    field(list_rows, "rowIdentityAria", "Codex agent", "B identity accessibility")
    field(list_rows, "rowStateAria", "Agent state: Idle", "B state accessibility")
    field(list_rows, "selectedTag", tag_b, "B selected list target")
    field(list_rows, "selectedAgent", "Codex", "B selected list context")
    field(list_rows, "selectedState", "idle", "B selected list context")
    field(list_rows, "contextIdentity", "Codex", "B selected list chrome")
    field(list_rows, "contextState", "Idle", "B selected list chrome")
    field(list_rows, "contextIdentityAria", "Codex agent", "B selected accessibility")
    field(list_rows, "contextStateAria", "Agent state: Idle", "B selected accessibility")
    other = list_rows.get("otherSession")
    if not isinstance(other, dict):
        raise EvidenceFailure("session list evidence omitted A while B was selected")
    field(other, "tag", tag_a, "other A session-list row")
    field(other, "agent", "claude", "other A session-list row")
    field(other, "state", "waiting", "other A session-list row")
    field(other, "source", "reported", "other A session-list row")
    field(other, "identity", "Claude Code", "other A session-list identity")
    field(other, "stateLabel", "Waiting", "other A session-list state")
    field(other, "identityAria", "Claude Code agent", "other A identity accessibility")
    field(other, "stateAria", "Agent state: Waiting", "other A state accessibility")

    for stage, tag, agent, state, identity, label in (
        ("selected-b-codex-idle", tag_b, "codex", "idle", "Codex", "Idle"),
        ("selected-a-claude-waiting", tag_a, "claude", "waiting", "Claude Code", "Waiting"),
    ):
        record = by_stage[stage]
        field(record, "rowPresent", False, f"{stage} live terminal surface")
        field(record, "tag", tag, f"{stage} target")
        field(record, "selectedTag", tag, f"{stage} target")
        field(record, "agent", agent, f"{stage} selected host identity")
        field(record, "state", state, f"{stage} selected host state")
        field(record, "source", "reported", f"{stage} selected host state source")
        field(record, "selectedKind", agent, f"{stage} selected kind")
        field(record, "selectedAgent", identity, f"{stage} selected chrome identity")
        field(record, "selectedState", state, f"{stage} selected chrome state")
        field(record, "contextIdentity", identity, f"{stage} selected app-bar identity")
        field(record, "contextState", label, f"{stage} selected app-bar state")
        field(record, "contextIdentityAria", identity + " agent", f"{stage} app-bar identity accessibility")
        field(record, "contextStateAria", "Agent state: " + label, f"{stage} app-bar state accessibility")

    unknown_c = by_stage["selected-c-unknown"]
    field(unknown_c, "rowPresent", False, "selected C live terminal surface")
    field(unknown_c, "tag", tag_c, "selected C target")
    field(unknown_c, "selectedTag", tag_c, "selected C target")
    for key in ("agent", "rowIdentity", "rowState", "rowIdentityAria", "rowStateAria", "selectedKind", "selectedAgent",
                "selectedState", "contextIdentity", "contextState", "contextIdentityAria", "contextStateAria"):
        field(unknown_c, key, "", "selected C unknown metadata")
    if unknown_c.get("source") == "reported":
        raise EvidenceFailure("selected C has no identity but claims a reported state")

    screenshot_records = summary.get("agentMetadataScreenshots")
    expected_screenshots = {
        "agent-list-a-b-reported.png": (tag_b, "sessions-list"),
        "agent-selected-codex-idle.png": (tag_b, "selected-terminal"),
        "agent-selected-claude-waiting.png": (tag_a, "selected-terminal"),
        "agent-selected-unknown-shell.png": (tag_c, "selected-terminal"),
    }
    if not isinstance(screenshot_records, list):
        raise EvidenceFailure("same-run full-device agent screenshots are missing")
    by_file = {
        item.get("file"): item for item in screenshot_records
        if isinstance(item, dict) and isinstance(item.get("file"), str)
    }
    if set(by_file) != set(expected_screenshots):
        raise EvidenceFailure(f"full-device screenshot set differs from expected: {sorted(by_file)}")
    for filename, (tag, surface) in expected_screenshots.items():
        record = by_file[filename]
        field(record, "tag", tag, f"{filename} target")
        field(record, "surface", surface, f"{filename} surface")
        path = artifact_directory / filename
        width, height = _png_dimensions(path)
        if width < 500 or height < 900:
            raise EvidenceFailure(f"agent screenshot is not full-device sized ({width}x{height}): {filename}")
        data = path.read_bytes()
        if len(data) <= 1_000:
            raise EvidenceFailure(f"agent screenshot is empty or truncated: {filename}")
        field(record, "width", width, f"{filename} dimensions")
        field(record, "height", height, f"{filename} dimensions")
        field(record, "bytes", len(data), f"{filename} byte count")
        field(record, "sha256", hashlib.sha256(data).hexdigest(), f"{filename} digest")
        if not isinstance(record.get("capturedAtEpochMs"), int):
            raise EvidenceFailure(f"{filename} is missing its same-run capture timestamp")
    return by_stage, [by_file[name] for name in sorted(by_file)]


def _validate_checkpoint(
    directory: Path, checkpoint: dict[str, Any], session: dict[str, Any], connection_id: str | None, run_id: str
) -> dict[str, Any]:
    if checkpoint.get("phase") != "live":
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: app phase is not live")
    if not isinstance(checkpoint.get("capturedAtEpochMs"), int):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: screenshot capture timestamp is missing")
    for key, expected_key in (("tag", "tag"), ("selectedId", "id"), ("workspace", "workspace")):
        if checkpoint.get(key) != session.get(expected_key):
            raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: selected {key} does not match host row")
    if checkpoint.get("selectedName") != session.get("name"):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: terminal title does not match selected host session")
    if connection_id is not None and checkpoint.get("connectionId") != connection_id:
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: live switch changed SSH connection ID")
    text_name = checkpoint.get("visibleTerminalFile")
    marker = checkpoint.get("marker")
    if not isinstance(text_name, str) or not isinstance(marker, str):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: viewport text metadata is missing")
    text_path = directory / text_name
    try:
        visible_text = text_path.read_text(encoding="utf-8")
    except OSError as error:
        raise EvidenceFailure(f"missing visible terminal text {text_path}: {error}") from error
    if not has_exact_terminal_line(visible_text, marker):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: visible terminal text lacks its standalone remote output line")
    png_name = checkpoint.get("viewportPng")
    if not isinstance(png_name, str):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: viewport PNG name is missing")
    png_path = directory / png_name
    image_width, image_height = _png_dimensions(png_path)
    viewport = checkpoint.get("viewportRect")
    marker_rect = checkpoint.get("markerRect")
    pixels = checkpoint.get("screenshotPixels")
    if not isinstance(viewport, dict) or not isinstance(marker_rect, dict) or not isinstance(pixels, dict):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: screenshot geometry and pixel evidence are missing")
    dpr = viewport.get("devicePixelRatio")
    if not isinstance(dpr, (int, float)) or dpr <= 0 or pixels.get("devicePixelRatio") != dpr:
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: screenshot DPR is missing or inconsistent")
    expected_width = round(float(viewport.get("width", 0)) * dpr)
    expected_height = round(float(viewport.get("height", 0)) * dpr)
    if abs(image_width - expected_width) > 1 or abs(image_height - expected_height) > 1:
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: PNG dimensions do not match the selected terminal viewport at DPR")
    if pixels.get("cropWidth") != image_width or pixels.get("cropHeight") != image_height:
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: screenshot crop metadata disagrees with the PNG")
    if not (
        marker_rect.get("left", float("inf")) >= viewport.get("left", float("-inf"))
        and marker_rect.get("top", float("inf")) >= viewport.get("top", float("-inf"))
        and marker_rect.get("right", float("-inf")) <= viewport.get("right", float("inf"))
        and marker_rect.get("bottom", float("-inf")) <= viewport.get("bottom", float("inf"))
    ):
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: marker row lies outside the captured terminal viewport")
    marker_bounds = _marker_text_pixel_bounds(
        viewport, marker_rect, marker, checkpoint.get("terminalColumns")
    )
    try:
        ocr_evidence = _screenshot_marker_ocr(
            png_path, marker, marker_bounds,
            pixels.get("markerAccentColor"), pixels.get("markerAccentPixels"),
            pixels.get("markerAccentTolerance"), run_id,
        )
    except EvidenceFailure as error:
        raise EvidenceFailure(f"{checkpoint.get('checkpoint')}: {error}") from error
    return ocr_evidence


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-id")
    parser.add_argument("--container")
    parser.add_argument("--artifact-directory", type=Path)
    parser.add_argument("--host-connections", type=Path)
    parser.add_argument("--timebase", type=Path)
    parser.add_argument(
        "--host-evidence-directory", type=Path,
        help="directory for host-generated sidecars (defaults to artifact-directory's sibling host-evidence/)",
    )
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return _self_test()
    if not args.run_id or not args.container or args.artifact_directory is None or args.host_connections is None or args.timebase is None:
        parser.error("--run-id, --container, --artifact-directory, --host-connections, and --timebase are required unless --self-test is used")
    try:
        oracle = validate(
            args.run_id, args.container, args.artifact_directory, args.host_connections, args.timebase,
            args.host_evidence_directory,
        )
    except EvidenceFailure as error:
        print(f"FAIL: lifecycle host evidence: {error}", file=sys.stderr)
        return 1
    print(
        f"PASS: independent aplexer oracle matched {len(oracle['matchedRows'])} live host rows, "
        f"all terminal markers, and {len(oracle['screenshotMarkerOcr'])} screenshot OCR markers"
    )
    print(oracle["hostSocketTimeline"]["clockAdjustedTimeline"]["summary"])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
