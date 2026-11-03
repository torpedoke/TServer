"""Pure verdict regressions for test-basic-room-features.py; no server or network."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("basic_room_probe", Path(__file__).with_name("test-basic-room-features.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class FinalVerdictTest(unittest.TestCase):
    def cleanup(self):
        return {"authenticatedStop": True, "forced": False, "exitCode": 0}

    def test_late_start_error_after_first_check_vetoes_pass(self):
        notices = []
        self.assertFalse(any(n["phase"] == "START_AND_MATCH" for n in notices))
        result = {"status": "PASS"}
        # The background pump appends this after the optimistic check, before joining.
        notices.append({"phase": "START_AND_MATCH", "line": "game running without a loaded level!!!"})
        result["levelLogNotices"] = notices
        probe.finalize_verdict(result, self.cleanup())
        self.assertEqual("FAIL", result["status"])
        self.assertIn("final drained log", result["error"])

    def test_shutdown_only_notice_keeps_functional_pass(self):
        result = {"status": "PASS", "levelLogNotices": [{"phase": "STOP_CLEANUP", "line": "loaded-level cleanup noise"}]}
        probe.finalize_verdict(result, self.cleanup())
        self.assertEqual("PASS", result["status"])

    def test_clean_run_stays_pass(self):
        result = {"status": "PASS", "levelLogNotices": []}
        probe.finalize_verdict(result, self.cleanup())
        self.assertEqual("PASS", result["status"])

    def test_earlier_failure_is_not_replaced_or_promoted(self):
        result = {"status": "FAIL", "error": "prior SDK rejection", "levelLogNotices": [{"phase": "START_AND_MATCH"}]}
        probe.finalize_verdict(result, self.cleanup())
        self.assertEqual({"status": "FAIL", "error": "prior SDK rejection", "levelLogNotices": [{"phase": "START_AND_MATCH"}]}, result)

    def test_each_cleanup_failure_vetoes_pass(self):
        for delta in ({"authenticatedStop": False}, {"forced": True}, {"exitCode": 1}, {"logError": "pump did not join"}):
            with self.subTest(delta=delta):
                cleanup = self.cleanup(); cleanup.update(delta)
                result = {"status": "PASS", "levelLogNotices": []}
                probe.finalize_verdict(result, cleanup)
                self.assertEqual("FAIL", result["status"])
                self.assertIn("shutdown failed", result["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
