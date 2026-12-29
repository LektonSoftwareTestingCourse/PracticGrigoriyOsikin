"""Append aggregate JaCoCo branch counters from the four unit test modules."""
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

root, output, run = sys.argv[1:]
modules = ['authorization', 'switch', 'card-management', 'gateway']
row = [run]
for module in modules:
    xml = Path(root) / f'jacoco-report-{module}' / 'jacoco.xml'
    counter = ET.parse(xml).find("./counter[@type='BRANCH']")
    covered = int(counter.attrib['covered'])
    total = covered + int(counter.attrib['missed'])
    row.append(f'{covered}/{total} ({covered/total:.2%})')

path = Path(output)
with path.open('a', encoding='utf-8') as stream:
    if stream.tell() == 0:
        print('| Run |', ' | '.join(modules), '|', file=stream)
        print('|---|' + '---:|' * len(modules), file=stream)
    print('|', ' | '.join(row), '|', file=stream)
