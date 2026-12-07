#!/usr/bin/env python3
"""Run production Android OCR on local labeled screenshots without launching the bookkeeping app.

Business expectations are maintained independently of OCR. Only the host reads filenames as labels. Images sent to the standalone test APK are anonymous.
Private images/full OCR reports stay under .local and are removed from the device after the run.
"""
from __future__ import annotations

import argparse
import fcntl
from decimal import Decimal
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.dawnyew.platform.test"
TEST = "com.dawnyew.platform.ocr.ScreenshotAmountRecognitionTest"
LABEL = re.compile(r"[+-]?(?:0|[1-9][0-9]*)\.[0-9]{2}\Z")


def collect_samples(directory: Path) -> list[dict]:
    files = sorted(p for p in directory.iterdir() if p.is_file() and p.suffix.lower() in {".png", ".jpg", ".jpeg"})
    if not 1 <= len(files) <= 32:
        raise ValueError("Expected 1–32 PNG/JPEG files; each stem must be a signed amount with two decimal places")
    result = []
    for index, file in enumerate(files, 1):
        if not LABEL.fullmatch(file.stem):
            raise ValueError(f"Invalid amount filename: {file.name}")
        if not 0 < file.stat().st_size <= 20 * 1024 * 1024:
            raise ValueError(f"Sample must contain 1 byte–20 MiB: {file.name}")
        minor = int(Decimal(file.stem) * 100)
        if abs(minor) > 2**63 - 1:
            raise ValueError(f"Amount exceeds signed minor-unit range: {file.name}")
        result.append({"id": f"case-{index:03d}", "source": file, "expectedSignedMinor": minor,
                       "expectedDirection": "INCOME" if file.stem.startswith("+") else "EXPENSE",
                       "sha256": hashlib.sha256(file.read_bytes()).hexdigest()})
    return result


def sdk_root() -> Path:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(key):
            return Path(os.environ[key]).expanduser()
    properties = ROOT / "local.properties"
    if properties.exists():
        for line in properties.read_text().splitlines():
            if line.startswith("sdk.dir="):
                return Path(line.removeprefix("sdk.dir=").replace("\\:", ":").replace("\\\\", "\\"))
    return Path.home() / "Library/Android/sdk"


def write_json(file: Path, value: object) -> None:
    tmp = file.with_name(uuid.uuid4().hex + ".tmp")
    try:
        with tmp.open("x") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
        tmp.replace(file)
    finally:
        tmp.unlink(missing_ok=True)


DEFAULT_MANIFEST = ROOT / ".local/ocr-corpus/manifest.json"
BUSINESS_FIELDS = set("""
    amountMinor direction hasBillEvidence settlementState disposition autoBookEligible
    expectedDebitMinor dueDate countdown merchant product categoryHint localDate localTime preferredTime
""".split())


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def check_oracle(expected: dict) -> None:
    if not isinstance(expected, dict) or not expected or expected.keys() - BUSINESS_FIELDS:
        raise ValueError(f"Expected known business fields: {expected}")
    for field, value in expected.items():
        if field in {"amountMinor", "expectedDebitMinor"}:
            valid = value is None or type(value) is int and 0 <= value < 2**63
        elif field in {"hasBillEvidence", "autoBookEligible"}:
            valid = type(value) is bool
        elif field == "direction":
            valid = value in ("EXPENSE", "INCOME", None)
        else:
            valid = value is None or isinstance(value, str)
        if not valid:
            raise ValueError(f"Invalid oracle for {field}: {value!r}")


def load_corpus(manifest: Path) -> list[dict]:
    registration = manifest.parent / ".registration.lock"
    if registration.exists():
        with registration.open("r") as lock:
            fcntl.flock(lock, fcntl.LOCK_SH)
            return read_corpus(manifest)
    return read_corpus(manifest)


def read_corpus(manifest: Path) -> list[dict]:
    obj = json.loads(manifest.read_text())
    if not isinstance(obj, dict) or obj.get("schemaVersion") != 1 or not isinstance(obj.get("cases"), list) or not obj["cases"]:
        raise ValueError(f"Empty or unsupported corpus: {manifest}")
    seen_ids, seen_hashes = set(), set()
    samples = []
    for case in obj["cases"]:
        if not isinstance(case, dict):
            raise ValueError("Invalid corpus case")
        name = case["id"]
        if not isinstance(name, str) or not name.strip() or name in seen_ids:
            raise ValueError(f"Empty or duplicate sample ID: {name!r}")
        image = (manifest.parent / case["file"]).resolve()
        if not image.is_relative_to(manifest.parent.resolve()) or not image.is_file():
            raise ValueError(f"{name}: missing or external corpus image")
        if image.suffix.lower() not in {".jpg", ".jpeg", ".png"} or not 0 < image.stat().st_size <= 20 * 1024**2:
            raise ValueError(f"{name}: invalid image extension or size")
        checksum = digest(image)
        if checksum != case["sha256"] or checksum in seen_hashes:
            raise ValueError(f"{name}: image checksum changed or duplicate image")
        check_oracle(case["expected"])
        if not {"amountMinor", "direction"} <= case["expected"].keys():
            raise ValueError(f"{name}: missing amount or direction oracle")
        samples.append({"id": name, "source": image, "sha256": checksum,
                        "group": case.get("group"), "label": {"business": case["expected"]}})
        seen_ids.add(name)
        seen_hashes.add(checksum)
    images = manifest.parent / "images"
    if images.is_dir():
        registered = {s["source"] for s in samples}
        orphans = sorted(p for p in images.rglob("*") if p.is_file() and
                         p.suffix.lower() in {".png", ".jpeg", ".jpg"} and p.resolve() not in registered)
        if orphans:
            raise ValueError(f"{len(orphans)} unregistered corpus images, including {orphans[0].name}")
    return samples


def add_case(manifest: Path, image: Path, case_id: str, group: str, expected: dict) -> None:
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}", case_id or ""):
        raise ValueError("--id requires a unique short identifier")
    check_oracle(expected)
    if not {"amountMinor", "direction"} <= expected.keys():
        raise ValueError("Include expected amountMinor and direction (use null for an unknown field)")
    if image.suffix.lower() not in {".png", ".jpg", ".jpeg"} or not 0 < image.stat().st_size <= 20 * 1024**2:
        raise ValueError("Expected a non-empty PNG/JPEG file up to 20 MiB")
    data = image.read_bytes()
    checksum = hashlib.sha256(data).hexdigest()
    images = manifest.parent / "images"
    images.mkdir(parents=True, mode=0o700, exist_ok=True)
    with (manifest.parent / ".registration.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        obj = json.loads(manifest.read_text()) if manifest.exists() else {"schemaVersion": 1, "cases": []}
        if obj.get("schemaVersion") != 1 or not isinstance(obj.get("cases"), list):
            raise ValueError("Unsupported corpus manifest")
        for old in obj["cases"]:
            if old["id"] == case_id or old["sha256"] == checksum:
                raise ValueError(f"Already registered as {old['id']}")
        destination = images / (checksum + image.suffix.lower())
        if destination.exists() and digest(destination) != checksum:
            raise ValueError("Existing image checksum mismatch")
        if not destination.exists():
            temporary = images / (uuid.uuid4().hex + ".tmp")
            try:
                with temporary.open("xb") as stream:
                    os.fchmod(stream.fileno(), 0o600)
                    stream.write(data)
                temporary.replace(destination)
            finally:
                temporary.unlink(missing_ok=True)
        obj["cases"].append({"id": case_id, "file": str(destination.relative_to(manifest.parent)),
                             "sha256": checksum, "group": group, "expected": expected})
        write_json(manifest, obj)


def evaluate(samples, repeats, report):
    """Account for every expected observation, including dropped/duplicated passes."""
    observed = {}
    unexpected = []
    for row in report.get("observations", []):
        key = (row.get("id"), row.get("pass"))
        observed.setdefault(key, []).append(row)
    results = []
    for i, sample in enumerate(samples, 1):
        for n in range(1, repeats + 1):
            rows = observed.pop((f"case-{i:03d}", n), [])
            row = rows[0] if len(rows) == 1 else {}
            actual = row.get("businessParser") or {}
            errors = {}
            if len(rows) != 1:
                errors["observationCount"] = [1, len(rows)]
            elif row.get("error") or row.get("sha256") != sample["sha256"]:
                errors["inference"] = row.get("error") or "checksum mismatch"
            for field, expected in sample["label"].get("business", {}).items():
                if field not in actual or type(actual[field]) is not type(expected) or actual[field] != expected:
                    errors[field] = [expected, actual.get(field, "<missing>")]
            if "signedMinor" in sample["label"] and row.get("evaluation", {}).get("exactSignedToken") is not True:
                errors["signedToken"] = sample["label"]["signedMinor"]
            results.append({"id": sample["id"], "pass": n, "mismatches": errors})
    for key in observed:
        unexpected.append(str(key))
    return results, unexpected


def upload(base, remote, name, stream):
    cmd = shlex.quote(f"cat > {shlex.quote(remote + '/' + name)}")
    subprocess.run(base + ["shell", "run-as", PACKAGE, "sh", "-c", cmd], stdin=stream, check=True, timeout=90)


def run_batch(base, directory, samples, repeats):
    directory.mkdir(mode=0o700)
    run_id = uuid.uuid4().hex
    remote = f"files/ocr-amount-tests/{run_id}"
    aliases = [(f"case-{i:03d}", s) for i, s in enumerate(samples, 1)]
    write_json(directory / "inputs.json", {"repeats": repeats, "samples": [
        {"id": alias, "sha256": s["sha256"]} for alias, s in aliases]})
    write_json(directory / "expected.json", {alias: s["label"] for alias, s in aliases})
    write_json(directory / "case-ids.json", {alias: s["id"] for alias, s in aliases})
    errors = []
    report = {}
    try:
        subprocess.run(base + ["shell", "run-as", PACKAGE, "mkdir", "-p", remote], check=True, timeout=30)
        for filename in ("inputs.json", "expected.json"):
            with (directory / filename).open("rb") as stream:
                upload(base, remote, filename, stream)
        for alias, sample in aliases:
            with sample["source"].open("rb") as stream:
                upload(base, remote, alias + ".image", stream)
        log = directory / "instrumentation.log"
        with log.open("w") as stream:
            try:
                proc = subprocess.run(base + ["shell", "am", "instrument", "-w", "-r", "-e", "class", TEST,
                    "-e", "ocrRunId", run_id, f"{PACKAGE}/androidx.test.runner.AndroidJUnitRunner"],
                    stdout=stream, stderr=subprocess.STDOUT, timeout=max(180, len(samples) * repeats * 25))
            except subprocess.TimeoutExpired:
                errors.append("instrumentation timed out")
                subprocess.run(base + ["shell", "am", "force-stop", PACKAGE], timeout=20, check=True)
            else:
                if proc.returncode or "OK (1 test)" not in log.read_text():
                    errors.append("instrumentation failed")
        file = directory / "report.json"
        with file.open("wb") as stream:
            subprocess.run(base + ["exec-out", "run-as", PACKAGE, "cat", remote + "/report.json"],
                           stdout=stream, stderr=subprocess.PIPE, timeout=90, check=True)
        report = json.loads(file.read_text())
        if report.get("summary", {}).get("runs") != len(samples) * repeats:
            errors.append("incomplete device report")
    except KeyboardInterrupt:
        subprocess.run(base + ["shell", "am", "force-stop", PACKAGE], timeout=20, check=True)
        raise
    except (OSError, ValueError, subprocess.SubprocessError) as failure:
        errors.append(str(failure))
    finally:
        try:
            subprocess.run(base + ["shell", "run-as", PACKAGE, "rm", "-rf", remote], check=True, timeout=30)
        except subprocess.SubprocessError as failure:
            errors.append(f"could not clean device run {run_id}: {failure}")
    results, unexpected = evaluate(samples, repeats, report)
    return results, errors + unexpected


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--manifest", type=Path, help="Business-field corpus (default .local/ocr-corpus/manifest.json)")
    source.add_argument("--input-dir", type=Path, help="Legacy signed-token test from amount filenames")
    parser.add_argument("--case", action="append", default=[], metavar="ID", help="Diagnose one or more registered cases")
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--adb-port", type=int, help="ADB server port")
    parser.add_argument("--repeats", type=int, choices=range(1, 6), default=3)
    parser.add_argument("--validate-only", action="store_true", help="Verify dataset integrity without using a device")
    parser.add_argument("--skip-build", action="store_true", help="Use an already built test APK")
    parser.add_argument("--add", type=Path, metavar="IMAGE", help="Register a new independently labeled screenshot")
    parser.add_argument("--id", dest="case_id")
    parser.add_argument("--group", default="original")
    parser.add_argument("--expect", help="Expected business fields as JSON")
    args = parser.parse_args()
    if args.add:
        if args.input_dir or not args.expect or not args.case_id:
            parser.error("--add requires --id and --expect and works with a corpus manifest")
        add_case((args.manifest or DEFAULT_MANIFEST).expanduser().resolve(), args.add.expanduser(),
                 args.case_id, args.group, json.loads(args.expect))
        print(f"Registered {args.case_id}")
        return 0
    if args.case_id or args.expect:
        parser.error("--id and --expect are used with --add")
    if args.input_dir:
        samples = collect_samples(args.input_dir.expanduser().resolve())
        for sample in samples:
            sample["label"] = {"signedMinor": sample["expectedSignedMinor"], "direction": sample["expectedDirection"]}
    else:
        samples = load_corpus((args.manifest or DEFAULT_MANIFEST).expanduser().resolve())
    if args.case:
        wanted = set(args.case)
        unknown = wanted - {s["id"] for s in samples}
        if unknown:
            raise ValueError(f"Unknown case IDs: {sorted(unknown)}")
        samples = [s for s in samples if s["id"] in wanted]
        print("Selected subset for diagnosis", flush=True)
    print(f"Validated {len(samples)} screenshots", flush=True)
    if args.validate_only:
        return 0
    adb = [str(sdk_root() / "platform-tools/adb")]
    if args.adb_port:
        adb += ["-P", str(args.adb_port)]
    devices = subprocess.check_output(adb + ["devices"], text=True)
    available = [line.split()[0] for line in devices.splitlines()[1:] if line.split()[1:2] == ["device"]]
    serial = args.serial or (available[0] if len(available) == 1 else None)
    if serial not in available:
        raise ValueError("Select a connected authorized Android device using --serial")
    base = adb + ["-s", serial]
    run_id = uuid.uuid4().hex
    output = ROOT / ".local/ocr-amount-tests" / run_id
    output.mkdir(parents=True, mode=0o700)
    print(f"Report directory: {output}", flush=True)
    apk = ROOT / "platform/android/build/outputs/apk/androidTest/debug/android-debug-androidTest.apk"
    if not args.skip_build:
        with (output / "build.log").open("w") as log:
            subprocess.run([str(ROOT / "dev.sh"), "gradle", ":platform:android:assembleDebugAndroidTest",
                            "--offline", "--console=plain"], stdout=log, stderr=subprocess.STDOUT, check=True)
    write_json(output / "run.json", {"serial": serial, "repeats": args.repeats, "testApkSha256": digest(apk),
        "rebuilt": not args.skip_build, "sourceHead": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()})
    all_results, errors = [], []
    lock_name = hashlib.sha256(serial.encode()).hexdigest()[:20] + ".lock"
    with (output.parent / lock_name).open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with (output / "install.log").open("w") as log:
            subprocess.run(base + ["install", "-r", str(apk)], stdout=log, stderr=subprocess.STDOUT, timeout=120, check=True)
        size = 32 if args.input_dir else 16
        if args.input_dir:
            write_json(output / "labels.json", [{"id": sample["id"], "filename": sample["source"].name,
                "expectedSignedMinor": sample["expectedSignedMinor"], "expectedDirection": sample["expectedDirection"],
                "sha256": sample["sha256"]} for sample in samples])
        for start in range(0, len(samples), size):
            batch = samples[start:start + size]
            name = f"batch-{start // size + 1:03d}"
            results, failures = run_batch(base, output / name, batch, args.repeats)
            if args.input_dir and (output / name / "report.json").is_file():
                (output / "report.json").symlink_to(Path(name) / "report.json")
            all_results.extend(results)
            errors.extend(f"{name}: {reason}" for reason in failures)
            matched = sum(not r["mismatches"] for r in results)
            print(f"{name}: {matched}/{len(results)} passed", flush=True)
            summary = {"samples": len(samples), "requestedRuns": args.repeats * len(samples),
                       "passedByRound": [sum(r["pass"] == n and not r["mismatches"] for r in all_results)
                                         for n in range(1, args.repeats + 1)],
                       "evaluated": len(all_results), "errors": errors,
                       "failures": [r for r in all_results if r["mismatches"]]}
            write_json(output / "summary.json", summary)
    print(f"Passed per round: {summary['passedByRound']} / {len(samples)}. Details: {output / 'summary.json'}")
    return int(bool(errors or summary["failures"] or summary["requestedRuns"] != len(all_results)))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except (KeyError, OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(2)
