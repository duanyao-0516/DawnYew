#!/usr/bin/env python3
"""Measure a real one-tap floating capture on the project's disposable, offline Android emulator.

Build :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest with
-PdawnyewIsolatedDeviceTest=true and install both APKs on the offline test emulator. Example:
  python3 scripts/measure-capture.py --serial emulator-5570 --server-port 53471 \
      --fixture synthetic --samples 8 --output .local/capture-timings/run-1

Add --frame-timeline to retain a local SurfaceFlinger trace and clock anchors. Supply
--trace-processor /path/to/trace_processor_shell to also calculate the first presented
review frame, or run scripts/capture_frame_timeline.py offline against that directory later.
The built-in synthetic fixture
requires no extra APK. The optional historical fixtures use com.dawnyew.fixture/.PaymentActivity.
The default output contains only stage names, timings and device metadata. Opt-in FrameTimeline
also retains system layer timing records and boot-clock anchors on this test emulator.
Timings from different clock domains
are never subtracted: SurfaceFlinger's presentation offset is calculated on-device with nanoTime.
"""
import argparse
import csv
import json
import os
import re
import shutil
import statistics
import subprocess
from contextlib import nullcontext
from pathlib import Path
from capture_frame_timeline import record_frames, write_anchors, analyze_frames

APP = "com.dawnyew.app.validation"
TEST = APP + ".test"
LISTENER = TEST + "/com.dawnyew.app.benchmark.CaptureLatencyNotice"
BENCH = "com.dawnyew.app.benchmark.CaptureLatencyBenchmark"
RUNNER = TEST + "/androidx.test.runner.AndroidJUnitRunner"
PHASES = """input capture hideBegin hideEnd firstFrame secondFrame requestScreenshot screenshotCallback
copyBegin copyEnd scaleBegin scaleEnd pixelsReady mainPixels recognitionBegin fingerprintBegin
fingerprintEnd ocrBegin fullOcrBegin fullOcrEnd dateReadBegin dateReadEnd timeReadBegin timeReadEnd
storeReadEnd ocrEnd parseBegin parseEnd joined draftReady reviewReady noticeBegin noticeEnd
formBuildBegin formBuildEnd addFormBegin formRegistered formDrawn formFrameCommitted noticeDelivered
interactive controlsBegin controlsEnd processingBegin processingEnd timeout sampleEnd""".split()
# This list is a consecutive, non-overlapping partition. Concurrent fingerprint/notification work
# has separate columns, which must never be added to the critical path a second time.
CRITICAL = """input capture hideBegin hideEnd requestScreenshot screenshotCallback pixelsReady
mainPixels recognitionBegin ocrBegin ocrEnd joined draftReady reviewReady noticeBegin noticeEnd
formBuildBegin formBuildEnd addFormBegin formRegistered formDrawn ready""".split()
MARKER = re.compile(r"\s(\d+)\.(\d+):[^\n]*?\bB\|\d+\|DY\.(\w+)\s*$")


def read_events(raw):
    events = []
    for line in raw.splitlines():
        match = MARKER.search(line)
        if match and match[3] in PHASES:
            events.append((int(match[1]) * 1_000_000 + int(match[2].ljust(6, "0")[:6]), match[3]))
    return sorted(events)


def relative_samples(events, expected):
    samples, sample = [], None
    for timestamp, phase in events:
        if phase == "input":
            if sample is not None:
                raise ValueError("The preceding sample did not finish")
            sample = {}
        if sample is None:
            continue
        if phase in sample:
            raise ValueError("Duplicated stage within one tap: " + phase)
        sample[phase] = timestamp
        if phase == "sampleEnd":
            samples.append({k: v - sample["input"] for k, v in sample.items()})
            sample = None
    if len(samples) != expected:
        raise ValueError(f"Expected {expected} completed captures, got {len(samples)}; "
                         f"read {len(events)} static app markers")
    return samples


def summarize(events, present):
    values = dict(events)
    if "timeout" in events:
        return values, {}, {}
    if present is not None:
        values["present"] = present
    values["ready"] = max(values["interactive"], values.get("formFrameCommitted", 0),
                          values.get("present", 0), values["formDrawn"], values["noticeDelivered"])
    spans = {}
    for left, right in zip(CRITICAL, CRITICAL[1:]):
        delta = values[right] - values[left]
        if delta < 0:
            raise ValueError(f"Invalid order: {left} > {right}")
        spans[left + "_to_" + right] = delta
    if sum(spans.values()) != values["ready"]:
        raise ValueError("Critical path does not reconcile to wall time")
    details = {}
    for left, right in [("hideEnd", "firstFrame"), ("firstFrame", "secondFrame"),
                        ("copyBegin", "copyEnd"), ("scaleBegin", "scaleEnd"),
                        ("ocrBegin", "fullOcrBegin"), ("fullOcrBegin", "fullOcrEnd"),
                        ("dateReadBegin", "dateReadEnd"), ("timeReadBegin", "timeReadEnd"),
                        ("timeReadEnd", "storeReadEnd"), ("fingerprintBegin", "fingerprintEnd"),
                        ("parseBegin", "parseEnd"), ("parseEnd", "joined"),
                        ("processingBegin", "processingEnd"), ("controlsBegin", "controlsEnd")]:
        details[left + "_to_" + right] = values[right] - values[left] if left in values and right in values else None
    return values, spans, details


def write_csv(path, headers, rows):
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerow(["sample", *headers])
        for index, row in enumerate(rows, 1):
            writer.writerow([index, *[round(row[k] / 1000, 3) if row.get(k) is not None else "" for k in headers]])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=shutil.which("adb") or str(Path(os.environ.get("ANDROID_HOME",
                        str(Path.home() / "Library/Android/sdk"))) / "platform-tools/adb"))
    parser.add_argument("--server-port", type=int, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--fixture", choices=["synthetic", "1.98", "order"], default="synthetic")
    parser.add_argument("--samples", type=int, default=6, choices=range(1, 41), metavar="1..40")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--frame-timeline", action="store_true", help="save the local SurfaceFlinger frame trace")
    parser.add_argument("--trace-processor", type=Path, help="optional local Perfetto executable (v59+)")
    args = parser.parse_args()
    if args.trace_processor and not args.frame_timeline:
        parser.error("--trace-processor requires --frame-timeline")
    adb = [args.adb, "-P", str(args.server_port), "-s", args.serial, "shell"]

    def sh(*argv, timeout=30):
        return subprocess.check_output([*adb, *argv], encoding="utf-8", timeout=timeout).strip()

    if sh("getprop", "ro.boot.qemu.avd_name") != "DawnYewValidationApi36" or sh("getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Only the disposable DawnYewValidationApi36 emulator is supported")
    if sh("settings", "get", "global", "airplane_mode_on") != "1":
        raise SystemExit("Enable airplane mode on the test emulator first")
    output = args.output
    output.mkdir(exist_ok=False, parents=True)
    apk = sh("pm", "path", APP).removeprefix("package:").splitlines()[0]
    if not apk.startswith("/data/app/"):
        raise SystemExit("Install the isolated debug app and matching androidTest APK")
    services = sh("settings", "get", "secure", "enabled_accessibility_services")
    accessibility = sh("settings", "get", "secure", "accessibility_enabled")
    granted = sh("dumpsys", "package", APP)
    post_permission = "android.permission.POST_NOTIFICATIONS: granted=true" in granted
    listeners = sh("settings", "get", "secure", "enabled_notification_listeners")
    trace = ""
    try:
        if not post_permission:
            sh("pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
        if LISTENER not in listeners.split(":"):
            sh("cmd", "notification", "allow_listener", LISTENER)
        frame_session = record_frames(adb[:-1], output, 120 + args.samples * 20) if args.frame_timeline else nullcontext()
        with frame_session:
            sh("atrace", "--async_start", "-b", "16384", "-a", APP + "," + TEST, "view")
            try:
                if args.frame_timeline and "[boot]" not in sh("cat", "/sys/kernel/tracing/trace_clock"):
                    raise ValueError("FrameTimeline needs ftrace and Perfetto on CLOCK_BOOTTIME")
                report = sh("am", "instrument", "-w", "-e", "class", BENCH, "-e", "captureLatency", "1",
                            "-e", "fixture", args.fixture, "-e", "samples", str(args.samples), RUNNER,
                            timeout=60 + args.samples * 20)
            finally:
                trace = sh("atrace", "--async_stop", "-b", "16384", "-a", APP + "," + TEST, "view", timeout=90)
    finally:
        if LISTENER not in listeners.split(":"):
            sh("cmd", "notification", "disallow_listener", LISTENER)
        for key, old in [("enabled_accessibility_services", services), ("accessibility_enabled", accessibility)]:
            if old in ("null", ""):
                sh("settings", "delete", "secure", key)
            else:
                sh("settings", "put", "secure", key, old)
        if not post_permission:
            sh("pm", "revoke", APP, "android.permission.POST_NOTIFICATIONS")
    events = read_events(trace)
    if events:
        with (output / "events.csv").open("w", newline="", encoding="utf-8") as stream:
            writer = csv.writer(stream)
            writer.writerow(["trace_offset_us", "phase"])
            writer.writerows([(ts - events[0][0], phase) for ts, phase in events])
    if not re.search(r"OK \(1 test\)", report):
        raise SystemExit(report[-4500:])
    rows = relative_samples(events, args.samples)
    if args.frame_timeline:
        write_anchors(output / "frame-anchors.csv", [t for t, phase in events if phase == "input"], rows)
    present_ns = {int(i): int(t) for i, t in re.findall(r"stagePresent=(\d+) (-?\d+)", report)}
    if len(present_ns) != len(rows):
        raise ValueError("Missing SurfaceFlinger observations from test instrumentation")
    results = [summarize(row, present_ns[i] // 1000 if present_ns[i] >= 0 else None) for i, row in enumerate(rows)]
    offsets, spans, detail = zip(*results)
    critical_headers = [a + "_to_" + b for a, b in zip(CRITICAL, CRITICAL[1:])]
    write_csv(output / "phase-offsets-ms.csv", [*PHASES, "present", "ready"], offsets)
    write_csv(output / "critical-path-ms.csv", critical_headers, spans)
    write_csv(output / "parallel-detail-ms.csv", list(next((d for d in detail if d), {})), detail)
    metadata = {"apk_sha256": sh("sha256sum", apk).split()[0], "fixture": args.fixture, "samples": args.samples,
                "api": sh("getprop", "ro.build.version.sdk"), "cpus": sh("getconf", "_NPROCESSORS_ONLN"),
                "display": sh("wm", "size"), "density": sh("wm", "density"),
                "build": sh("getprop", "ro.build.fingerprint"),
                "test_apk_sha256": sh("sha256sum", sh("pm", "path", TEST).removeprefix("package:").splitlines()[0]).split()[0],
                "observer": "event-driven window additions and target content changes, no repeated UI polling during OCR",
                "process": "am instrument restarts target process; first sample identified separately, later samples share it",
                "clock": "ftrace device timestamps; presentation fence converted on-device from CLOCK_MONOTONIC",
                "warmup": "only the normal foreground service warm-up; no synthetic OCR priming"}
    (output / "metadata.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n")
    print(f"{len(rows)} attempts; {sum('timeout' in row for row in rows)} had no observed editable review within 12s")
    if args.trace_processor:
        analyze_frames(output, args.trace_processor)
    for name in ("formDrawn", "formFrameCommitted", "present", "interactive", "noticeDelivered", "ready"):
        vals = [row[name] / 1000 for row in offsets if name in row]
        label = "legacy_surface_present" if name == "present" else name
        print(f"{label}: {len(vals)} samples; mean {statistics.mean(vals):.1f} ms, "
              f"median {statistics.median(vals):.1f} ms" if vals else f"{label}: platform did not expose a timestamp")


if __name__ == "__main__":
    main()
