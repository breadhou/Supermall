import unittest
import xml.etree.ElementTree as ET

import prepare_sustained_plan


class PlanTest(unittest.TestCase):
    def test_sets_timer_and_infinite_loop_for_five_minutes(self):
        tree = ET.parse('jmeter/seckill-sustained-qps.jmx')
        prepare_sustained_plan.configure(tree, 20)
        group = next(tree.iter('ThreadGroup'))
        self.assertEqual(group.find(".//stringProp[@name='LoopController.loops']").text, '-1')
        self.assertEqual(group.find(".//stringProp[@name='ThreadGroup.duration']").text, '300')
        timer = next(x for x in tree.iter() if x.tag.endswith('PreciseThroughputTimer'))
        self.assertEqual(next(x for x in timer.findall('doubleProp') if x.findtext('name') == 'throughput').findtext('value'), '1200')

    def test_short_sold_out_probe_uses_same_duration_for_group_and_timer(self):
        tree = ET.parse('jmeter/seckill-sustained-qps.jmx')
        prepare_sustained_plan.configure(tree, 150, 35)
        group = next(tree.iter('ThreadGroup'))
        timer = next(x for x in tree.iter() if x.tag.endswith('PreciseThroughputTimer'))
        self.assertEqual(group.find(".//stringProp[@name='ThreadGroup.duration']").text, '35')
        self.assertEqual(timer.find("longProp[@name='duration']").text, '35')


if __name__ == '__main__':
    unittest.main()
