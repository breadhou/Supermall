"""Task 4A contracts; real parsers/CLI with controlled OS/database boundaries."""
import base64
import contextlib
import csv
import importlib
import io
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
RUNS = ROOT / "jmeter/runs"
ENV = {"SPRING_DATASOURCE_URL": "jdbc:mysql://localhost:3306/mall",
       "SPRING_DATASOURCE_USERNAME": "fixture", "SPRING_DATASOURCE_PASSWORD": "MYSQL_SECRET_4A",
       "SPRING_DATA_REDIS_HOST": "localhost", "SPRING_DATA_REDIS_PORT": "6380",
       "SPRING_DATA_REDIS_PASSWORD": "REDIS_SECRET_4A"}
NATIVE_RUN = subprocess.run
IDS = {name: str(8100000000000000001 + i) for i, name in enumerate(
    ("merchantId", "categoryId", "productId", "skuId", "activityId", "itemId"))}
UID = "9100000000000000001"
OID = "8200000000000000001"


def jwt(uid=UID, exp=None):
    data = json.dumps({"sub": uid, "exp": exp if exp is not None else int(time.time()) + 10000})
    return "e30." + base64.urlsafe_b64encode(data.encode()).decode().rstrip("=") + ".signature"


class MysqlBoundary:
    """Native mysql response double; rejects accidental unscoped business SQL."""
    def __init__(self):
        self.calls = []
        self.engines = [[t, "InnoDB"] for t in (
            "merchant", "category", "product", "product_sku", "seckill_activity", "seckill_item",
            "seckill_order", "order", "order_item")]
        self.indexes = [["uk_user_seckill", "0", "1", "user_id", "NULL"],
                        ["uk_user_seckill", "0", "2", "seckill_item_id", "NULL"]]
        self.stock = [[IDS["itemId"], IDS["skuId"], IDS["activityId"], "1"]]
        self.seckill = [["8300000000000000001", UID, IDS["itemId"], OID]]
        self.orders = [[OID, UID, "PENDING"]]
        self.items = [["8400000000000000001", OID, IDS["skuId"], "2"]]
        self.conflict = False
        self.lock_samples = 0

    def __call__(self, argv, **kwargs):
        sql = kwargs["input"]
        self.calls.append((argv, kwargs))
        if "information_schema.tables" in sql:
            rows = self.engines
        elif "information_schema.statistics" in sql:
            rows = self.indexes
        elif "START TRANSACTION" in sql:
            if self.conflict:
                return subprocess.CompletedProcess(argv, 1, "", "duplicate MYSQL_SECRET_4A")
            rows = [["CREATED"]]
        elif "performance_schema.data_locks" in sql:
            if IDS["itemId"] not in sql or "PRIMARY" not in sql or "seckill_item" not in sql:
                raise AssertionError("lock query must target this item's primary record")
            rows = [["GRANTED", "2"], ["WAITING", "1"]]
        elif "performance_schema.global_status" in sql:
            self.lock_samples += 1
            rows = [["Innodb_row_lock_waits", str(100 + self.lock_samples * 3)],
                    ["Innodb_row_lock_time", str(5000 + self.lock_samples * 11)]]
        elif "FROM seckill_item" in sql:
            if IDS["itemId"] not in sql:
                raise AssertionError("stock must be item scoped")
            rows = self.stock
        elif "CAST(seckill_item_id AS CHAR)" in sql and "FROM seckill_order" in sql:
            if IDS["itemId"] not in sql:
                raise AssertionError("seckill rows must be item scoped")
            rows = self.seckill
        elif "FROM `order`" in sql:
            if "user_id IN (" not in sql and (IDS["itemId"] not in sql or IDS["skuId"] not in sql):
                raise AssertionError("orders must be scoped through item/owned SKU")
            rows = self.orders
        elif "FROM order_item" in sql:
            if IDS["itemId"] not in sql or IDS["skuId"] not in sql:
                raise AssertionError("details must include owned orphan SKU rows")
            rows = self.items
        else:
            raise AssertionError("unexpected SQL boundary")
        return subprocess.CompletedProcess(argv, 0, "\n".join("\t".join(r) for r in rows), "")


class RedisBoundary:
    """RESP socket peer: wire parsing remains production code's responsibility."""
    def __init__(self, values=None, ttls=None, pending=0, fail=None):
        self.values = values or {}
        self.ttls = ttls or {}
        self.pending = pending
        self.fail = fail
        self.commands = []
        self.errors = []
        self.threads = []

    def connect(self, *args, **kwargs):
        client, server = socket.socketpair()
        thread = threading.Thread(target=self.serve, args=(server,), daemon=True)
        self.threads.append(thread)
        thread.start()
        return client

    @staticmethod
    def bulk(value):
        if value is None:
            return b"$-1\r\n"
        raw = str(value).encode()
        return b"$" + str(len(raw)).encode() + b"\r\n" + raw + b"\r\n"

    def serve(self, connection):
        try:
            with connection, connection.makefile("rb") as stream:
                while line := stream.readline():
                    count = int(line[1:])
                    command = []
                    for _ in range(count):
                        size = int(stream.readline()[1:])
                        command.append(stream.read(size).decode())
                        if stream.read(2) != b"\r\n":
                            raise AssertionError("invalid RESP command framing")
                    self.commands.append(command)
                    verb = command[0]
                    if self.fail:
                        response = b"-ERR REDIS_SECRET_4A MYSQL_SECRET_4A\r\n"
                    elif verb in ("AUTH", "SELECT"):
                        if verb == "SELECT" and command != ["SELECT", "1"]:
                            raise AssertionError("only DB1 is permitted")
                        response = b"+OK\r\n"
                    elif verb == "GET":
                        response = self.bulk(self.values.get(command[1]))
                    elif verb == "MGET":
                        response = b"*" + str(len(command) - 1).encode() + b"\r\n"
                        response += b"".join(self.bulk(self.values.get(k)) for k in command[1:])
                    elif verb == "PTTL":
                        response = b":" + str(self.ttls.get(command[1], -2)).encode() + b"\r\n"
                    elif verb == "ZCARD":
                        response = b":" + str(self.pending).encode() + b"\r\n"
                    else:
                        raise AssertionError("forbidden Redis command")
                    connection.sendall(response)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:
            self.errors.append(exc)

    def finish(self):
        for thread in self.threads:
            thread.join(5)
        if self.errors:
            raise self.errors[0]


class ThroughputTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.target = importlib.import_module("seckill_throughput")

    def setUp(self):
        RUNS.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(prefix="task4a-test-", dir=RUNS)
        self.addCleanup(self.temp.cleanup)
        self.run = Path(self.temp.name)
        self.db = MysqlBoundary()
        self.prefix = "mall:seckill:{" + IDS["itemId"] + "}:"
        self.redis = RedisBoundary({self.prefix + "stock": "1", self.prefix + "result:" + UID: "1"})
        self.write_json("fixture.json", dict(schemaVersion=1, runId="test4a", **IDS,
                                            initialStock=3, createdIds=dict(IDS)))
        self.write_json("plan.json", {"schemaVersion": 2, "itemId": IDS["itemId"],
            "baseUrl": "http://localhost:8082", "totalDurationSeconds": 20,
            "drainDurationSeconds": 15, "totalSamples": 2, "usersRequired": 3,
            "steps": [{"stage": "step-01", "startOffsetSeconds": 0, "durationSeconds": 10},
                      {"stage": "step-02", "startOffsetSeconds": 10, "durationSeconds": 10}]})
        self.tokens([(jwt(), "p-one"), (jwt("9100000000000000002"), "p-two"),
                     (jwt("9100000000000000003"), "unused-buffer")])
        (self.run / "jmeter.log").write_text("INFO JMeter: Running test (1700000000000)\n", encoding="utf-8")
        self.jtl([(1700000001000, "p-one", "200", "true")])
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(patch.object(self.target.subprocess, "run", self.db))
        self.stack.enter_context(patch.object(self.target.socket, "create_connection", self.redis.connect))
        self.addCleanup(self.redis.finish)

    def write_json(self, name, value):
        (self.run / name).write_text(json.dumps(value), encoding="utf-8")

    def tokens(self, rows):
        with (self.run / "all-token-paths.csv").open("w", newline="", encoding="utf-8") as stream:
            writer = csv.writer(stream)
            writer.writerow(["token", "path"])
            writer.writerows(rows)

    def jtl(self, rows):
        with (self.run / "results.jtl").open("w", newline="", encoding="utf-8") as stream:
            writer = csv.writer(stream)
            writer.writerow(["timeStamp", "URL", "label", "responseCode", "success", "elapsed"])
            for stamp, path, code, success in rows:
                writer.writerow([stamp, "http://localhost:8082/api/seckill/" + IDS["itemId"] + "/" + path,
                                 "Execute Seckill", code, success, "12"])

    def verify(self):
        return self.target.verify_run(self.run, ENV)

    def test_quantity_two_decrements_stock_by_quantity_and_ignores_unused_buffers(self):
        report = self.verify()
        self.assertEqual(1, report["apiAttempted"])
        self.assertEqual(1, report["apiAccepted"])
        self.assertEqual(2, report["dbQuantity"])
        self.assertEqual(1, report["dbStock"])
        self.assertEqual(report["dbStock"], report["redisStock"])
        self.assertTrue(report["consistent"])
        requested = [key for command in self.redis.commands if command[0] in ("GET", "MGET") for key in command[1:]]
        self.assertNotIn(self.prefix + "result:9100000000000000003", requested)

    def test_out_of_order_jtl_uses_request_start_and_actual_path_owner(self):
        self.jtl([(1700000011000, "p-two", "503", "false"), (1700000001000, "p-one", "200", "true")])
        report = self.verify()
        self.assertTrue(report["consistent"])
        with (self.run / "final-outcomes-by-stage.csv").open(newline="", encoding="utf-8") as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(["step-01", "step-02"], [r["stage"] for r in rows])
        self.assertEqual(["1", "0"], [r["finalSuccess"] for r in rows])
        self.assertEqual("1", rows[1]["entryFailed"])
        self.assertEqual("0", rows[1]["finalCancelled"])
        self.assertEqual("1", rows[1]["finalEntryFailedOnly"])
        self.assertEqual(0, report["missing"])

    def test_tail_attempt_is_reconciled_outside_formal_stages_in_either_csv_order(self):
        tail_user = "9100000000000000002"
        tail_order = "8200000000000000002"
        self.db.seckill.append(["8300000000000000002", tail_user, IDS["itemId"], tail_order])
        self.db.orders.append([tail_order, tail_user, "PENDING"])
        self.db.items.append(["8400000000000000002", tail_order, IDS["skuId"], "1"])
        self.db.stock[0][3] = "0"
        self.redis.values.update({self.prefix + "stock": "0", self.prefix + "result:" + tail_user: "1"})
        formal = (1700000001000, "p-one", "200", "true")
        tail = (1700000021000, "p-two", "200", "true")
        for requests in ((tail, formal), (formal, tail)):
            with self.subTest(tail_first=requests[0] == tail):
                self.jtl(requests)
                report = self.verify()
                self.assertTrue(report["consistent"], report["errors"])
                self.assertEqual(2, report["apiAttempted"])
                self.assertEqual(2, report["apiAccepted"])
                self.assertEqual(2, report["dbOrders"])
                self.assertEqual(3, report["dbQuantity"])
                self.assertEqual(0, report["dbStock"])
                self.assertEqual(0, report["redisStock"])
                self.assertEqual(2, report["redisSuccess"])
                self.assertEqual(2, report["finalSuccess"])
                self.assertEqual(0, report["entryFailed"])
                with (self.run / "final-outcomes-by-stage.csv").open(newline="", encoding="utf-8") as stream:
                    rows = list(csv.DictReader(stream))
                self.assertEqual(["step-01", "step-02", "outside-window"], [r["stage"] for r in rows])
                self.assertEqual(["1", "0", "1"], [r["apiAttempted"] for r in rows])
                self.assertEqual(["1", "0", "1"], [r["apiAccepted"] for r in rows])
                self.assertEqual(["1", "0", "1"], [r["finalSuccess"] for r in rows])
                self.assertEqual(["0", "0", "0"], [r["entryFailed"] for r in rows])

    def test_failed_entry_with_committed_order_is_reconciled(self):
        self.jtl([(1700000001000, "p-one", "Non HTTP response code", "false")])
        report = self.verify()
        self.assertEqual(0, report["apiAccepted"])
        self.assertEqual(1, report["dbOrders"])
        self.assertEqual(2, report["dbQuantity"])
        self.assertTrue(report["consistent"])

    def test_failed_entry_with_committed_order_and_failed_result_is_rejected(self):
        self.jtl([(1700000001000, "p-one", "500", "false")])
        self.redis.values[self.prefix + "result:" + UID] = "-1"
        self.assertFalse(self.verify()["consistent"])

    def test_waiting_pending_or_missing_accepted_result_is_unfinished(self):
        for state in ("0", None):
            with self.subTest(state=state):
                self.redis.values[self.prefix + "result:" + UID] = state
                self.redis.pending = 1
                report = self.verify()
                self.assertFalse(report["consistent"])
                self.assertEqual(1, report["pending"])
                self.assertEqual(1, report["finalUnfinished"])

    def test_cancelled_accepted_request_is_terminal_with_restored_stock(self):
        self.db.seckill = self.db.orders = self.db.items = []
        self.db.stock[0][3] = "3"
        self.redis.values.update({self.prefix + "stock": "3", self.prefix + "result:" + UID: "-1"})
        report = self.verify()
        self.assertTrue(report["consistent"])
        self.assertEqual(1, report["finalCancelled"])

    def sql_database(self):
        """Execute the production selection over actual rows, not preselected responses."""
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript('''
            CREATE TABLE seckill_item(id TEXT, sku_id TEXT, activity_id TEXT, stock INTEGER);
            CREATE TABLE seckill_order(id TEXT, user_id TEXT, seckill_item_id TEXT, order_id TEXT);
            CREATE TABLE `order`(id TEXT, user_id TEXT, status TEXT);
            CREATE TABLE order_item(id TEXT, order_id TEXT, sku_id TEXT, quantity INTEGER);
        ''')
        for table, rows in (("seckill_item", self.db.stock), ("seckill_order", self.db.seckill),
                            ("`order`", self.db.orders), ("order_item", self.db.items)):
            db.executemany("INSERT INTO " + table + " VALUES (" + ",".join("?" for _ in rows[0]) + ")", rows)
        boundary = self.db
        def query(argv, **kwargs):
            sql = kwargs["input"]
            if "information_schema" in sql:
                return boundary(argv, **kwargs)
            rows = db.execute(sql).fetchall()
            return subprocess.CompletedProcess(argv, 0, "\n".join("\t".join(map(str, r)) for r in rows), "")
        self.stack.enter_context(patch.object(self.target.subprocess, "run", query))
        return db

    def test_sql_selection_detects_isolated_parent_for_failed_attempt(self):
        db = self.sql_database()
        db.execute("DELETE FROM seckill_order")
        db.execute("DELETE FROM order_item")
        db.execute("UPDATE seckill_item SET stock=3")
        self.jtl([(1700000001000, "p-one", "500", "false")])
        self.redis.values.update({self.prefix + "stock": "3", self.prefix + "result:" + UID: "-1"})
        report = self.verify()
        self.assertFalse(report["consistent"])
        self.assertEqual(1, report["dbOrders"])
        self.assertIn("FOREIGN_ORDER_ASSOCIATION", report["errors"])

    def test_sql_selection_detects_extra_parent_beside_success(self):
        db = self.sql_database()
        db.execute("INSERT INTO `order` VALUES (?, ?, 'PENDING')", ("8200000000000000002", UID))
        report = self.verify()
        self.assertFalse(report["consistent"])
        self.assertEqual(2, report["dbOrders"])

    def test_sql_selection_excludes_unused_buffer_and_unrelated_history(self):
        db = self.sql_database()
        db.executemany("INSERT INTO `order` VALUES (?, ?, 'PENDING')", [
            ("8200000000000000002", "9100000000000000003"),
            ("8200000000000000003", "9100000000000000099")])
        db.execute("INSERT INTO order_item VALUES ('8400000000000000099', '8200000000000000003', '999', 1)")
        db.execute("INSERT INTO seckill_order VALUES ('8300000000000000099', '9100000000000000099', '999', '8200000000000000003')")
        report = self.verify()
        self.assertTrue(report["consistent"], report["errors"])
        self.assertEqual(1, report["dbOrders"])

    def test_sql_selection_batches_attempted_users_without_duplicate_parents(self):
        db = self.sql_database()
        users = [str(int(UID) + i) for i in range(513)]
        db.execute("INSERT INTO `order` VALUES (?, ?, 'PENDING')", ("8200000000000000002", users[-1]))
        selections = []
        db.set_trace_callback(selections.append)
        _, _, orders, _ = self.target._database_state(self.target._Mysql(ENV), IDS, users)
        self.assertEqual([OID, "8200000000000000002"], sorted(row[0] for row in orders))
        batches = [sql.split("user_id IN (")[1].split(")")[0].split(",")
                   for sql in selections if "WHERE user_id IN (" in sql]
        self.assertEqual([512, 1], list(map(len, batches)))

    def test_duplicate_attempt_foreign_url_unmapped_path_are_rejected_with_evidence(self):
        variants = [ [(1700000001000, "p-one", "200", "true")] * 2,
                     [(1700000001000, "not-owned", "200", "true")]]
        for rows in variants:
            with self.subTest(rows=len(rows)):
                self.jtl(rows)
                report = self.verify()
                self.assertFalse(report["consistent"])
                self.assertTrue((self.run / "consistency.json").exists())
        self.jtl([(1700000001000, "p-one", "200", "true")])
        path = self.run / "results.jtl"
        path.write_text(path.read_text().replace("localhost:8082", "foreign:8082"), encoding="utf-8")
        self.assertFalse(self.verify()["consistent"])

    def test_orphan_duplicate_foreign_and_invalid_database_rows_fail(self):
        cases = [ ("items", [["8400000000000000001", "999", IDS["skuId"], "2"]]),
                  ("seckill", self.db.seckill * 2),
                  ("seckill", [["8300000000000000001", "999", IDS["itemId"], OID]]),
                  ("items", [["8400000000000000001", OID, IDS["skuId"], "NULL"]]),
                  ("stock", [[IDS["itemId"], IDS["skuId"], IDS["activityId"], "NULL"]]),
                  ("orders", [[OID, "999", "PENDING"]]) ]
        for field, rows in cases:
            with self.subTest(field=field, rows=rows):
                original = getattr(self.db, field)
                setattr(self.db, field, rows)
                self.assertFalse(self.verify()["consistent"])
                setattr(self.db, field, original)

    def test_redis_missing_invalid_stock_or_result_never_becomes_zero(self):
        for key, value in (("stock", None), ("stock", ""), ("stock", "NULL"),
                           ("result:" + UID, "2")):
            with self.subTest(key=key, value=value):
                old = self.redis.values[self.prefix + key]
                self.redis.values[self.prefix + key] = value
                self.assertFalse(self.verify()["consistent"])
                self.redis.values[self.prefix + key] = old

    def test_prepare_inserts_owned_chain_once_in_one_transaction(self):
        (self.run / "fixture.json").unlink()
        fixture = self.target.prepare_fixture(self.run, "fresh4a", 1000000, ENV)
        self.assertEqual(1, fixture["schemaVersion"])
        self.assertEqual(1000000, fixture["initialStock"])
        self.assertEqual(6, len(set(fixture["createdIds"].values())))
        self.assertTrue(all(isinstance(v, str) and v.isdecimal() for v in fixture["createdIds"].values()))
        sql = self.db.calls[-1][1]["input"]
        self.assertEqual(1, sql.count("START TRANSACTION"))
        self.assertEqual(1, sql.count("COMMIT"))
        self.assertEqual(6, sql.count("INSERT INTO"))
        self.assertNotIn("UPDATE", sql)
        for ident in fixture["createdIds"].values():
            self.assertIn(ident, sql)
        with self.assertRaises(self.target.ThroughputError):
            self.target.prepare_fixture(self.run, "fresh4a", 1000000, ENV)

    def test_prepare_conflict_does_not_emit_ledger_or_reset_existing_rows(self):
        (self.run / "fixture.json").unlink()
        self.db.conflict = True
        with self.assertRaises(self.target.ThroughputError) as caught:
            self.target.prepare_fixture(self.run, "conflict4a", 1000000, ENV)
        self.assertFalse((self.run / "fixture.json").exists())
        self.assertNotIn("SECRET", str(caught.exception))
        self.assertNotIn("UPDATE", self.db.calls[-1][1]["input"])

    def test_prepare_bucket_fixture_splits_odd_stock_in_the_same_transaction(self):
        (self.run / "fixture.json").unlink()
        fixture = self.target.prepare_fixture(self.run, "bucket4a", 7, ENV, stock_buckets=True)
        self.assertEqual(4, fixture["stockBuckets"])
        item = fixture["itemId"]
        sql = self.db.calls[-1][1]["input"]
        self.assertIn(f"VALUES ({item},0,2), ({item},1,2), ({item},2,2), ({item},3,1);", sql)
        self.assertLess(sql.index("INSERT INTO seckill_stock_bucket"), sql.index("COMMIT"))

    def test_non_innodb_or_incomplete_unique_index_refuses_prepare(self):
        (self.run / "fixture.json").unlink()
        for engines, indexes in (([[t, "MyISAM" if t == "order_item" else e] for t, e in self.db.engines], self.db.indexes),
                                 (self.db.engines, self.db.indexes[:1]),
                                 (self.db.engines, self.db.indexes + [["uk_user_seckill", "0", "3", "order_id", "NULL"]]),
                                 (self.db.engines, [["u", "0", "1", "user_id", "8"], ["u", "0", "2", "seckill_item_id", "NULL"]])):
            self.db.engines, self.db.indexes = engines, indexes
            before = len(self.db.calls)
            with self.assertRaises(self.target.ThroughputError):
                self.target.prepare_fixture(self.run, "schema4a", 3, ENV)
            self.assertFalse(any("INSERT" in call[1]["input"] for call in self.db.calls[before:]))

    def test_preflight_all_52800_paths_jwt_exp_and_actual_ttl(self):
        count = 52800
        self.tokens([(jwt(str(9100000000000000001 + i)), "path-" + str(i)) for i in range(count)])
        plan = json.loads((self.run / "plan.json").read_text())
        plan.update(usersRequired=count, totalDurationSeconds=300)
        plan["steps"] = [{"stage": "step-01", "startOffsetSeconds": 0, "durationSeconds": 300}]
        self.write_json("plan.json", plan)
        for i in range(count):
            key = self.prefix + "path:" + str(9100000000000000001 + i)
            self.redis.values[key] = "path-" + str(i)
            self.redis.ttls[key] = 900000
        report = self.target.preflight_paths(self.run, 555, ENV)
        self.assertTrue(report["ready"])
        self.assertEqual(52800, report["checkedRows"])
        self.assertEqual([], report["refreshRows"])
        self.assertEqual(52800, sum(c[0] == "PTTL" for c in self.redis.commands))
        self.assertTrue(any(UID in str(c) for c in self.redis.commands))

    def test_preflight_reports_exact_refresh_rows_for_expiry_mismatch_and_absence(self):
        self.tokens([(jwt(exp=int(time.time()) + 10), "p-one"),
                     (jwt("9100000000000000002"), "p-two"),
                     (jwt("9100000000000000003"), "unused-buffer")])
        self.redis.values[self.prefix + "path:" + UID] = "p-one"
        self.redis.ttls[self.prefix + "path:" + UID] = 900000
        self.redis.values[self.prefix + "path:9100000000000000002"] = "different"
        self.redis.ttls[self.prefix + "path:9100000000000000002"] = 900000
        report = self.target.preflight_paths(self.run, 275, ENV)
        self.assertFalse(report["ready"])
        self.assertEqual([1, 2, 3], report["refreshRows"])
        with self.assertRaises(self.target.ThroughputError):
            self.target.preflight_paths(self.run, 274, ENV)

    def test_preflight_short_or_nonexpiring_actual_path_needs_refresh(self):
        for uid, path in ((UID, "p-one"), ("9100000000000000002", "p-two"),
                          ("9100000000000000003", "unused-buffer")):
            self.redis.values[self.prefix + "path:" + uid] = path
            self.redis.ttls[self.prefix + "path:" + uid] = 900000
        for ttl in (274999, -1, -2):
            with self.subTest(ttl=ttl):
                self.redis.ttls[self.prefix + "path:9100000000000000002"] = ttl
                report = self.target.preflight_paths(self.run, 275, ENV)
                self.assertEqual([2], report["refreshRows"])
                self.assertFalse(report["ready"])

    def test_duplicate_subject_association_is_rejected_before_store_reads(self):
        self.tokens([(jwt(), "p-one"), (jwt(), "p-two"), (jwt("9100000000000000003"), "unused-buffer")])
        self.assertFalse(self.verify()["consistent"])
        self.assertEqual([], self.db.calls)
        self.assertEqual([], self.redis.commands)

    def test_cli_invalid_argument_does_not_echo_input_secrets(self):
        # Argument parsing precedes connections; exercise the executable entry
        # point in a real child process as well as main()'s exit contract.
        result = NATIVE_RUN([os.sys.executable, str(ROOT / "scripts/seckill_throughput.py"),
                             "preflight", "--run-directory", str(self.run),
                             "--required-remaining-seconds", "MYSQL_SECRET_4A"],
                            capture_output=True, text=True, env=dict(os.environ, **ENV), timeout=10)
        self.assertEqual(2, result.returncode)
        self.assertNotIn("SECRET", result.stdout + result.stderr)

    def test_locks_are_item_scoped_and_global_counts_are_window_deltas(self):
        stop = self.run / "stop"
        sleeps = []
        def sleep(seconds):
            sleeps.append(seconds)
            if len(sleeps) == 2:
                stop.touch()
        with patch.object(self.target.time, "sleep", sleep):
            self.target.sample_locks(self.run, ENV, stop, 0.01)
        with (self.run / "locks.csv").open(newline="", encoding="utf-8") as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(["2", "2"], [r["granted"] for r in rows])
        self.assertEqual(["1", "1"], [r["waiting"] for r in rows])
        self.assertEqual(["0", "3"], [r["globalLockWaitsDelta"] for r in rows])
        self.assertEqual(["0", "11"], [r["globalLockTimeMsDelta"] for r in rows])

    def test_cli_exit_codes_artifacts_and_boundary_errors_are_credential_free(self):
        for command in ("verify", "preflight"):
            output = io.StringIO()
            args = [command, "--run-directory", str(self.run)]
            if command == "preflight":
                args += ["--required-remaining-seconds", "275"]
            with patch.dict(os.environ, ENV, clear=True), contextlib.redirect_stdout(output):
                code = self.target.main(args)
            self.assertEqual(0 if command == "verify" else 2, code)
            self.assertNotIn("SECRET", output.getvalue())
        for failure in ("mysql", "redis"):
            output = io.StringIO()
            if failure == "mysql":
                boundary = patch.object(self.target.subprocess, "run", side_effect=OSError("MYSQL_SECRET_4A"))
            else:
                self.redis.fail = True
                boundary = contextlib.nullcontext()
            with boundary, patch.dict(os.environ, ENV, clear=True), contextlib.redirect_stdout(output):
                self.assertEqual(2, self.target.main(["verify", "--run-directory", str(self.run)]))
            self.assertNotIn("SECRET", output.getvalue())
            self.assertNotIn("SECRET", (self.run / "consistency.json").read_text())
        for argv, options in self.db.calls:
            self.assertNotIn("MYSQL_SECRET_4A", str(argv))
            self.assertEqual("MYSQL_SECRET_4A", options["env"]["MYSQL_PWD"])

    def test_invalid_run_location_and_numeric_identity_are_rejected(self):
        with self.assertRaises(self.target.ThroughputError):
            self.target.verify_run(ROOT / "scripts", ENV)
        value = json.loads((self.run / "fixture.json").read_text())
        value["itemId"] = int(IDS["itemId"])
        self.write_json("fixture.json", value)
        self.assertFalse(self.verify()["consistent"])


if __name__ == "__main__":
    unittest.main()
