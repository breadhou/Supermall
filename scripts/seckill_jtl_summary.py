"""Summarize XML JTL responses without printing paths, tokens or raw bodies."""
import argparse
from collections import Counter
import csv
import json
import math
import xml.etree.ElementTree as ET


def summarize(path, oracle_output=None):
    codes, business, statuses, latencies = Counter(), Counter(), Counter(), []
    starts, ends = [], []
    transport = waiting = missing = 0
    oracle_rows = []
    for _, element in ET.iterparse(path, events=('end',)):
        if element.tag not in ('httpSample', 'sample'):
            continue
        if element.get('lb') in ('Execute Seckill', '执行秒杀'):
            accepted = False
            start, elapsed = int(element.get('ts')), int(element.get('t'))
            starts.append(start)
            ends.append(start + elapsed)
            latencies.append(elapsed)
            code = element.get('rc', '')
            if len(code) == 3 and code.isdigit():
                codes[code] += 1
                try:
                    body = json.loads(element.findtext('responseData', ''))
                    business[str(body['code'])] += 1
                    data = body.get('data')
                    status = data.get('status') if isinstance(data, dict) else None
                    if status is not None:
                        statuses[str(status)] += 1
                    accepted = code.startswith('2') and body['code'] == 0 and status == 'WAITING'
                    waiting += accepted
                except (ValueError, KeyError, TypeError):
                    missing += 1
            else:
                transport += 1
            if oracle_output is not None:
                url = element.findtext('java.net.URL')
                if not url:
                    raise ValueError('execute sample lacks URL')
                oracle_rows.append(dict(timeStamp=start, elapsed=elapsed, label='Execute Seckill',
                                        responseCode=code, success=str(accepted).lower(), URL=url))
        element.clear()
    if not starts:
        raise ValueError('no execute samples')
    if oracle_output is not None:
        with open(oracle_output, 'x', encoding='utf-8', newline='') as stream:
            writer = csv.DictWriter(stream, fieldnames=('timeStamp', 'elapsed', 'label', 'responseCode', 'success', 'URL'))
            writer.writeheader()
            writer.writerows(oracle_rows)
    latencies.sort()
    span = (max(starts) - min(starts)) / 1000
    completion_span = (max(ends) - min(starts)) / 1000
    percentile = lambda p: latencies[math.ceil(len(latencies) * p) - 1]
    return dict(attempts=len(starts), http_responses=sum(codes.values()), transport_errors=transport,
                http_codes=dict(codes), business_codes=dict(business), business_statuses=dict(statuses),
                missing_business_response=missing, waiting=waiting, first_start_ms=min(starts),
                last_start_ms=max(starts), last_completion_ms=max(ends),
                arrival_per_second=len(starts) / span if span else None,
                completion_per_second=sum(codes.values()) / completion_span if completion_span else None,
                average_ms=sum(latencies) / len(latencies), p95_ms=percentile(.95), p99_ms=percentile(.99))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jtl')
    parser.add_argument('--oracle-output', help='new results.jtl in the ignored run directory; contains paths')
    args = parser.parse_args()
    print(json.dumps(summarize(args.jtl, args.oracle_output), ensure_ascii=False, indent=2))
