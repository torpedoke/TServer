"""F1-WORKER CLI regressions; no server, credentials, deployment or shell execution."""
import argparse
import importlib.util
from pathlib import Path
import unittest
import urllib.error

spec = importlib.util.spec_from_file_location("cluster_control", Path(__file__).with_name("cluster-control.py"))
control = importlib.util.module_from_spec(spec)
spec.loader.exec_module(control)


class Clock:
    def __init__(self):
        self.now = 0
    def __call__(self):
        return self.now
    def sleep(self, duration):
        self.now += duration


class CommandCliTest(unittest.TestCase):
    target = {"cluster": "local", "server": "a", "instance": "original"}
    scope = {"session": "host:1:session", "generation": 0}
    identifier = "cmd.1793700000000.00000000-0000-0000-0000-000000000001"

    def pending(self):
        return {"version": 1, "status": "VALUE", "value": {"requestId": self.identifier, "receiptState": "PENDING", "target": self.target}}

    def returned(self, status="SUCCESS"):
        return {"version": 1, "status": "VALUE", "value": {"requestId": self.identifier, "receiptState": "RETURNED",
                "commandStatus": status, "businessCompletion": "NOT_OBSERVED", "target": self.target}}

    def args(self, **changes):
        values = dict(body=None, transfer=None, operation_id=None, target=None, spec="main-0", op="command", command="room restart", request_id=self.identifier)
        values.update(changes)
        return argparse.Namespace(**values)

    def test_spec_is_resolved_once_then_target_and_scope_remain_pinned(self):
        calls = []
        def request(op, body, identifier):
            calls.append((op, dict(body), identifier))
            if op == "command-context":
                return {"version": 1, "status": "VALUE", "value": {"target": self.target, "scope": self.scope}}
            if op == "command":
                return self.pending()
            return self.returned()
        prepared, error = control.prepare(self.args(), request)
        self.assertIsNone(error)
        body, identifier = prepared
        clock = Clock()
        result = control.execute(request, "command", body, identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("RETURNED", result["value"]["receiptState"])
        self.assertEqual(["command-context", "command", "command-result"], [c[0] for c in calls])
        self.assertEqual(self.target, calls[1][1]["target"])
        self.assertEqual(self.scope, calls[1][1]["scope"])
        self.assertEqual(self.target, calls[2][1]["target"])
        self.assertEqual(self.identifier, calls[2][1]["operationId"])

    def test_stale_submit_never_reresolves_or_retries(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            return {"version": 1, "status": "STALE_ROOM"}
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("STALE_ROOM", result["status"])
        self.assertEqual(["command"], calls)

    def test_conflict_is_final_without_replay(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            return {"version": 1, "status": "KEY_CONFLICT"}
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("KEY_CONFLICT", result["status"])
        self.assertEqual(["command"], calls)

    def test_timeout_after_mutation_only_polls_original_command(self):
        calls = []
        def request(op, body, identifier):
            calls.append((op, dict(body)))
            if op == "command":
                raise TimeoutError("request might have executed")
            return self.returned()
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("RETURNED", result["value"]["receiptState"])
        self.assertEqual(["command", "command-result"], [c[0] for c in calls])
        self.assertEqual(self.target, calls[-1][1]["target"])

    def test_missing_receipt_after_unknown_is_not_false_nonexecution(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            if op == "command":
                raise TimeoutError()
            return {"version": 1, "status": "NOT_FOUND"}
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("OUTCOME_UNKNOWN", result["status"])
        self.assertFalse(result["value"]["retrySafe"])
        self.assertEqual(1, calls.count("command"))
        self.assertNotIn("command-context", calls)

    def test_wait_timeout_does_not_report_pending_as_success_or_retry(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            return self.pending()
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, .6, .2, clock, clock.sleep)
        self.assertEqual("UNKNOWN", result["value"]["receiptState"])
        self.assertEqual("CLIENT_WAIT_TIMEOUT", result["value"]["reason"])
        self.assertEqual("PENDING", result["value"]["lastObservedReceiptState"])
        self.assertEqual(1, calls.count("command"))

    def test_worker_unknown_is_terminal_and_not_polled_forever(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            return {"version": 1, "status": "VALUE", "value": {"receiptState": "UNKNOWN", "retrySafe": False}}
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("UNKNOWN", result["value"]["receiptState"])
        self.assertEqual(["command"], calls)

    def test_command_returned_accepted_is_not_rewritten_as_business_completion(self):
        clock = Clock()
        result = control.execute(lambda *args: self.returned("ACCEPTED"), "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("ACCEPTED", result["value"]["commandStatus"])
        self.assertEqual("NOT_OBSERVED", result["value"]["businessCompletion"])

    def test_query_uses_original_target_not_spec_lookup(self):
        with self.assertRaises(ValueError):
            control.prepare(self.args(op="command-result", operation_id=self.identifier), lambda *args: self.fail("Must not resolve"))
        prepared, error = control.prepare(self.args(op="command-result", spec=None, target="local/a/original", operation_id=self.identifier), lambda *args: self.fail("Read has no preprocessing request"))
        self.assertIsNone(error)
        self.assertEqual(self.target, prepared[0]["target"])

    def test_read_only_diagnostics_unknown_does_not_query_operation(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            raise TimeoutError()
        clock = Clock()
        control.execute(request, "room-diagnostics", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual(["room-diagnostics"], calls)

    def test_bad_command_and_invalid_id_are_rejected_before_submission(self):
        def request(*args):
            return {"version": 1, "status": "VALUE", "value": {"target": self.target, "scope": self.scope}}
        for command in ("status\nroom restart", "a" * 1025, "", "😀" * 513):
            with self.subTest(command=command[:20]), self.assertRaises(ValueError):
                control.prepare(self.args(command=command), request)
        with self.assertRaises(ValueError):
            control.prepare(self.args(request_id="an-arbitrary-reusable-id"), request)

    def test_credential_fields_are_redacted_recursively(self):
        result = control.redact({"value": [{"token": "must-not-print", "callbackToken": "must-not-print", "query": "must-not-print"}], "status": "VALUE"})
        self.assertEqual("VALUE", result["status"])
        self.assertTrue(all(v == "<redacted>" for v in result["value"][0].values()))

    def test_auth_failure_is_not_polled_or_echoed(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            raise urllib.error.HTTPError("http://127.0.0.1", 401, "contains-sensitive-detail", {}, None)
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual({"version": 1, "status": "NOT_AUTHORIZED"}, result)
        self.assertEqual(["command"], calls)

    def test_all_failed_receipt_queries_keep_original_unknown_identity_and_safe_cause(self):
        for cause in ("NOT_AUTHORIZED", "UNAVAILABLE", "INVALID_ARGUMENT", "NOT_FOUND", "EXPIRED", "STALE_ROOM", "OUTCOME_UNKNOWN", "DENIED"):
            with self.subTest(cause=cause):
                calls = []
                def request(op, body, identifier):
                    calls.append((op, dict(body), identifier))
                    if op == "command":
                        return self.pending()
                    return {"version": 1, "status": cause}
                clock = Clock()
                result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
                value = result["value"]
                self.assertEqual("OUTCOME_UNKNOWN", result["status"])
                self.assertEqual("UNKNOWN", value["receiptState"])
                self.assertEqual(self.identifier, value["requestId"])
                self.assertEqual(self.target, value["target"])
                self.assertFalse(value["retrySafe"])
                self.assertEqual("RECEIPT_QUERY_FAILED_" + cause, value["reason"])
                self.assertEqual(cause, value["queryCause"])
                self.assertEqual("PENDING", value["lastObservedReceiptState"])
                self.assertEqual(["command", "command-result"], [call[0] for call in calls])
                self.assertEqual(self.identifier, calls[-1][1]["operationId"])
                self.assertEqual(self.target, calls[-1][1]["target"])

    def test_first_explicit_command_denial_is_preserved_without_query(self):
        for cause in ("NOT_AUTHORIZED", "UNAVAILABLE", "INVALID_ARGUMENT", "NOT_FOUND", "DENIED"):
            with self.subTest(cause=cause):
                calls = []
                denial = {"version": 1, "status": cause}
                def request(op, body, identifier):
                    calls.append(op)
                    return denial
                clock = Clock()
                result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
                self.assertEqual(denial, result)
                self.assertEqual(["command"], calls)

    def test_http_query_denial_after_pending_preserves_cause_and_original_request_id(self):
        for code in (401, 403):
            with self.subTest(code=code):
                calls = []
                def request(op, body, identifier):
                    calls.append(op)
                    if op == "command":
                        return self.pending()
                    raise urllib.error.HTTPError("http://127.0.0.1", code, "must-not-print", {}, None)
                clock = Clock()
                result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
                self.assertEqual("NOT_AUTHORIZED", result["value"]["queryCause"])
                self.assertEqual("RECEIPT_QUERY_FAILED_NOT_AUTHORIZED", result["value"]["reason"])
                self.assertEqual(self.identifier, result["value"]["requestId"])
                self.assertFalse(result["value"]["retrySafe"])
                self.assertEqual(["command", "command-result"], calls)

    def test_query_transport_error_cannot_replace_the_original_id_with_lookup_id(self):
        calls = []
        def request(op, body, identifier):
            calls.append((op, identifier))
            if op == "command":
                return self.pending()
            raise TimeoutError("must-not-print")
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual(self.identifier, result["value"]["requestId"])
        self.assertNotEqual(self.identifier, calls[-1][1])
        self.assertEqual(self.target, result["value"]["target"])
        self.assertEqual("OUTCOME_UNKNOWN", result["value"]["queryCause"])
        self.assertFalse(result["value"]["retrySafe"])
        self.assertEqual(["command", "command-result"], [call[0] for call in calls])

    def test_successful_query_of_actual_command_denial_is_not_a_lookup_failure(self):
        calls = []
        def request(op, body, identifier):
            calls.append(op)
            return self.pending() if op == "command" else self.returned("DENIED")
        clock = Clock()
        result = control.execute(request, "command", {"target": self.target}, self.identifier, 1, .2, clock, clock.sleep)
        self.assertEqual("RETURNED", result["value"]["receiptState"])
        self.assertEqual("DENIED", result["value"]["commandStatus"])
        self.assertNotIn("queryCause", result["value"])
        self.assertEqual(["command", "command-result"], calls)


if __name__ == "__main__":
    unittest.main(verbosity=2)
