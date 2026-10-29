"""Query a test deployment without printing its control credentials."""
import argparse
import json
import pathlib
import time
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--home", type=pathlib.Path, required=True)
    parser.add_argument("--service", choices=["coordinator", "a", "b"], required=True)
    parser.add_argument("--op", required=True)
    parser.add_argument("--transfer")
    parser.add_argument("--body", type=pathlib.Path, help="Additional JSON request fields; never used for credentials")
    args = parser.parse_args()
    configuration = json.loads((args.home / "control-private.json").read_text(encoding="utf-8"))[args.service]
    body = json.loads(args.body.read_text(encoding="utf-8")) if args.body else {}
    if args.transfer:
        body["transfer"] = args.transfer
    request_id = str(uuid.uuid4())

    def request(op, payload, identifier=None):
        payload = dict(payload, op=op, version=1, requestId=identifier or str(uuid.uuid4()))
        req = urllib.request.Request(configuration["url"] + "/v1/rooms", json.dumps(payload).encode("utf-8"),
                                     {"Content-Type": "application/json", "Authorization": "Bearer " + configuration["token"]})
        with urllib.request.urlopen(req, timeout=5) as response:
            return json.load(response)

    result = request(args.op, body, request_id)
    deadline = time.monotonic() + 10
    while result["status"] == "OUTCOME_UNKNOWN" and time.monotonic() < deadline:
        time.sleep(.2)
        result = request("operation", {"operationId": request_id})
    # Explicit reserve responses can contain handoff credentials; redact these even in the diagnostic tool.
    def redact(value):
        if isinstance(value, dict):
            return {k: "<redacted>" if k in ("token", "callbackToken", "query") else redact(v) for k, v in value.items()}
        if isinstance(value, list):
            return [redact(v) for v in value]
        return value
    print(json.dumps(redact(result), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
