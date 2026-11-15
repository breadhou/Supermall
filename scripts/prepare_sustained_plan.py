"""Create a JMeter plan and oracle plan for one isolated run."""
import argparse
import csv
import json
from pathlib import Path
import xml.etree.ElementTree as ET
from seckill_throughput import _directory, _fixture


def configure(tree, rate, duration=300):
    group = next(tree.iter('ThreadGroup'))
    for name, value in [('LoopController.loops', '-1'), ('ThreadGroup.num_threads', '200'),
                        ('ThreadGroup.ramp_time', '1'), ('ThreadGroup.duration', str(duration))]:
        group.find(".//stringProp[@name='%s']" % name).text = value
    timer = next(node for node in tree.iter() if node.tag.endswith('PreciseThroughputTimer'))
    timer.find("longProp[@name='duration']").text = str(duration)
    next(node for node in timer.findall('doubleProp') if node.findtext('name') == 'throughput').find('value').text = str(rate * 60)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run-directory', type=Path, required=True)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--rate', type=int, required=True)
    parser.add_argument('--duration', type=int, default=300, help='seconds; use 300 for stable-order stages')
    args = parser.parse_args()
    directory = _directory(args.run_directory)
    fixture = _fixture(directory)
    if args.rate <= 0 or args.duration <= 0:
        raise ValueError('rate and duration must be positive')
    with (directory / 'all-token-paths.csv').open(encoding='utf-8-sig', newline='') as stream:
        rows = sum(1 for _ in csv.DictReader(stream))
    target = args.rate * args.duration
    if rows < target * 1.05:
        raise ValueError('insufficient unique users')
    plan = {'schemaVersion': 2, 'itemId': fixture['itemId'], 'totalDurationSeconds': args.duration,
            'drainDurationSeconds': 15, 'usersRequired': rows, 'totalSamples': target,
            'baseUrl': args.base_url,
            'steps': [{'stage': 'step-1', 'startOffsetSeconds': 0, 'durationSeconds': args.duration}]}
    with (directory / 'plan.json').open('x', encoding='utf-8') as stream:
        json.dump(plan, stream)
    tree = ET.parse('jmeter/seckill-sustained-qps.jmx')
    configure(tree, args.rate, args.duration)
    tree.write(directory / 'sustained.jmx', encoding='utf-8', xml_declaration=True)


if __name__ == '__main__':
    main()
