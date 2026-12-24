#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
"""test_catalog.py: the catalog of the tests, made by lumen-os from its recorded releases.

    python3 tools/test_catalog.py LUMEN_OS OUT      LUMEN_OS = a checkout of lumen-os

A stable and a beta row per model for the version choice: made without the rules for a trial (a trial starts from the
newest beta), which every signed catalog follows. It has no report addresses: with them the tests would send their
reports to the real server and not to the local one.
"""
import importlib.util
import os
import sys


def main(argv):
    root, out = os.path.abspath(argv[1]), argv[2]
    spec = importlib.util.spec_from_file_location("installer_catalog", os.path.join(root, "tools/devices/installer_catalog.py"))
    ic = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(ic)
    ic.REPORTS_FILE = os.devnull + "/none"
    recorded = ic.Net(os.path.join(root, "tools/devices/test/catalog_fixture"))
    c = ic.for_file(ic.build(serial=100, net=recorded, trial_rules=False), 3)
    ic.strict(c, 3)
    with open(out, "wb") as f:
        f.write(ic.dump(c))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
