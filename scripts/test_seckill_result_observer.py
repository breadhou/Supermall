"""Behavior tests for the sampled observer; all traffic stays on a local fake API."""
import base64
import csv
import http.server
import io
import json
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from urllib.parse import quote


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "jmeter/observe-seckill-results.ps1"
PWSH = "pwsh"
FIELDS = ["sampleOrdinal", "path", "userId", "requestStartedAtMs", "jtlReadAtMs",
          "terminalObservedAtMs", "status", "visibleLatencyMs", "readDelayMs", "observationError"]
JTL_FIELDS = ["timeStamp", "elapsed", "label", "responseCode", "success", "URL", "note"]


def token(user):
    payload = base64.urlsafe_b64encode(json.dumps({"sub": str(user)}).encode()).decode().rstrip("=")
    return "eyJhbGciOiJIUzI1NiJ9." + payload + ".fixture-signature"


def csv_bytes(rows):
    text = io.StringIO(newline="")
    csv.writer(text).writerows(rows)
    return text.getvalue().encode("utf-8")


class FakeAPI(http.server.ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self):
        super().__init__(("127.0.0.1", 0), Handler)
        self.requests = []
        self.responses = {}
        self.counts = {}
        self.active = 0
        self.peak = 0
        self.delay = 0
        self.lock = threading.Lock()
        threading.Thread(target=self.serve_forever, daemon=True).start()


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_GET(self):
        api = self.server
        auth = self.headers.get("Authorization", "")
        with api.lock:
            api.requests.append((self.command, self.path, auth, time.time_ns() // 1_000_000,
                                 self.client_address[1]))
            api.active += 1
            api.peak = max(api.peak, api.active)
            count = api.counts.get(auth, 0)
            api.counts[auth] = count + 1
        try:
            time.sleep(api.delay)
            sequence = api.responses.get(auth, ["SUCCESS"])
            response = sequence[min(count, len(sequence) - 1)]
            status = 200
            if isinstance(response, tuple):
                status, body = response
            else:
                body = json.dumps({"code": 0, "message": "success",
                                   "data": {"status": response, "orderId": "123"},
                                   "timestamp": time.time_ns() // 1_000_000}).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            if status == 302:
                self.send_header("Location", "/api/seckill/42/should-never-fetch")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        finally:
            with api.lock:
                api.active -= 1

    def do_POST(self):
        self.server.requests.append((self.command, self.path, "", 0, self.client_address[1]))
        self.send_error(405)


class ObserverTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="observer-")
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.api = FakeAPI()
        self.addCleanup(self.api.server_close)
        self.addCleanup(self.api.shutdown)
        self.base = f"http://127.0.0.1:{self.api.server_port}"
        self.mapping = self.directory / "token paths.csv"
        self.jtl = self.directory / "append.jtl"
        self.output = self.directory / "observations.csv"
        self.stop = self.directory / "stop"
        self.process = None
        self.addCleanup(self.kill_process)

    def kill_process(self):
        if self.process and self.process.poll() is None:
            self.process.kill()
            self.process.communicate()

    def prepare(self, paths):
        self.mapping.write_bytes(csv_bytes([["token", "path"]] +
                                          [[token(i + 1), path] for i, path in enumerate(paths)]))

    def row(self, path, start=None, label="Execute Seckill", success="true", url=None):
        return [start if start is not None else time.time_ns() // 1_000_000, 10, label, 200,
                success, url or f"{self.base}/api/seckill/42/{quote(path, safe='')}", ""]

    def start(self, every=1, timeout=4, interval=40):
        self.process = subprocess.Popen(
            [PWSH, "-NoLogo", "-NoProfile", "-NonInteractive", "-File", str(SCRIPT),
             "-BaseUrl", self.base, "-ItemId", "42", "-TokenPathFile", str(self.mapping),
             "-JtlFile", str(self.jtl), "-OutputFile", str(self.output), "-StopFile", str(self.stop),
             *([] if every is None else ["-SampleEvery", str(every)]),
             "-PollIntervalMilliseconds", str(interval),
             "-ObservationTimeoutSeconds", str(timeout)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")

    def finish(self, expected=0):
        stdout, stderr = self.process.communicate(timeout=15)
        self.assertEqual(expected, self.process.returncode, stdout + stderr)
        # No sensitive fixture value is allowed in diagnostics or the output CSV.
        output = self.output.read_text(encoding="utf-8-sig") if self.output.exists() else ""
        for secret in [token(i) for i in range(1, 105)]:
            self.assertNotIn(secret, stdout + stderr + output)
        self.assertNotIn("fixture-signature", stdout + stderr + output)
        summary = json.loads(stdout.strip().splitlines()[-1])
        rows = list(csv.DictReader(io.StringIO(output)))
        if output:
            self.assertEqual(FIELDS, list(csv.DictReader(io.StringIO(output)).fieldnames))
        for method, path, auth, _, _ in self.api.requests:
            self.assertEqual(("GET", "/api/seckill/result/42"), (method, path))
            self.assertTrue(auth.startswith("Bearer "))
        return rows, summary

    def wait_requests(self, count):
        deadline = time.monotonic() + 8
        while len(self.api.requests) < count and time.monotonic() < deadline:
            if self.process.poll() is not None:
                break
            time.sleep(.02)
        self.assertGreaterEqual(len(self.api.requests), count)

    # Catches counting non-execute rows, serial polling, NOT_FOUND treated as terminal,
    # wrong token association, and latency measured from JTL read rather than request start.
    def test_sample_50_and_100_with_out_of_order_terminal_results(self):
        self.prepare([f"p{i}" for i in range(1, 101)])
        self.api.responses["Bearer " + token(50)] = ["WAITING", "NOT_FOUND", "SUCCESS"]
        self.api.responses["Bearer " + token(100)] = ["FAILED"]
        started = time.time_ns() // 1_000_000 - 100
        rows = [JTL_FIELDS]
        for i in range(1, 101):
            rows.extend([self.row("ignored", label='Other, "中文"\nlabel'), self.row(f"p{i}", started)])
        self.jtl.write_bytes(csv_bytes(rows))
        self.stop.touch()
        self.start(every=None)  # Verify the production default samples every 50 executions.
        result, summary = self.finish()
        self.assertEqual([100, 50], [int(row["sampleOrdinal"]) for row in result])
        self.assertEqual({"SUCCESS", "FAILED"}, {row["status"] for row in result})
        self.assertEqual({"50", "100"}, {row["userId"] for row in result})
        for row in result:
            self.assertEqual(started, int(row["requestStartedAtMs"]))
            self.assertEqual(int(row["jtlReadAtMs"]) - started, int(row["readDelayMs"]))
            self.assertEqual(int(row["terminalObservedAtMs"]) - started, int(row["visibleLatencyMs"]))
            matching = [r[3] for r in self.api.requests if r[2] == "Bearer " + token(int(row["userId"]))]
            self.assertGreaterEqual(int(row["terminalObservedAtMs"]), max(matching))
        self.assertEqual(4, summary["queryCount"])
        self.assertEqual(0, summary["queryErrors"])
        polling = [r[3] for r in self.api.requests if r[2] == "Bearer " + token(50)]
        self.assertTrue(all(b - a >= 40 for a, b in zip(polling, polling[1:])))
        self.assertGreaterEqual(summary["maxPollDelayMs"], 0)
        self.assertEqual(self.jtl.stat().st_size, summary["bytesRead"])

    # Catches lost decoder state, reparsing historical data, split quoted records,
    # and abandoning complete records once the producer's stop flag appears.
    def test_append_split_utf8_quoted_records_and_stop_tail(self):
        special = 'pa,th"中文\nnext'
        self.prepare([special, "second"])
        self.jtl.write_bytes(csv_bytes([JTL_FIELDS]))
        self.start(timeout=10)
        first = self.row(special)
        first[-1] = 'note, "中"\nline'
        encoded = csv_bytes([first])
        split = encoded.index("中".encode()) + 1
        with self.jtl.open("ab", buffering=0) as stream:
            stream.write(encoded[:split])
            time.sleep(1.2)
            self.assertEqual([], self.api.requests)
            stream.write(encoded[split:])
        self.wait_requests(1)
        with self.jtl.open("ab", buffering=0) as stream:
            stream.write(csv_bytes([self.row("ignored", label="other")] * 2000))
            stream.write(csv_bytes([self.row("second")]))
        self.stop.touch()
        result, summary = self.finish()
        self.assertEqual([special, "second"], [row["path"] for row in result])
        self.assertEqual(2, summary["sampleCount"])
        self.assertEqual(self.jtl.stat().st_size, summary["bytesRead"])
        self.assertGreater(summary["readPasses"], 2)

    # Catches deadline reset at read/poll time and an expired sample issuing a GET.
    def test_deadlines_are_per_request_and_waiting_expires(self):
        self.prepare(["expired", "waiting"])
        self.jtl.write_bytes(csv_bytes([JTL_FIELDS, self.row("expired", time.time_ns() // 1_000_000 - 5000)]))
        self.api.responses["Bearer " + token(2)] = ["WAITING"]
        self.start(timeout=1)
        ready_deadline = time.monotonic() + 8
        while not self.output.exists() and time.monotonic() < ready_deadline:
            time.sleep(.02)
        self.assertTrue(self.output.exists())
        now = time.time_ns() // 1_000_000
        with self.jtl.open("ab", buffering=0) as stream:
            stream.write(csv_bytes([self.row("waiting", now)]))
        self.stop.touch()
        result, summary = self.finish()
        self.assertEqual(["UNRESOLVED", "UNRESOLVED"], [r["status"] for r in result])
        self.assertEqual("observation_timeout", result[0]["observationError"])
        self.assertTrue(all(r[2] == "Bearer " + token(2) for r in self.api.requests))
        self.assertGreater(len(self.api.requests), 1)
        self.assertLessEqual(int(result[1]["terminalObservedAtMs"]) - now, 1300)
        self.assertEqual("", result[1]["visibleLatencyMs"])
        self.assertEqual(2, summary["unresolvedCount"])

    def test_entry_failure_is_not_queried(self):
        self.prepare(["failed"])
        self.jtl.write_bytes(csv_bytes([JTL_FIELDS, self.row("failed", success="false")]))
        self.stop.touch()
        self.start()
        result, summary = self.finish()
        self.assertEqual("ENTRY_FAILED", result[0]["status"])
        self.assertEqual([], self.api.requests)
        self.assertEqual(1, summary["entryFailedCount"])

    # Catches requests made from attacker-controlled JTL URLs or ambiguous mappings.
    def test_rejects_bad_association_without_queries(self):
        for case in ["wrong_item", "external", "unknown", "duplicate_mapping", "duplicate_execute"]:
            with self.subTest(case=case):
                self.prepare(["safe"])
                row = self.row("safe")
                if case == "wrong_item":
                    row[5] = self.base + "/api/seckill/43/safe"
                elif case == "external":
                    row[5] = "http://example.invalid/api/seckill/42/safe"
                elif case == "unknown":
                    row = self.row("unknown")
                elif case == "duplicate_mapping":
                    self.mapping.write_bytes(csv_bytes([["token", "path"], [token(1), "safe"], [token(2), "safe"]]))
                rows = [JTL_FIELDS, row]
                if case == "duplicate_execute":
                    rows.append(row)
                self.jtl.write_bytes(csv_bytes(rows))
                self.stop.touch()
                self.start()
                _, summary = self.finish(expected=2)
                self.assertGreater(summary["inputErrors"], 0)
                self.assertEqual([], self.api.requests)

    def test_incomplete_csv_or_utf8_at_stop_is_input_failure(self):
        self.prepare(["safe"])
        for tail in [b'123,10,"unfinished', b'123,10,Execute Seckill,200,true,', b'\xe4\xb8']:
            with self.subTest(tail=tail):
                self.jtl.write_bytes(csv_bytes([JTL_FIELDS]) + tail)
                self.stop.touch()
                self.start()
                _, summary = self.finish(expected=2)
                self.assertEqual(1, summary["inputErrors"])
                self.assertEqual([], self.api.requests)

    def test_collection_errors_are_unresolved_and_exit_two(self):
        self.prepare(["safe"])
        for response in [(401, b'{}'), (200, b'not-json'), (200, b'{"code":3,"data":{}}'),
                         (200, b'{"code":0,"data":{"status":"SURPRISE"}}'),
                         (302, b'{}')]:
            with self.subTest(response=response):
                self.api.responses["Bearer " + token(1)] = [response]
                self.api.counts.clear()
                self.jtl.write_bytes(csv_bytes([JTL_FIELDS, self.row("safe")]))
                self.stop.touch()
                self.start()
                result, summary = self.finish(expected=2)
                self.assertEqual("UNRESOLVED", result[0]["status"])
                self.assertTrue(result[0]["observationError"])
                self.assertEqual(1, summary["queryErrors"])

    # Catches accidental serial GETs, unbounded fan-out, and a new client per poll.
    def test_queries_are_bounded_async_and_connections_reused(self):
        self.prepare([f"p{i}" for i in range(24)])
        self.api.delay = .15
        for i in range(1, 25):
            self.api.responses["Bearer " + token(i)] = ["WAITING", "SUCCESS"]
        self.jtl.write_bytes(csv_bytes([JTL_FIELDS] + [self.row(f"p{i}") for i in range(24)]))
        self.stop.touch()
        self.start(timeout=10)
        result, summary = self.finish()
        self.assertEqual(24, len(result))
        self.assertTrue(all(row["status"] == "SUCCESS" for row in result))
        self.assertGreaterEqual(self.api.peak, 2)
        self.assertLessEqual(self.api.peak, 8)
        self.assertEqual(48, summary["queryCount"])
        self.assertLess(len({r[4] for r in self.api.requests}), 48)


if __name__ == "__main__":
    unittest.main()
