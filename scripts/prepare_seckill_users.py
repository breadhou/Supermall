"""Create isolated benchmark users and obtain real dynamic paths.

Only use a new fixture and run directory. Requires the same datasource
environment as seckill_throughput.py and a running local application.
"""
import argparse
import base64
import concurrent.futures
import csv
import hashlib
import hmac
import http.client
import json
import os
from pathlib import Path
import re
import time
import threading
from urllib.parse import urlsplit

from seckill_throughput import _Mysql, _directory, _fixture


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run-directory', required=True, type=Path)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--count', required=True, type=int)
    options = parser.parse_args()
    directory = _directory(options.run_directory)
    fixture = _fixture(directory)
    if not 1 <= options.count <= 60000:
        raise ValueError('invalid count')
    target = urlsplit(options.base_url)
    if target.scheme != 'http' or not target.hostname:
        raise ValueError('base URL must be an HTTP application endpoint')
    output = directory / 'all-token-paths.csv'
    if output.exists():
        raise ValueError('output already exists')
    # Reserve a deterministic, disjoint ID block per run, with separate address IDs.
    digest = hashlib.sha256(fixture['runId'].encode()).hexdigest()
    base = 7000000000000000000 + (int(digest[:12], 16) % 1000000000000) * 200000
    client = _Mysql(os.environ)
    client.readiness()
    for offset in range(0, options.count, 500):
        end = min(offset + 500, options.count)
        users = ','.join(f"({base+i},'b{digest[:16]}_{i}','DISABLED',NULL,1)" for i in range(offset, end))
        addresses = ','.join(f"({base+100000+i},{base+i},'Load Test','13900000000','Test','Test','Test','Test',1)" for i in range(offset, end))
        client.query('START TRANSACTION; INSERT INTO user (id,username,password,phone,status) VALUES '+users+'; INSERT INTO address (id,user_id,receiver,phone,province,city,district,detail,is_default) VALUES '+addresses+"; COMMIT; SELECT 'OK';", 1)
        print('users prepared:', end, flush=True)
    java = Path('mall-security/src/main/java/com/mall/security/utils/JwtUtil.java').read_text(encoding='utf-8')
    secret = re.search(r'private static final String SECRET = "([^"]+)"', java).group(1).encode()
    route = target.path.rstrip('/') + '/api/seckill/' + fixture['itemId'] + '/path'
    worker = threading.local()
    connections = []

    def initialize_worker():
        worker.connection = http.client.HTTPConnection(target.hostname, target.port, timeout=30)
        connections.append(worker.connection)

    def b64(value):
        return base64.urlsafe_b64encode(value).rstrip(b'=').decode()
    def path(index):
        now = int(time.time())
        head = b64(json.dumps({'alg': 'HS256'}, separators=(',', ':')).encode())
        payload = b64(json.dumps({'sub': str(base+index), 'iat': now, 'exp': now+7200}, separators=(',', ':')).encode())
        signed = (head+'.'+payload).encode()
        token = signed.decode()+'.'+b64(hmac.new(secret, signed, hashlib.sha256).digest())
        worker.connection.request('POST', route, body=b'', headers={'Authorization': 'Bearer '+token})
        response = worker.connection.getresponse()
        result = json.loads(response.read())
        if result.get('code') != 0 or not isinstance(result.get('data'), str):
            raise ValueError('path creation failed')
        return token, result['data']
    try:
        with output.open('x', encoding='utf-8', newline='') as stream:
            writer = csv.writer(stream)
            writer.writerow(['token', 'path'])
            with concurrent.futures.ThreadPoolExecutor(max_workers=32, initializer=initialize_worker) as pool:
                for n, row in enumerate(pool.map(path, range(options.count)), 1):
                    writer.writerow(row)
                    if n % 1000 == 0:
                        print('paths prepared:', n, flush=True)
    finally:
        for connection in connections:
            connection.close()


if __name__ == '__main__':
    main()
