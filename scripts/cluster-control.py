"""Authenticated deployment control. Remote commands are sent once; only receipts are polled."""
import argparse
import json
import os
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

READ_ONLY = {"directory", "cluster", "transfers", "transfer-status", "operation",
             "command-context", "command-result", "room-diagnostics"}
MAX_RESPONSE_BYTES = 1024 * 1024
COMMAND_ID = re.compile(r"cmd\.([0-9]{13})\.([a-fA-F0-9-]{36})\Z")


def redact(value):
    if isinstance(value, dict):
        return {k: "<redacted>" if k.lower() in ("token", "callbacktoken", "query", "authorization") else redact(v)
                for k, v in value.items()}
    if isinstance(value, list):
        return [redact(v) for v in value]
    return value


def configuration(args):
    if args.url:
        token = os.environ.get(args.token_env)
        if not token:
            raise ValueError("Control token environment variable is not set")
        result = {"url": args.url, "token": token}
    else:
        if args.home is None or args.service is None:
            raise ValueError("Use --url with an environment token, or --home and --service")
        result = json.loads((args.home / "control-private.json").read_text(encoding="utf-8"))[args.service]
    url = urllib.parse.urlsplit(result["url"])
    if (url.scheme not in ("http", "https") or not url.hostname or url.username or url.password or url.query or url.fragment
            or url.scheme == "http" and url.hostname not in ("localhost", "127.0.0.1", "::1")):
        raise ValueError("Remote control requires HTTPS; URL credentials and queries are not allowed")
    if len(result["token"]) < 24:
        raise ValueError("Invalid control credential configuration")
    return result


def make_request(config):
    def request(op, payload, identifier=None):
        body = dict(payload, op=op, version=1, requestId=identifier or str(uuid.uuid4()))
        body.pop("_principal", None)
        encoded = json.dumps(body, ensure_ascii=False).encode("utf-8")
        if len(encoded) > 65536:
            raise ValueError("Request body is too large")
        req = urllib.request.Request(config["url"].rstrip("/") + "/v1/rooms", encoded,
                                     {"Content-Type": "application/json; charset=utf-8",
                                      "Authorization": "Bearer " + config["token"]})
        # No redirect following: credentials may not be forwarded to a different origin.
        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None
        with urllib.request.build_opener(NoRedirect).open(req, timeout=5) as response:
            raw = response.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise ValueError("Control response is too large")
            reply = json.loads(raw.decode("utf-8"))
            if reply.get("version") != 1 or not isinstance(reply.get("status"), str):
                raise ValueError("Invalid control response")
            return reply
    return request


def parse_target(value):
    parts = value.split("/")
    if len(parts) != 3 or not all(parts):
        raise ValueError("--target requires cluster/server/instance")
    return dict(zip(("cluster", "server", "instance"), parts))


def command_id(now=None):
    return "cmd.%013d.%s" % (int((time.time() if now is None else now) * 1000), uuid.uuid4())


def unknown(identifier, target=None, reason="TRANSPORT_UNCERTAIN", last_receipt=None, query_cause=None):
    value = {"requestId": identifier, "receiptState": "UNKNOWN", "reason": reason,
             "businessCompletion": "NOT_OBSERVED", "retrySafe": False}
    if target is not None:
        value["target"] = target
    if last_receipt is not None:
        value["lastObservedReceiptState"] = last_receipt
    if query_cause is not None:
        value["queryCause"] = query_cause
    return {"version": 1, "status": "OUTCOME_UNKNOWN", "value": value}


def call_once(request, op, body, identifier):
    try:
        return request(op, body, identifier)
    except urllib.error.HTTPError as error:
        error.close()
        if error.code in (401, 403):
            return {"version": 1, "status": "NOT_AUTHORIZED"}
        return unknown(identifier, body.get("target"))
    except (OSError, ValueError, KeyError):
        return unknown(identifier, body.get("target"))


def execute(request, op, body, identifier, timeout=10, interval=.2, clock=time.monotonic, sleep=time.sleep):
    """The only mutation call is this first call; all subsequent calls are read-only."""
    deadline = clock() + timeout
    result = call_once(request, op, body, identifier)
    if op in READ_ONLY:
        return result
    query_op = "command-result" if op == "command" else "operation"
    query = {"operationId": identifier}
    if "target" in body:
        query["target"] = body["target"]
    def pending(reply):
        return (reply.get("status") == "OUTCOME_UNKNOWN" or
                op == "command" and reply.get("status") == "VALUE" and reply.get("value", {}).get("receiptState") == "PENDING")
    while pending(result) and clock() < deadline:
        sleep(min(interval, max(0, deadline - clock())))
        if clock() >= deadline:
            break
        found = call_once(request, query_op, query, str(uuid.uuid4()))
        # This is a receipt lookup, not another command submission. Its rejection (including
        # authentication or validation failure) cannot prove that the original command was rejected.
        if op == "command" and found.get("status") != "VALUE":
            cause = found.get("status")
            if not isinstance(cause, str) or re.fullmatch(r"[A-Z][A-Z0-9_]{0,63}", cause) is None:
                cause = "INVALID_RESPONSE"
            return unknown(identifier, body.get("target"), "RECEIPT_QUERY_FAILED_" + cause,
                           result.get("value", {}).get("receiptState"), query_cause=cause)
        result = found
    if pending(result):
        last = result.get("value", {}).get("receiptState")
        return unknown(identifier, body.get("target"), "CLIENT_WAIT_TIMEOUT", last)
    return result


def prepare(args, request):
    body = json.loads(args.body.read_text(encoding="utf-8")) if args.body else {}
    if not isinstance(body, dict):
        raise ValueError("Body must be a JSON object")
    if any(key in body for key in ("token", "authorization", "_principal")):
        raise ValueError("Credentials and principals are not body fields")
    for key in ("op", "version", "requestId"):
        body.pop(key, None)
    if args.transfer:
        body["transfer"] = args.transfer
    if args.operation_id:
        body["operationId"] = args.operation_id
    if args.target:
        if args.spec:
            raise ValueError("--target and --spec are mutually exclusive")
        body["target"] = parse_target(args.target)
    if args.op == "command":
        if args.command is not None:
            body["text"] = args.command
        text = body.get("text")
        if (not isinstance(text, str) or not text.strip() or len(text.encode("utf-8")) > 4096
                or len(text.encode("utf-16-le")) // 2 > 1024 or any(ord(c) < 32 and c != "\t" or 127 <= ord(c) <= 159 for c in text)):
            raise ValueError("Command must be one bounded console line (1024 UTF-16 units / 4096 UTF-8 bytes)")
        if args.spec:
            if "target" in body or "scope" in body:
                raise ValueError("Do not combine --spec with a pinned target/scope body")
            context = call_once(request, "command-context", {"spec": args.spec}, str(uuid.uuid4()))
            if context.get("status") != "VALUE":
                return None, context
            value = context["value"]
            # Resolve exactly once. Never re-resolve a changed spec after a stale/unknown receipt.
            body["target"] = value["target"]
            body["scope"] = value["scope"]
        if "target" not in body or "scope" not in body:
            raise ValueError("command requires --spec or a body with pinned target and scope")
        identifier = args.request_id or command_id()
        match = COMMAND_ID.fullmatch(identifier)
        if match is None:
            raise ValueError("Command request ID must be cmd.<13-digit-epoch-ms>.<UUID>")
        uuid.UUID(match.group(2))
    else:
        if args.spec:
            if args.op == "command-result":
                raise ValueError("command-result requires the original --target, never a new spec lookup")
            body["spec"] = args.spec
        if args.op == "command-result" and ("target" not in body or "operationId" not in body):
            raise ValueError("command-result requires --target and --operation-id")
        identifier = args.request_id or str(uuid.uuid4())
    return (body, identifier), None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", type=pathlib.Path)
    parser.add_argument("--service", help="Existing control-private.json service key")
    parser.add_argument("--url", help="Control base URL; token is read only from the environment")
    parser.add_argument("--token-env", default="TSERVER_CONTROL_TOKEN")
    parser.add_argument("--op", required=True)
    parser.add_argument("--spec")
    parser.add_argument("--target", help="Pinned cluster/server/instance")
    parser.add_argument("--command", help="One TServer console command, not an OS shell command")
    parser.add_argument("--request-id")
    parser.add_argument("--operation-id")
    parser.add_argument("--transfer")
    parser.add_argument("--body", type=pathlib.Path, help="Additional JSON fields; never credentials")
    parser.add_argument("--timeout", type=float, default=10)
    parser.add_argument("--poll-interval", type=float, default=.2)
    args = parser.parse_args(argv)
    try:
        if not 0 <= args.timeout <= 120 or not .05 <= args.poll_interval <= 5:
            raise ValueError("Timeout must be 0..120 seconds, poll interval .05..5 seconds")
        request = make_request(configuration(args))
        prepared, error = prepare(args, request)
        if error is not None:
            result = error
        else:
            body, identifier = prepared
            result = execute(request, args.op, body, identifier, args.timeout, args.poll_interval)
            if args.op == "command":
                result = dict(result, requestId=identifier, target=body["target"], scope=body["scope"])
        print(json.dumps(redact(result), ensure_ascii=False, indent=2))
        return 0
    except (OSError, ValueError, KeyError, TypeError):
        # Do not print exception text: a malformed configuration or URL can contain credentials.
        parser.exit(2, "Invalid configuration/input or unavailable control response; credentials were not printed.\n")


if __name__ == "__main__":
    raise SystemExit(main())
