#!/usr/bin/env python3
"""Read a local trace produced by measure-capture.py --frame-timeline, using an installed
Perfetto trace_processor_shell v59+. All processing is local. No screenshots are captured."""
import argparse
import csv
import io
import re
import subprocess
import tempfile
import time
import uuid
from contextlib import contextmanager
from pathlib import Path


@contextmanager
def record_frames(adb, output, seconds):
    # This session only records SurfaceFlinger FrameTimeline. It can coexist with atrace,
    # whose fixed-name application markers use the verified ftrace [boot] clock.
    key = "dy_capture_" + uuid.uuid4().hex
    remote = "/data/misc/perfetto-traces/" + key + ".pftrace"
    config = "/data/misc/perfetto-configs/" + key + ".pbtxt"

    def command(*args):
        return subprocess.check_output([*adb, *args], encoding="utf-8", timeout=25).strip()

    pid = None
    try:
        with tempfile.TemporaryDirectory() as tmp:
            spec = Path(tmp) / "frames.pbtxt"
            spec.write_text('buffers { size_kb: 16384 fill_policy: RING_BUFFER }\n'
                            'builtin_data_sources { primary_trace_clock: BUILTIN_CLOCK_BOOTTIME }\n'
                            'data_sources { config { name: "android.surfaceflinger.frametimeline" } }\n'
                            f'duration_ms: {seconds * 1000}\n')
            command("push", str(spec), config)
        message = command("shell", "perfetto", "--background-wait", "--txt", "-c", config, "-o", remote)
        ids = re.findall(r"^\d+$", message, re.M)
        if len(ids) != 1:
            raise ValueError("Perfetto did not start a single FrameTimeline session: " + message)
        pid = ids[0]
        yield
    finally:
        try:
            if pid is not None:
                # The name is unique to this capture. A reused process ID is never signalled.
                cmdline = command("shell", f"cat /proc/{pid}/cmdline 2>/dev/null || true")
                if remote in cmdline:
                    command("shell", "kill", "-INT", pid)
                    for _ in range(50):
                        if remote not in command("shell", f"cat /proc/{pid}/cmdline 2>/dev/null || true"):
                            break
                        time.sleep(0.1)
                    else:
                        raise TimeoutError("FrameTimeline did not finish flushing")
                command("pull", remote, str(output / "display.pftrace"))
        finally:
            command("shell", "rm", "-f", remote, config)


# Minimize over actual, presented app-layer frames. Capture the first-seen time even for
# dropped attempts so an old layer's later closing frame cannot become a new review.
FRAMES = """
WITH app_frames AS (
  SELECT layer_name, ts, dur, display_frame_token, present_type,
         MIN(ts) OVER (PARTITION BY layer_name) AS layer_first
  FROM actual_frame_timeline_slice
  WHERE layer_name GLOB '*DawnYew 记账确认#*' AND surface_frame_token IS NOT NULL
)
SELECT a.layer_name, a.layer_first, a.ts AS queued, f.ts+f.dur AS present
FROM app_frames a JOIN actual_frame_timeline_slice f USING (display_frame_token)
WHERE f.surface_frame_token IS NULL AND f.dur > 0 AND a.dur > 0
  AND a.present_type IN ('Early Present','On-time Present','Late Present')
  AND f.present_type IN ('Early Present','On-time Present','Late Present')
ORDER BY present
"""


def write_anchors(path, input_times, samples):
    with path.open("w", newline="") as stream:
        w = csv.writer(stream)
        w.writerow(["sample", "input_boot_ns", "draw_boot_ns", "notice_boot_ns", "interactive_boot_ns",
                    "safe_end_boot_ns"])
        for i, (origin, sample) in enumerate(zip(input_times, samples), 1):
            def timestamp(name):
                return (origin + sample[name]) * 1000 if name in sample else ""
            interactive = timestamp("interactive")
            # Instrumentation retains the form for at least 350 ms after the interactive marker.
            # Stay strictly inside that interval and before the next tap, excluding exit transitions.
            safe_end = min(interactive + 300_000_000, timestamp("sampleEnd")) if interactive else ""
            w.writerow([i, origin * 1000, timestamp("formDrawn"), timestamp("noticeDelivered"), interactive, safe_end])


def analyze_frames(directory, processor):
    result = subprocess.check_output([str(processor), "query", "--no-agent", "--format", "csv",
                                      str(directory / "display.pftrace"), FRAMES], encoding="utf-8")
    frames = list(csv.DictReader(io.StringIO(result)))
    with (directory / "frame-anchors.csv").open() as f:
        samples = list(csv.DictReader(f))
    with (directory / "phase-offsets-ms.csv").open() as f:
        phases = {r["sample"]: r for r in csv.DictReader(f)}
    good = observed = 0
    with (directory / "display-present-ms.csv").open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["sample", "status", "present_ms", "notice_ms", "display_and_notice_ms", "interactive_ms",
                         "display_notice_and_interactive_ms"])
        for sample in samples:
            origin = int(sample["input_boot_ns"])
            if not all(sample[key] for key in ("draw_boot_ns", "interactive_boot_ns", "notice_boot_ns")):
                writer.writerow([sample["sample"], "missing review or notification", "", "", "", "", ""])
                continue
            observed += 1
            draw, limit = int(sample["draw_boot_ns"]), int(sample["safe_end_boot_ns"])
            build = origin + round(float(phases[sample["sample"]]["formBuildBegin"]) * 1e6)
            available = [f for f in frames if build <= int(f["layer_first"]) <= int(f["queued"]) <= limit
                         and draw <= int(f["present"]) <= limit]
            if len({f["layer_name"] for f in available}) != 1:
                status = "ambiguous review layers" if available else "no matched presented frame"
                writer.writerow([sample["sample"], status, "", "", "", "", ""])
                continue
            display, notice, edit = [(value - origin) / 1e6 for value in
                                     (min(int(f["present"]) for f in available), int(sample["notice_boot_ns"]), int(sample["interactive_boot_ns"]))]
            writer.writerow([sample["sample"], "presented", *[round(x, 3) for x in
                             (display, notice, max(display, notice), edit, max(display, notice, edit))]])
            good += 1
    print(f"{good}/{len(samples)} attempts matched a presented review frame and delivered notification")
    if good != observed or not good:
        raise SystemExit("See display-present-ms.csv for missing frame matches")


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("directory", type=Path)
    args.add_argument("--trace-processor", required=True, type=Path)
    opts = args.parse_args()
    analyze_frames(opts.directory, opts.trace_processor)
