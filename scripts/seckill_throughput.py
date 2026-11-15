"""Isolated seckill fixture, path gate and read-only throughput oracle.

Runtime credentials and individual request evidence belong only in ignored runs.
No HTTP calls: JMeter assertions supply entry acceptance, durable stores supply
the final outcome. All native-client errors are replaced with fixed categories.
"""
import argparse
import base64
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import re
import socket
import subprocess
import tempfile
import time
from typing import Mapping
from urllib.parse import parse_qsl, unquote, urlsplit


ROOT = Path(__file__).resolve().parents[1]
RUNS = ROOT / "jmeter/runs"
ID_NAMES = ("merchantId", "categoryId", "productId", "skuId", "activityId", "itemId")
TABLES = ("merchant", "category", "product", "product_sku", "seckill_activity",
          "seckill_item", "seckill_order", "order", "order_item")
RUNTIME_KEYS = {"PATH", "SystemRoot", "SYSTEMROOT", "WINDIR", "TEMP", "TMP"}
STAGE_FIELDS = ("stage", "apiAttempted", "apiAccepted", "entryFailed", "finalSuccess",
                "finalCancelled", "finalUnfinished", "finalEntryFailedOnly")


class ThroughputError(Exception):
    def __init__(self, category="INVALID_INPUT"):
        super().__init__(category)
        self.category = category


def _require(condition, category="INVALID_INPUT"):
    if not condition:
        raise ThroughputError(category)


def _id(value):
    _require(isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,18}", value)
             and int(value) <= 9223372036854775807)
    return value


def _integer(value, minimum=0):
    _require(type(value) is int or isinstance(value, str) and re.fullmatch(r"0|[1-9][0-9]*", value))
    result = int(value)
    _require(result >= minimum)
    return result


def _directory(path):
    target = Path(path).resolve()
    _require(target != RUNS.resolve() and target.is_relative_to(RUNS.resolve()))
    _require(target.is_dir())
    return target


def _read_json(path):
    try:
        result = json.loads(path.read_text(encoding="utf-8-sig"))
        _require(isinstance(result, dict))
        return result
    except Exception:
        raise ThroughputError("INVALID_INPUT") from None


def _write_json(path, result):
    path.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def _fixture(directory):
    result = _read_json(directory / "fixture.json")
    _require(type(result.get("schemaVersion")) is int and result["schemaVersion"] == 1)
    _require(isinstance(result.get("runId"), str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", result["runId"]))
    ids = {name: _id(result[name]) for name in ID_NAMES}
    _require(len(set(ids.values())) == len(ID_NAMES) and result.get("createdIds") == ids)
    _integer(result["initialStock"], 1)
    return result


def _plan(directory, fixture):
    result = _read_json(directory / "plan.json")
    _require(type(result.get("schemaVersion")) is int and result["schemaVersion"] == 2)
    _require(_id(result["itemId"]) == fixture["itemId"])
    duration = _integer(result["totalDurationSeconds"], 1)
    _require(_integer(result["drainDurationSeconds"]) == 15)
    _integer(result["usersRequired"], 1)
    _integer(result["totalSamples"], 1)
    base = urlsplit(result["baseUrl"])
    _require(base.scheme in ("http", "https") and base.hostname and not base.username
             and not base.password and not base.query and not base.fragment)
    _require(isinstance(result["steps"], list) and result["steps"])
    end = 0
    stages = set()
    for step in result["steps"]:
        _require(isinstance(step["stage"], str) and re.fullmatch(r"step-[0-9]+", step["stage"]))
        _require(step["stage"] not in stages and _integer(step["startOffsetSeconds"]) == end)
        stages.add(step["stage"])
        end += _integer(step["durationSeconds"], 1)
    _require(end == duration)
    return result


def _datasource(environment):
    # Only local connection defaults are inherited, never a password from YAML.
    text = (ROOT / "mall-server/src/main/resources/application.yml").read_text(encoding="utf-8-sig")
    block = re.search(r"(?m)^  datasource:\s*\n((?:    .*\n|\n)+)", text)
    _require(block is not None, "MYSQL_CONFIG")
    def setting(key):
        value = environment.get("SPRING_DATASOURCE_" + key.upper())
        if value is None:
            match = re.search(r"(?m)^    " + key + r": (.+)$", block.group(1))
            _require(match is not None, "MYSQL_CONFIG")
            value = match.group(1).strip()
        return value
    jdbc = setting("url")
    _require(isinstance(jdbc, str) and jdbc.startswith("jdbc:mysql://"), "MYSQL_CONFIG")
    parsed = urlsplit(jdbc.removeprefix("jdbc:"))
    _require(parsed.hostname and re.fullmatch(r"[A-Za-z0-9.-]+", parsed.hostname)
             and parsed.username is None and parsed.password is None and not parsed.fragment, "MYSQL_CONFIG")
    _require(not any(k.lower() in ("user", "username", "password", "password1", "password2", "password3")
                     for k, _ in parse_qsl(parsed.query, keep_blank_values=True)), "MYSQL_CONFIG")
    database = parsed.path.removeprefix("/")
    _require(re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,63}", database), "MYSQL_CONFIG")
    username = setting("username")
    _require(isinstance(username, str) and re.fullmatch(r"[A-Za-z0-9_.@%-]+", username), "MYSQL_CONFIG")
    password = environment.get("SPRING_DATASOURCE_PASSWORD")
    _require(isinstance(password, str) and password and not password.startswith("${") and "\x00" not in password,
             "MYSQL_CONFIG")
    port = parsed.port or 3306
    _require(1 <= port <= 65535, "MYSQL_CONFIG")
    return parsed.hostname, port, database, username, password


class _Mysql:
    def __init__(self, environment):
        try:
            host, port, database, username, password = _datasource(environment)
            executable = environment.get("MYSQL_EXE", r"D:\MySQL\MySQL Server 8.0\bin\mysql.exe")
            _require(executable and not any(c in executable for c in "\x00\r\n"), "MYSQL_CONFIG")
            self.argv = [executable, "--no-defaults", "--protocol=TCP", "--batch", "--raw",
                         "--skip-column-names", "--default-character-set=utf8mb4", "--connect-timeout=10",
                         "--host=" + host, "--port=" + str(port), "--user=" + username,
                         "--database=" + database]
            self.environment = {k: v for k, v in environment.items() if k in RUNTIME_KEYS}
            self.environment["MYSQL_PWD"] = password
        except Exception:
            raise ThroughputError("MYSQL_CONFIG") from None

    def query(self, sql, columns):
        try:
            with tempfile.TemporaryDirectory(prefix="throughput-mysql-") as directory:
                child = dict(self.environment, MYSQL_TEST_LOGIN_FILE=str(Path(directory) / "absent.cnf"))
                result = subprocess.run(self.argv, input=sql + "\n", shell=False, capture_output=True,
                                        text=True, encoding="utf-8", timeout=30, env=child)
            _require(result.returncode == 0 and isinstance(result.stdout, str), "MYSQL_ERROR")
            rows = [line.split("\t") for line in result.stdout.splitlines()]
            _require(all(len(row) == columns for row in rows), "MYSQL_DATA")
            return rows
        except Exception:
            raise ThroughputError("MYSQL_ERROR") from None

    def readiness(self):
        names = ",".join("'" + table + "'" for table in TABLES)
        rows = self.query("SELECT table_name, engine FROM information_schema.tables "
                          "WHERE table_schema=DATABASE() AND table_name IN (" + names + ");", 2)
        _require(len(rows) == len(TABLES) and {r[0] for r in rows} == set(TABLES)
                 and all(r[1].upper() == "INNODB" for r in rows), "MYSQL_ENGINE")
        indexes = self.query("SELECT index_name, non_unique, seq_in_index, column_name, sub_part "
                             "FROM information_schema.statistics WHERE table_schema=DATABASE() "
                             "AND table_name='seckill_order' ORDER BY index_name, seq_in_index;", 5)
        grouped = {}
        for name, unique, sequence, column, prefix in indexes:
            grouped.setdefault(name, []).append((unique, sequence, column, prefix))
        _require(any(rows == [("0", "1", "user_id", "NULL"), ("0", "2", "seckill_item_id", "NULL")]
                     for rows in grouped.values()), "MYSQL_UNIQUE_INDEX")


class _Redis:
    """Finite RESP2 client. No discovery or mutation beyond AUTH/SELECT 1."""
    ALLOWED = {"AUTH", "SELECT", "GET", "MGET", "PTTL", "ZCARD"}

    def __init__(self, environment):
        self.connection = None
        self.stream = None
        try:
            host = environment.get("SPRING_DATA_REDIS_HOST", "localhost")
            port = int(environment.get("SPRING_DATA_REDIS_PORT", "6379"))
            _require(isinstance(host, str) and host and 1 <= port <= 65535, "REDIS_CONFIG")
            self.connection = socket.create_connection((host, port), timeout=10)
            self.connection.settimeout(10)
            self.stream = self.connection.makefile("rb")
            password = environment.get("SPRING_DATA_REDIS_PASSWORD")
            if password:
                username = environment.get("SPRING_DATA_REDIS_USERNAME")
                auth = ("AUTH", username, password) if username else ("AUTH", password)
                _require(self.pipeline([auth]) == ["OK"], "REDIS_ERROR")
            _require(self.pipeline([("SELECT", "1")]) == ["OK"], "REDIS_ERROR")
        except Exception:
            self.close()
            raise ThroughputError("REDIS_ERROR") from None

    def __enter__(self):
        return self

    def __exit__(self, *unused):
        self.close()

    def close(self):
        if self.stream:
            self.stream.close()
        if self.connection:
            self.connection.close()

    def _read(self):
        line = self.stream.readline(1048576)
        _require(line.endswith(b"\r\n"), "REDIS_DATA")
        kind, payload = line[:1], line[1:-2]
        if kind == b"+":
            return payload.decode("utf-8")
        if kind == b":":
            return int(payload)
        if kind == b"$":
            size = int(payload)
            if size == -1:
                return None
            _require(0 <= size <= 1048576, "REDIS_DATA")
            data = self.stream.read(size + 2)
            _require(len(data) == size + 2 and data[-2:] == b"\r\n", "REDIS_DATA")
            return data[:-2].decode("utf-8")
        if kind == b"*":
            count = int(payload)
            _require(0 <= count <= 512, "REDIS_DATA")
            return [self._read() for _ in range(count)]
        raise ThroughputError("REDIS_ERROR")

    def pipeline(self, commands):
        try:
            _require(0 < len(commands) <= 512, "REDIS_COMMAND")
            data = bytearray()
            for command in commands:
                _require(command[0] in self.ALLOWED and (command[0] != "SELECT" or tuple(command) == ("SELECT", "1")),
                         "REDIS_COMMAND")
                data.extend(b"*" + str(len(command)).encode() + b"\r\n")
                for part in command:
                    raw = part.encode("utf-8")
                    data.extend(b"$" + str(len(raw)).encode() + b"\r\n" + raw + b"\r\n")
            self.connection.sendall(data)
            return [self._read() for _ in commands]
        except Exception:
            raise ThroughputError("REDIS_ERROR") from None


def prepare_fixture(run_directory: Path, run_id: str, initial_stock: int,
                    environment: Mapping[str, str], *, stock_buckets: bool = False) -> dict:
    directory = _directory(run_directory)
    _require(isinstance(run_id, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", run_id))
    _require(type(initial_stock) is int and 1 <= initial_stock <= 2147483647)
    _require(not (directory / "fixture.json").exists(), "FIXTURE_EXISTS")
    # A repeated run ID targets the same primary keys, so collisions fail rather
    # than silently manufacturing a second fixture for an existing run.
    base = 8000000000000000000 + (int(hashlib.sha256(run_id.encode()).hexdigest()[:15], 16) % 100000000000000000) * 8
    ids = {name: str(base + i) for i, name in enumerate(ID_NAMES)}
    result = dict(schemaVersion=1, runId=run_id, **ids, initialStock=initial_stock, createdIds=ids)
    client = _Mysql(environment)
    client.readiness()
    m, c, p, s, a, i = (ids[name] for name in ID_NAMES)
    name = "throughput-" + run_id
    bucket_insert = ""
    if stock_buckets:
        bucket_size, remainder = divmod(initial_stock, 4)
        buckets = ", ".join(f"({i},{bucket},{bucket_size + (bucket < remainder)})" for bucket in range(4))
        bucket_insert = f"INSERT INTO seckill_stock_bucket (item_id,bucket_no,stock) VALUES {buckets};"
        result["stockBuckets"] = 4
    # mysql batch mode stops at the first SQL error (no --force). Disconnecting
    # before COMMIT rolls back every insert on the verified InnoDB tables.
    sql = f"""START TRANSACTION;
INSERT INTO merchant (id,name,status) VALUES ({m},'{name}',1);
INSERT INTO category (id,name,parent_id,level,sort) VALUES ({c},'throughput',0,1,999);
INSERT INTO product (id,name,description,category_id,merchant_id,status)
VALUES ({p},'{name}','isolated throughput fixture',{c},{m},'ON_SHELF');
INSERT INTO product_sku (id,product_id,specs,price,stock,image)
VALUES ({s},{p},'{{"throughput":"isolated"}}',19.90,{initial_stock},NULL);
INSERT INTO seckill_activity (id,name,start_time,end_time,status)
VALUES ({a},'{name}',NOW()-INTERVAL 1 MINUTE,NOW()+INTERVAL 12 HOUR,'IN_PROGRESS');
INSERT INTO seckill_item (id,activity_id,sku_id,seckill_price,stock,limit_per_user)
VALUES ({i},{a},{s},9.90,{initial_stock},1);
{bucket_insert}
COMMIT;
SELECT 'CREATED';"""
    _require(client.query(sql, 1) == [["CREATED"]], "MYSQL_ERROR")
    _write_json(directory / "fixture.json", result)
    return result


def _jwt(token):
    try:
        _require(isinstance(token, str) and token.count(".") == 2)
        head, payload, signature = token.split(".")
        _require(head and payload and signature and re.fullmatch(r"[A-Za-z0-9_-]+", payload))
        data = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
        return _id(data["sub"]), _integer(data["exp"], 1)
    except Exception:
        raise ThroughputError("INVALID_TOKEN") from None


def _tokens(directory, plan, refresh=False):
    rows = []
    users, paths = set(), set()
    with (directory / "all-token-paths.csv").open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        _require(reader.fieldnames == ["token", "path"])
        for number, row in enumerate(reader, 1):
            _require(None not in row and row.get("path") and re.fullmatch(r"[A-Za-z0-9_-]+", row["path"]))
            _require(row["path"] not in paths, "DUPLICATE_ASSOCIATION")
            paths.add(row["path"])
            try:
                user, expiration = _jwt(row["token"])
            except ThroughputError:
                if not refresh:
                    raise
                user, expiration = None, 0
            if user is not None:
                _require(user not in users, "DUPLICATE_ASSOCIATION")
                users.add(user)
            rows.append(dict(row=number, userId=user, expiration=expiration, path=row["path"]))
    _require(len(rows) == _integer(plan["usersRequired"], 1))
    return rows


def preflight_paths(run_directory: Path, required_remaining_seconds: int,
                    environment: Mapping[str, str]) -> dict:
    directory = _directory(run_directory)
    fixture = _fixture(directory)
    plan = _plan(directory, fixture)
    required = _integer(required_remaining_seconds, 1)
    _require(required >= plan["totalDurationSeconds"] + 15 + 180 + 60)
    rows = _tokens(directory, plan, refresh=True)
    prefix = "mall:seckill:{" + fixture["itemId"] + "}:path:"
    refresh = {row["row"] for row in rows if row["userId"] is None}
    checked_at = time.monotonic()
    deadlines = []
    with _Redis(environment) as client:
        for start in range(0, len(rows), 256):
            batch = [r for r in rows[start:start + 256] if r["userId"] is not None]
            if not batch:
                continue
            commands = [command for r in batch for command in (("GET", prefix + r["userId"]),
                                                                ("PTTL", prefix + r["userId"]))]
            values = client.pipeline(commands)
            read_at = time.monotonic()
            for index, row in enumerate(batch):
                actual, ttl = values[index * 2:index * 2 + 2]
                _require(type(ttl) is int, "REDIS_DATA")
                if actual != row["path"] or ttl < 0:
                    refresh.add(row["row"])
                deadlines.append((row["row"], read_at + max(ttl, 0) / 1000))
    # Check against completion time; the first of 52,800 reads has aged while
    # subsequent batches were being inspected.
    now = time.time()
    mono = time.monotonic()
    refresh.update(row["row"] for row in rows if row["expiration"] - now < required)
    refresh.update(number for number, deadline in deadlines if deadline - mono < required)
    result = dict(schemaVersion=1, runId=fixture["runId"], itemId=fixture["itemId"],
                  ready=not refresh, requiredRemainingSeconds=required, checkedRows=len(rows),
                  refreshRows=sorted(refresh), elapsedSeconds=round(time.monotonic() - checked_at, 3))
    _write_json(directory / "preflight.json", result)
    return result


def sample_locks(run_directory: Path, environment: Mapping[str, str], stop_file: Path,
                 interval_seconds: float = 1.0) -> None:
    directory = _directory(run_directory)
    fixture = _fixture(directory)
    stop = Path(stop_file).resolve()
    _require(stop.is_relative_to(directory) and stop != directory)
    _require(isinstance(interval_seconds, (int, float)) and math.isfinite(interval_seconds) and interval_seconds > 0)
    item = fixture["itemId"]
    table = "seckill_item"
    lock_data = "LOCK_DATA='" + item + "'"
    if fixture.get("stockBuckets"):
        table = "seckill_stock_bucket"
        lock_data = "LOCK_DATA IN (" + ", ".join(f"'{item}, {bucket}'" for bucket in range(4)) + ")"
    client = _Mysql(environment)
    previous = None
    with (directory / "locks.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=("timestampMs", "itemId", "granted", "waiting",
                                                    "globalLockWaitsDelta", "globalLockTimeMsDelta"))
        writer.writeheader()
        while not stop.exists():
            locks = client.query("SELECT LOCK_STATUS, COUNT(*) FROM performance_schema.data_locks "
                                 "WHERE OBJECT_SCHEMA=DATABASE() AND OBJECT_NAME='" + table + "' "
                                 "AND INDEX_NAME='PRIMARY' AND LOCK_TYPE='RECORD' AND " + lock_data
                                 + " GROUP BY LOCK_STATUS;", 2)
            counts = {"GRANTED": 0, "WAITING": 0}
            for status, count in locks:
                _require(status in counts and counts[status] == 0, "MYSQL_DATA")
                counts[status] = _integer(count)
            rows = client.query("SELECT VARIABLE_NAME, VARIABLE_VALUE FROM performance_schema.global_status "
                                "WHERE VARIABLE_NAME IN ('Innodb_row_lock_waits','Innodb_row_lock_time');", 2)
            counters = {name.lower(): _integer(value) for name, value in rows}
            _require(len(rows) == 2 and set(counters) == {"innodb_row_lock_waits", "innodb_row_lock_time"}, "MYSQL_DATA")
            current = (counters["innodb_row_lock_waits"], counters["innodb_row_lock_time"])
            delta = (0, 0) if previous is None else tuple(a - b for a, b in zip(current, previous))
            _require(all(value >= 0 for value in delta), "MYSQL_COUNTER_RESET")
            writer.writerow(dict(timestampMs=int(time.time() * 1000), itemId=item, granted=counts["GRANTED"],
                                 waiting=counts["WAITING"], globalLockWaitsDelta=delta[0], globalLockTimeMsDelta=delta[1]))
            stream.flush()
            previous = current
            time.sleep(interval_seconds)


def _attempts(directory, plan, tokens):
    starts = re.findall(r"Running test \(([0-9]+)\)", (directory / "jmeter.log").read_text(encoding="utf-8-sig"))
    _require(len(starts) == 1, "INVALID_JMETER_START")
    origin = int(starts[0])
    mapping = {row["path"]: row["userId"] for row in tokens}
    base = urlsplit(plan["baseUrl"])
    route = base.path.rstrip("/") + "/api/seckill/" + plan["itemId"] + "/"
    attempts = {}
    with (directory / "results.jtl").open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        _require(reader.fieldnames and {"timeStamp", "URL", "label", "responseCode", "success", "elapsed"}.issubset(reader.fieldnames))
        for row in reader:
            _require(None not in row)
            if row["label"] != "Execute Seckill":
                continue
            url = urlsplit(row["URL"])
            _require(url.scheme == base.scheme and url.netloc == base.netloc and not url.query and not url.fragment
                     and url.path.startswith(route), "FOREIGN_ATTEMPT")
            path = unquote(url.path[len(route):])
            _require(path in mapping, "UNMAPPED_ATTEMPT")
            user = mapping[path]
            _require(user not in attempts, "DUPLICATE_ATTEMPT")
            elapsed = _integer(row["elapsed"])
            offset = (_integer(row["timeStamp"]) - origin) / 1000
            stage = next((s["stage"] for s in plan["steps"] if s["startOffsetSeconds"] <= offset
                          < s["startOffsetSeconds"] + s["durationSeconds"]), "outside-window")
            _require(elapsed >= 0, "INVALID_JTL")
            _require(row["success"] in ("true", "false"), "INVALID_JTL")
            accepted = row["success"] == "true" and re.fullmatch(r"2[0-9]{2}", row["responseCode"]) is not None
            attempts[user] = dict(stage=stage, accepted=accepted)
    _require(attempts, "NO_ATTEMPTS")
    return attempts


def _database_state(client, fixture, attempted_users):
    item, sku, activity = (fixture[k] for k in ("itemId", "skuId", "activityId"))
    stock = client.query("SELECT CAST(id AS CHAR), CAST(sku_id AS CHAR), CAST(activity_id AS CHAR), stock "
                         "FROM seckill_item WHERE id=" + item + ";", 4)
    _require(len(stock) == 1 and stock[0][:3] == [item, sku, activity], "MYSQL_ASSOCIATION")
    remaining = _integer(stock[0][3])
    if fixture.get("stockBuckets"):
        buckets = client.query(
            "SELECT bucket_no, stock FROM seckill_stock_bucket WHERE item_id=" + item + " ORDER BY bucket_no;", 2)
        _require([row[0] for row in buckets] == ["0", "1", "2", "3"], "MYSQL_STOCK_BUCKETS")
        remaining = sum(_integer(row[1]) for row in buckets)
    seckill = client.query("SELECT CAST(id AS CHAR), CAST(user_id AS CHAR), CAST(seckill_item_id AS CHAR), "
                           "CAST(order_id AS CHAR) FROM seckill_order WHERE seckill_item_id=" + item + ";", 4)
    owned = "SELECT order_id FROM seckill_order WHERE seckill_item_id=" + item
    own_details = "SELECT order_id FROM order_item WHERE sku_id=" + sku
    # Fresh attempted users also own parents whose child INSERTs never completed.
    # Reserve actors are deliberately excluded; retain item/SKU links independently.
    users = [_id(uid) for uid in attempted_users]
    orders = client.query("SELECT CAST(id AS CHAR), CAST(user_id AS CHAR), status FROM `order` WHERE id IN ("
                          + owned + ") OR id IN (" + own_details + ");", 3)
    orders_by_id = {row[0]: row for row in orders}
    for start in range(0, len(users), 512):
        rows = client.query("SELECT CAST(id AS CHAR), CAST(user_id AS CHAR), status FROM `order` WHERE user_id IN ("
                            + ",".join(users[start:start + 512]) + ");", 3)
        orders_by_id.update((row[0], row) for row in rows)
    orders = list(orders_by_id.values())
    items = client.query("SELECT CAST(id AS CHAR), CAST(order_id AS CHAR), CAST(sku_id AS CHAR), quantity "
                         "FROM order_item WHERE sku_id=" + sku + " OR order_id IN (" + owned + ");", 4)
    return remaining, seckill, orders, items


def verify_run(run_directory: Path, environment: Mapping[str, str]) -> dict:
    directory = _directory(run_directory)
    report = dict(schemaVersion=1, runId=None, itemId=None, apiAttempted=0, apiAccepted=0,
                  dbOrders=0, dbQuantity=0, dbStock=None, redisStock=None, redisSuccess=0, redisWaiting=0,
                  redisFailed=0, missing=0, duplicateOrders=0, orphanOrderItems=0, pending=None,
                  entryFailed=0, finalSuccess=0, finalCancelled=0, finalUnfinished=0, finalEntryFailedOnly=0,
                  consistent=False, errors=[])
    stages = []
    try:
        fixture = _fixture(directory)
        report.update(runId=fixture["runId"], itemId=fixture["itemId"])
        plan = _plan(directory, fixture)
        stages = [dict(stage=s["stage"], **{key: 0 for key in STAGE_FIELDS if key != "stage"}) for s in plan["steps"]]
        attempts = _attempts(directory, plan, _tokens(directory, plan))
        if any(attempt["stage"] == "outside-window" for attempt in attempts.values()):
            stages.append(dict(stage="outside-window", **{key: 0 for key in STAGE_FIELDS if key != "stage"}))
        stage_map = {s["stage"]: s for s in stages}
        report["apiAttempted"] = len(attempts)
        report["apiAccepted"] = sum(row["accepted"] for row in attempts.values())
        report["entryFailed"] = report["apiAttempted"] - report["apiAccepted"]
        for attempt in attempts.values():
            stage = stage_map[attempt["stage"]]
            stage["apiAttempted"] += 1
            stage["apiAccepted"] += int(attempt["accepted"])
            stage["entryFailed"] += int(not attempt["accepted"])
        client = _Mysql(environment)
        client.readiness()
        stock, seckill, orders, items = _database_state(client, fixture, attempts)
        report["dbStock"] = stock
        report["dbOrders"] = len(orders)
        by_user, by_order, seen_seckill = {}, {}, set()
        errors = report["errors"]
        for sid, uid, item, oid in seckill:
            for value in (sid, uid, item, oid):
                _id(value)
            if uid in by_user or oid in by_order or sid in seen_seckill:
                report["duplicateOrders"] += 1
            seen_seckill.add(sid)
            if item != fixture["itemId"] or uid not in attempts:
                errors.append("FOREIGN_ORDER_ASSOCIATION")
            by_user[uid], by_order[oid] = oid, uid
        existing_orders = {}
        for oid, uid, status in orders:
            _id(oid)
            _id(uid)
            _require(status in ("PENDING", "PAID", "SHIPPED", "DELIVERED", "RECEIVED", "REFUNDED", "CANCELLED"), "MYSQL_DATA")
            if oid in existing_orders:
                report["duplicateOrders"] += 1
            if by_order.get(oid) != uid or uid not in attempts:
                errors.append("FOREIGN_ORDER_ASSOCIATION")
            existing_orders[oid] = uid
        seen_details, detail_counts = set(), {}
        for iid, oid, sku, quantity in items:
            for value in (iid, oid, sku):
                _id(value)
            quantity = _integer(quantity, 1)
            report["dbQuantity"] += quantity
            if iid in seen_details or oid not in by_order or oid not in existing_orders or sku != fixture["skuId"]:
                report["orphanOrderItems"] += 1
            seen_details.add(iid)
            detail_counts[oid] = detail_counts.get(oid, 0) + 1
        for oid in by_order:
            if oid not in existing_orders or detail_counts.get(oid) != 1:
                report["missing"] += 1
        prefix = "mall:seckill:{" + fixture["itemId"] + "}:"
        results = {}
        users = list(attempts)
        with _Redis(environment) as redis:
            metadata = redis.pipeline([("GET", prefix + "stock"), ("ZCARD", prefix + "pending:index")])
            report["redisStock"] = _integer(metadata[0])
            _require(type(metadata[1]) is int, "REDIS_DATA")
            report["pending"] = _integer(metadata[1])
            for start in range(0, len(users), 512):
                batch = users[start:start + 512]
                values = redis.pipeline([tuple(["MGET"] + [prefix + "result:" + uid for uid in batch])])[0]
                _require(isinstance(values, list) and len(values) == len(batch), "REDIS_DATA")
                results.update(zip(batch, values))
        for uid, attempt in attempts.items():
            result = results[uid]
            _require(result in (None, "-1", "0", "1"), "REDIS_DATA")
            committed = uid in by_user and by_user[uid] in existing_orders and detail_counts.get(by_user[uid]) == 1
            if result == "1":
                report["redisSuccess"] += 1
            elif result == "0":
                report["redisWaiting"] += 1
            elif result == "-1":
                report["redisFailed"] += 1
            if result == "1" and committed:
                outcome = "finalSuccess"
            elif result == "-1" and not committed:
                outcome = "finalCancelled"
            elif result is None and not committed and not attempt["accepted"]:
                outcome = "finalEntryFailedOnly"
            else:
                outcome = "finalUnfinished"
                errors.append("RESULT_ORDER_MISMATCH" if committed or result == "1" else "UNFINISHED_REQUEST")
            if result is None and (committed or attempt["accepted"]):
                report["missing"] += 1
            report[outcome] += 1
            stage_map[attempt["stage"]][outcome] += 1
        if fixture["initialStock"] - report["dbQuantity"] != stock or stock != report["redisStock"]:
            errors.append("STOCK_MISMATCH")
        if report["pending"]:
            errors.append("PENDING_MESSAGES")
        if report["duplicateOrders"] or report["orphanOrderItems"] or report["missing"]:
            errors.append("ORDER_INTEGRITY")
        report["consistent"] = not errors and not report["finalUnfinished"]
    except ThroughputError as exc:
        report["errors"].append(exc.category)
    except Exception:
        report["errors"].append("INVALID_INPUT")
    report["errors"] = sorted(set(report["errors"]))
    _write_json(directory / "consistency.json", report)
    with (directory / "final-outcomes-by-stage.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=STAGE_FIELDS)
        writer.writeheader()
        writer.writerows(stages)
    return report


class _ArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        # argparse includes raw rejected values in its default error text.
        raise ThroughputError("INVALID_ARGUMENTS")


def main(argv=None):
    parser = _ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for command in ("prepare", "preflight", "locks", "verify"):
        subparser = commands.add_parser(command)
        subparser.add_argument("--run-directory", required=True, type=Path)
        if command == "prepare":
            subparser.add_argument("--run-id", required=True)
            subparser.add_argument("--initial-stock", type=int, default=1000000)
            subparser.add_argument("--stock-buckets", action="store_true")
        elif command == "preflight":
            subparser.add_argument("--required-remaining-seconds", type=int, required=True)
        elif command == "locks":
            subparser.add_argument("--stop-file", type=Path, required=True)
            subparser.add_argument("--interval-seconds", type=float, default=1.0)
    options = None
    try:
        options = parser.parse_args(argv)
        if options.command == "prepare":
            result = prepare_fixture(options.run_directory, options.run_id, options.initial_stock, os.environ,
                                     stock_buckets=options.stock_buckets)
        elif options.command == "preflight":
            result = preflight_paths(options.run_directory, options.required_remaining_seconds, os.environ)
        elif options.command == "locks":
            sample_locks(options.run_directory, os.environ, options.stop_file, options.interval_seconds)
            result = {"schemaVersion": 1, "stopped": True}
        else:
            result = verify_run(options.run_directory, os.environ)
        print(json.dumps(result, separators=(",", ":")))
        return 0 if result.get("consistent", result.get("ready", True)) else 2
    except Exception as exc:
        category = exc.category if isinstance(exc, ThroughputError) else "INVALID_INPUT"
        result = {"schemaVersion": 1, "errorCategory": category}
        try:
            if options is not None:
                _write_json(_directory(options.run_directory) / (options.command + "-error.json"), result)
        except Exception:
            pass
        print(json.dumps(result, separators=(",", ":")))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
