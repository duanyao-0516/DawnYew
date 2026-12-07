import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "test-ocr-amounts.py"
spec = importlib.util.spec_from_file_location("ocr_amount_test", SCRIPT)
ocr = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ocr)


class ScreenshotLabelsTest(unittest.TestCase):
    def test_explicit_positive_sign_and_unsigned_amount_have_different_directions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ("+12.34.png", "-12.34.png", "12.34.png"):
                (root / name).write_bytes(b"image")
            samples = {s["source"].name: s for s in ocr.collect_samples(root)}
            self.assertEqual(1234, samples["+12.34.png"]["expectedSignedMinor"])
            self.assertEqual(1234, samples["12.34.png"]["expectedSignedMinor"])
            self.assertEqual("INCOME", samples["+12.34.png"]["expectedDirection"])
            self.assertEqual("EXPENSE", samples["12.34.png"]["expectedDirection"])
            self.assertEqual("EXPENSE", samples["-12.34.png"]["expectedDirection"])

    def test_signed_decimal_labels_are_exact_minor_units_and_inputs_are_anonymous(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "-1.98.jpeg").write_bytes(b"first")
            (root / "-35.50.jpeg").write_bytes(b"second")
            (root / "0.29.png").write_bytes(b"third")
            samples = ocr.collect_samples(root)
            self.assertEqual([-198, -3550, 29], [s["expectedSignedMinor"] for s in samples])
            self.assertEqual(["case-001", "case-002", "case-003"], [s["id"] for s in samples])
            self.assertNotEqual(samples[0]["sha256"], samples[1]["sha256"])

    def test_invalid_or_ambiguous_labels_are_not_silently_coerced(self):
        for name in ("1.989.png", "01.98.png", "price-1.98.png", "NaN.png", "1.png", "1e2.png", "92233720368547758.08.png"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                (Path(directory) / name).write_bytes(b"image")
                with self.assertRaises(ValueError):
                    ocr.collect_samples(Path(directory))

    def test_empty_corpus_and_empty_image_are_errors(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(ValueError):
                ocr.collect_samples(root)
            (root / "1.98.jpeg").touch()
            with self.assertRaises(ValueError):
                ocr.collect_samples(root)


class BusinessCorpusTest(unittest.TestCase):
    def test_register_check_and_detect_changed_or_repeated_image(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "input.png"
            source.write_bytes(b"opaque image bytes")
            manifest = root / "corpus" / "manifest.json"
            expected = {"amountMinor": 10, "direction": "INCOME", "autoBookEligible": False}
            ocr.add_case(manifest, source, "refund", "original", expected)
            samples = ocr.load_corpus(manifest)
            self.assertEqual(samples[0]["label"]["business"], expected)
            with self.assertRaisesRegex(ValueError, "Already registered"):
                ocr.add_case(manifest, source, "another-name", "original", expected)
            orphan = manifest.parent / "images" / "another.png"
            orphan.write_bytes(b"orphan")
            with self.assertRaisesRegex(ValueError, "unregistered"):
                ocr.load_corpus(manifest)
            orphan.unlink()
            samples[0]["source"].write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "checksum"):
                ocr.load_corpus(manifest)

    def test_each_pass_is_required_and_an_explicit_null_differs_from_a_missing_field(self):
        sample = {"id": "negative", "sha256": "abcd", "label": {"business": {"direction": None}}}
        row = {"id": "case-001", "pass": 1, "sha256": "abcd", "businessParser": {"direction": None}}
        results, unexpected = ocr.evaluate([sample], 3, {"observations": [
            row, dict(row, **{"pass": 2, "businessParser": {}}), dict(row, **{"pass": 4})]})
        self.assertEqual(results[0]["mismatches"], {})
        self.assertEqual(results[1]["mismatches"]["direction"], [None, "<missing>"])
        self.assertEqual(results[2]["mismatches"]["observationCount"], [1, 0])
        self.assertTrue(unexpected)
        duplicates, _ = ocr.evaluate([sample], 1, {"observations": [row, row]})
        self.assertEqual(duplicates[0]["mismatches"]["observationCount"], [1, 2])

    def test_explicit_field_failure_cannot_be_offset_by_other_rounds(self):
        expected = {"amountMinor": 1340, "direction": "EXPENSE"}
        sample = {"id": "fare", "sha256": "a", "label": {"business": expected}}
        rows = [{"id": "case-001", "pass": p, "sha256": "a", "businessParser": {
                    **expected, "amountMinor": 642 if p == 2 else 1340}} for p in range(1, 4)]
        results, _ = ocr.evaluate([sample], 3, {"observations": rows})
        self.assertEqual([r["mismatches"] for r in results], [{}, {"amountMinor": [1340, 642]}, {}])

    def test_invalid_oracle_types_are_rejected(self):
        for label in ({}, {"amountMinor": False}, {"direction": "refund"}, {"amountWrong": 42}):
            with self.subTest(label=label), self.assertRaises(ValueError):
                ocr.check_oracle(label)


if __name__ == "__main__":
    unittest.main()
