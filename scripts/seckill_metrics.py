"""Sample commit counter and RabbitMQ queues until a stop file appears.

Keep the token CSV, output and stop file in the ignored run directory. Set
SPRING_RABBITMQ_USERNAME and SPRING_RABBITMQ_PASSWORD in the environment.
"""
import argparse
import base64
import csv
import json
import os
import time
import urllib.request
from pathlib import Path


def sample(metric_url, queue_url, dlq_url, token, username, password):
    result = dict(timestamp_ms=int(time.time() * 1000), committed='', ready='',
                  unacked='', dlq_ready='', dlq_unacked='', error='')
    basic = base64.b64encode((username + ':' + password).encode()).decode()
    def get(url, authorization):
        request = urllib.request.Request(url, headers={'Authorization': authorization})
        with urllib.request.urlopen(request, timeout=3) as response:
            return json.load(response)
    try:
        result['committed'] = get(metric_url, 'Bearer ' + token)['measurements'][0]['value']
        queue = get(queue_url, 'Basic ' + basic)
        result['ready'], result['unacked'] = queue['messages_ready'], queue['messages_unacknowledged']
        dlq = get(dlq_url, 'Basic ' + basic)
        result['dlq_ready'], result['dlq_unacked'] = dlq['messages_ready'], dlq['messages_unacknowledged']
    except Exception:
        result['error'] = 'READ_ERROR'
    return result


def sample_runtime(base_url, token):
    routes = {'consumer': 'mall.seckill.consumer.transaction',
              'transaction': 'mall.seckill.order.transaction?tag=outcome:created',
              'update': 'mall.seckill.stock.update',
              'post_update': 'mall.seckill.stock.post_update_to_commit',
              'update_to_before_commit': 'mall.seckill.stock.update_to_before_commit',
              'commit_callbacks': 'mall.seckill.stock.commit_callbacks',
              'lock_release': 'mall.seckill.lock.release',
              'delivery': 'mall.seckill.message.delivery.delay',
              'cpu': 'process.cpu.usage', 'heap': 'jvm.memory.used?tag=area:heap'}
    result = {}
    for name, route in routes.items():
        request = urllib.request.Request(base_url.rstrip('/') + '/actuator/metrics/' + route,
                                         headers={'Authorization': 'Bearer ' + token})
        try:
            with urllib.request.urlopen(request, timeout=1) as response:
                result[name] = {m['statistic']: m['value'] for m in json.load(response)['measurements']}
        except Exception:
            result[name] = None
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--rabbit-url', default='http://localhost:15672')
    parser.add_argument('--token-file', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--stop-file', required=True, type=Path)
    parser.add_argument('--interval', type=float, default=1)
    parser.add_argument('--consumer-url', help='consumer actuator base URL; defaults to base-url')
    parser.add_argument('--runtime-output', type=Path, help='write timer, CPU and heap samples every five iterations')
    args = parser.parse_args()
    if args.interval <= 0:
        parser.error('interval must be positive')
    with args.token_file.open(encoding='utf-8-sig', newline='') as stream:
        token = next(csv.DictReader(stream))['token']
    username = os.environ['SPRING_RABBITMQ_USERNAME']
    password = os.environ['SPRING_RABBITMQ_PASSWORD']
    metric = (args.consumer_url or args.base_url).rstrip('/') + '/actuator/metrics/mall.seckill.orders.committed'
    queue = args.rabbit_url.rstrip('/') + '/api/queues/%2F/mall.seckill.order'
    with args.output.open('x', encoding='utf-8', newline='') as stream:
        details = args.runtime_output.open('x', encoding='utf-8') if args.runtime_output else None
        writer = None
        iteration = 0
        while not args.stop_file.exists():
            started = time.monotonic()
            row = sample(metric, queue, queue + '.dlq', token, username, password)
            if writer is None:
                writer = csv.DictWriter(stream, fieldnames=row.keys())
                writer.writeheader()
            writer.writerow(row)
            stream.flush()
            if details and iteration % 5 == 0:
                runtime = sample_runtime(args.consumer_url or args.base_url, token)
                runtime['timestamp_ms'] = row['timestamp_ms']
                details.write(json.dumps(runtime) + '\n')
                details.flush()
            iteration += 1
            time.sleep(max(0, args.interval - (time.monotonic() - started)))
        if details:
            details.close()


if __name__ == '__main__':
    main()
