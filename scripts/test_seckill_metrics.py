import json
import unittest
from unittest.mock import patch
from io import BytesIO

import seckill_metrics


class MetricsTest(unittest.TestCase):
    def test_samples_commit_and_both_queues(self):
        responses = [{'measurements': [{'value': 42}]},
                     {'messages_ready': 3, 'messages_unacknowledged': 2},
                     {'messages_ready': 1, 'messages_unacknowledged': 0}]
        with patch('urllib.request.urlopen', side_effect=[BytesIO(json.dumps(r).encode()) for r in responses]):
            sample = seckill_metrics.sample('http://localhost/metric', 'http://localhost/queue',
                                            'http://localhost/dlq', 'token', 'user', 'password')
        self.assertEqual((42, 3, 2, 1, 0, ''), tuple(sample[k] for k in
                         ('committed', 'ready', 'unacked', 'dlq_ready', 'dlq_unacked', 'error')))

    def test_runtime_reports_missing_metric_without_hiding_other_values(self):
        body = BytesIO(json.dumps({'measurements': [{'statistic': 'COUNT', 'value': 5}]}).encode())
        with patch('urllib.request.urlopen', side_effect=[body, OSError('unavailable')] +
                   [BytesIO(json.dumps({'measurements': []}).encode()) for _ in range(4)]):
            result = seckill_metrics.sample_runtime('http://localhost', 'token')
        self.assertEqual(result['consumer'], {'COUNT': 5})
        self.assertIsNone(result['transaction'])


if __name__ == '__main__':
    unittest.main()
