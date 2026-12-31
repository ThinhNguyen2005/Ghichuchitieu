import json
import unittest

from notepay_ci_diagnostics import LOGGER, read_allowlist, summarize


class DiagnosticArtifactTest(unittest.TestCase):
    def test_artifact_accepts_exact_known_codes_and_never_copies_text(self):
        marker = "PRIVATE_NOTE_PRIVATE_AMOUNT_PRIVATE_TOKEN"
        lines = [
            "E/NotePayDiagnostic( 123): AUTH_SIGN_IN_FAILED\n",
            "01-30 23:04:25.053  6974 17070 I NotePayDiagnostic: CAPTURE_SAVED\n",
            "01-30 23:04:25.053  6974 17070 I NotePayDiagnostic: CAPTURE_SAVED\n",
            f"E/NotePayDiagnostic( 123): AUTH_SIGN_IN_FAILED {marker}\n",
            "I/WrongTag( 456): CAPTURE_SAVED\n",
            "I/NotePayDiagnostic( 123): UNKNOWN_EVENT\n",
            f"E/AndroidRuntime( 123): Caused by: IOException: {marker}\n",
            f"NotificationService delivered email@example.invalid {marker}\n",
        ]

        artifact = summarize(lines, read_allowlist(LOGGER.read_text(encoding="utf-8")))
        self.assertEqual(artifact, {
            "event_counts": {"AUTH_SIGN_IN_FAILED": 1, "CAPTURE_SAVED": 2},
            "omitted_lines": 5,
        })
        self.assertNotIn(marker, json.dumps(artifact))
        self.assertNotIn("example.invalid", json.dumps(artifact))

    def test_source_drift_and_empty_allowlist_fail_closed(self):
        prefix = "internal enum class DiagnosticEvent(val releaseError: Boolean = false) {\n"
        for body in ("", "    KNOWN,\n    KNOWN,\n", "    UNKNOWN(\"not fixed\"),\n"):
            with self.subTest(body=body), self.assertRaises(ValueError):
                read_allowlist(prefix + body + "}")

    def test_empty_input_is_safe(self):
        self.assertEqual(summarize([], set()), {"event_counts": {}, "omitted_lines": 0})


if __name__ == "__main__":
    unittest.main()
