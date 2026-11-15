import tempfile
import unittest
import csv
from pathlib import Path

import seckill_jtl_summary


class SummaryTest(unittest.TestCase):
    def test_separates_http_transport_and_business_responses(self):
        xml = '''<testResults>
<httpSample lb="Execute Seckill" ts="1000" t="100" rc="200" s="false"><responseData>{"code":0,"data":{"status":"WAITING"}}</responseData><java.net.URL>http://localhost/a</java.net.URL></httpSample>
<httpSample lb="执行秒杀" ts="2000" t="300" rc="200" s="true"><responseData>{"code":60002,"data":null}</responseData><java.net.URL>http://localhost/b</java.net.URL></httpSample>
<httpSample lb="Execute Seckill" ts="3000" t="50" rc="Non HTTP response code" s="false"><java.net.URL>http://localhost/c</java.net.URL></httpSample>
</testResults>'''
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / 'input.jtl'
            path.write_text(xml, encoding='utf-8')
            output = Path(d) / 'results.jtl'
            result = seckill_jtl_summary.summarize(path, output)
            with output.open(newline='', encoding='utf-8') as stream:
                rows = list(csv.DictReader(stream))
            self.assertEqual([r['success'] for r in rows], ['true', 'false', 'false'])
        self.assertEqual(result['attempts'], 3)
        self.assertEqual(result['http_responses'], 2)
        self.assertEqual(result['transport_errors'], 1)
        self.assertEqual(result['business_codes'], {'0': 1, '60002': 1})
        self.assertEqual(result['waiting'], 1)
        self.assertEqual(result['p95_ms'], 300)
        self.assertAlmostEqual(result['arrival_per_second'], 1.5)
        self.assertAlmostEqual(result['completion_per_second'], 2 / 2.05)


if __name__ == '__main__':
    unittest.main()
