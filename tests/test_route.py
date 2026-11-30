"""Exercise the packaged shell implementation with disposable interfaces and fake ip/iptables.
Run on a POSIX host: python3 tests/test_route.py
"""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
FAKE_NET = '''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
db = Path(os.environ["NETWORK_DB"])
state = json.loads(db.read_text())
args = [arg for arg in sys.argv[1:] if arg not in ("-4", "-w")]
if os.environ.get("FAIL_AT") == " ".join(args[:3]):
    sys.exit(1)
if args[:2] == ["addr", "show"]:
    print("inet 192.168.49.1/24")
elif args[:2] in (["route", "show"], ["rule", "show"]):
    for key in state:
        if key[0] == args[0]:
            if key[0] == "rule":
                print(key[2] + ":", *key[3:])
            else:
                print(*key[1:])
elif args[0] in ("route", "rule"):
    kind, cmd, *rest = args
    entry = [kind] + rest
    if cmd == "add" and entry not in state:
        state.append(entry)
    elif cmd == "del" and entry in state:
        state.remove(entry)
    else:
        sys.exit(1)
else:
    op = next(a for a in args if a in ("-C", "-I", "-D"))
    entry = ["fw"] + [a for a in args if a != op]
    if op == "-C":
        sys.exit(0 if entry in state else 1)
    if op == "-I":
        state.append(entry)
    else:
        state.remove(entry)
db.write_text(json.dumps(state))
'''

class RouteTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.db = self.base / "net.json"
        self.db.write_text("[]")
        self.state = self.base / "journal"
        self.conf = self.base / "conf"
        sysnet = self.base / "net"
        for i, name in enumerate(("all", "vdata0", "p2p-test")):
            net = sysnet / name
            net.mkdir(parents=True)
            (net / "ifindex").write_text(str(i + 1))
            conf = self.conf / name
            conf.mkdir(parents=True)
            (conf / "forwarding").write_text("0\n")
            (conf / "rp_filter").write_text("1\n")
        script = (ROOT / "native/p2p_route.sh").read_text()
        self.script = self.base / "route.sh"
        self.script.write_text(script.replace("/dev/.tabs9_vdata_route", str(self.state))
                               .replace("/proc/sys/net/ipv4/conf", str(self.conf))
                               .replace("/sys/class/net", str(sysnet)))
        for name in ("ip", "iptables"):
            file = self.base / name
            file.write_text(FAKE_NET)
            file.chmod(0o755)

    def route(self, action, *, fail_at=""):
        env = dict(os.environ, NETWORK_DB=str(self.db), FAIL_AT=fail_at,
                   PATH=str(self.base) + ":" + os.environ["PATH"])
        return subprocess.run(["sh", str(self.script), action, "192.168.49.2", "p2p-test"],
                              env=env, capture_output=True, text=True).returncode

    def test_supervisor_relaunches_with_bounded_backoff(self):
        fake_bin = self.base / "bin"
        fake_bin.mkdir(exist_ok=True)
        bridge = fake_bin / "tabs9_p2p_bridge"
        bridge.write_text('#!/bin/sh\necho run >> "$TRACE"\nexit 1\n')
        bridge.chmod(0o755)
        pause = fake_bin / "sleep"
        pause.write_text('#!/bin/sh\necho "$1" >> "$TRACE"\n'
                         '[ "$(wc -l < "$TRACE")" -lt 16 ] || touch "$STOP"\n')
        pause.chmod(0o755)
        trace = self.base / "trace"
        env = dict(os.environ, PATH=f"{fake_bin}:/usr/bin:/bin", TRACE=str(trace),
                   STOP=str(self.base / "disable"))
        subprocess.run(["sh", str(self.script), "supervise"], env=env, check=True, timeout=5)
        events = trace.read_text().splitlines()
        self.assertEqual(["run"] * 8, events[::2])
        self.assertEqual(["1", "2", "4", "8", "16", "32", "32", "32"], events[1::2])

    def test_rollback_and_existing_rules(self):
        existing = [["rule", "pref", "12500", "lookup", "77"],
                    ["fw", "FORWARD", "-i", "vdata0", "-o", "p2p-test", "-j", "ACCEPT"]]
        self.db.write_text(json.dumps(existing))
        self.assertNotEqual(self.route("apply", fail_at="route add default"), 0)
        self.assertFalse(self.state.exists())
        self.assertEqual(json.loads(self.db.read_text()), existing)
        self.assertEqual((self.conf / "p2p-test/rp_filter").read_text().strip(), "1")
        self.assertEqual(self.route("apply"), 0)
        self.assertTrue((self.state / "active").exists())
        (self.conf / "p2p-test/rp_filter").write_text("0\n")
        self.assertEqual(self.route("clear"), 0)
        self.assertEqual(self.route("clear"), 0)
        self.assertEqual(json.loads(self.db.read_text()), existing)
        self.assertEqual((self.conf / "p2p-test/rp_filter").read_text().strip(), "0")
        self.assertEqual((self.conf / "vdata0/forwarding").read_text().strip(), "0")

    def test_occupied_table_and_priority(self):
        for existing in ([["route", "default", "dev", "foreign"]],
                         [["rule", "pref", "12505", "lookup", "77"]]):
            self.db.write_text(json.dumps(existing))
            self.assertNotEqual(self.route("apply"), 0)
            self.assertEqual(json.loads(self.db.read_text()), existing)
            self.assertFalse(self.state.exists())

if __name__ == "__main__":
    unittest.main()
