"""Print the centre "x y" of the first node in a uiautomator dump (read from stdin) that matches.

    find-node.py Otto              # a node whose text or content-desc is "Otto"
    find-node.py class:NAME        # a node whose class is NAME
"""

import re
import sys
import xml.etree.ElementTree as ET

want = sys.argv[1]
root = ET.fromstring(sys.stdin.read())
for node in root.iter("node"):
    if want.startswith("class:"):
        hit = node.get("class") == want[len("class:"):]
    else:
        hit = want in (node.get("text"), node.get("content-desc"))
    if hit:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "")))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        sys.exit(0)
sys.exit(f"no node matches {want!r}")
