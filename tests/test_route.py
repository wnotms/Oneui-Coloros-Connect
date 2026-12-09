"""Exercise the packaged shell implementation with disposable interfaces and fake ip/iptables.
Run on a POSIX host: python3 tests/test_route.py
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

# Fast C implementation of the fake ip/iptables/ip6tables CLI (compiled once per test suite;
# ~100x faster than spawning a Python interpreter on every shell command).
FAKE_NET_C = r'''
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MAX_ROWS 256
#define MAX_COLS 32
#define MAX_TOK 128

static char g_rows[MAX_ROWS][MAX_COLS][MAX_TOK];
static int g_cols[MAX_ROWS];
static int g_nrows = 0;

static void load_db(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) return;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    char *buf = (char *)malloc((size_t)sz + 1);
    if (!buf) { fclose(f); return; }
    size_t n = fread(buf, 1, (size_t)sz, f);
    buf[n] = '\0';
    fclose(f);

    const char *p = buf;
    int depth = 0;
    while (*p) {
        if (*p == '[') {
            depth++;
            if (depth == 2 && g_nrows < MAX_ROWS) g_cols[g_nrows] = 0;
            p++;
        } else if (*p == ']') {
            if (depth == 2 && g_nrows < MAX_ROWS) g_nrows++;
            depth--;
            p++;
        } else if (*p == '"' && depth == 2 && g_nrows < MAX_ROWS && g_cols[g_nrows] < MAX_COLS) {
            p++;
            int k = 0;
            char *dst = g_rows[g_nrows][g_cols[g_nrows]];
            while (*p && *p != '"') {
                if (*p == '\\' && p[1]) p++;
                if (k < MAX_TOK - 1) dst[k++] = *p;
                p++;
            }
            dst[k] = '\0';
            if (*p == '"') p++;
            g_cols[g_nrows]++;
        } else {
            p++;
        }
    }
    free(buf);
}

static void save_db(const char *path) {
    FILE *f = fopen(path, "wb");
    if (!f) exit(1);
    fputc('[', f);
    for (int i = 0; i < g_nrows; i++) {
        if (i) fputc(',', f);
        fputc('[', f);
        for (int j = 0; j < g_cols[i]; j++) {
            if (j) fputc(',', f);
            fputc('"', f);
            for (const char *s = g_rows[i][j]; *s; s++) {
                if (*s == '"' || *s == '\\') fputc('\\', f);
                fputc(*s, f);
            }
            fputc('"', f);
        }
        fputc(']', f);
    }
    fputc(']', f);
    fclose(f);
}

static int find_row(char cols[][MAX_TOK], int ncols) {
    for (int i = 0; i < g_nrows; i++) {
        if (g_cols[i] != ncols) continue;
        int eq = 1;
        for (int j = 0; j < ncols; j++) {
            if (strcmp(g_rows[i][j], cols[j]) != 0) { eq = 0; break; }
        }
        if (eq) return i;
    }
    return -1;
}

static int match_fail_at(const char *prefix) {
    const char *env = getenv("FAIL_AT");
    if (!env || !env[0]) return 0;
    const char *p = env;
    size_t plen = strlen(prefix);
    while (*p) {
        const char *semi = strchr(p, ';');
        size_t len = semi ? (size_t)(semi - p) : strlen(p);
        if (len == plen && memcmp(p, prefix, plen) == 0) return 1;
        if (!semi) break;
        p = semi + 1;
    }
    return 0;
}

int main(int argc, char **argv) {
    const char *db = getenv("NETWORK_DB");
    if (!db) return 1;
    load_db(db);

    const char *prog = strrchr(argv[0], '/');
    prog = prog ? prog + 1 : argv[0];
    int is_v6 = (strcmp(prog, "ip6tables") == 0);
    const char *args[MAX_COLS];
    int nargs = 0;
    for (int i = 1; i < argc && nargs < MAX_COLS; i++) {
        if (strcmp(argv[i], "-6") == 0) { is_v6 = 1; continue; }
        if (strcmp(argv[i], "-4") == 0 || strcmp(argv[i], "-w") == 0) continue;
        args[nargs++] = argv[i];
    }
    const char *family = is_v6 ? "v6" : "v4";

    char prefix[384] = "";
    for (int i = 0; i < nargs && i < 3; i++) {
        if (i) strcat(prefix, " ");
        strncat(prefix, args[i], sizeof(prefix) - strlen(prefix) - 2);
    }
    if (match_fail_at(prefix)) {
        const char *fc = getenv("FAIL_CODE");
        return fc && fc[0] ? atoi(fc) : 1;
    }

    const char *mt = getenv("MISSING_TABLE");
    if (nargs == 4 && strcmp(args[0], "route") == 0 && strcmp(args[1], "show") == 0
            && strcmp(args[2], "table") == 0 && strcmp(args[3], "250") == 0
            && mt && strcmp(mt, "1") == 0) {
        fprintf(stderr, "Error: FIB table does not exist.\n");
        return 2;
    }

    if (nargs >= 2 && strcmp(args[0], "addr") == 0 && strcmp(args[1], "show") == 0) {
        if (is_v6) {
            const char *custom = getenv("V6_ADDR_LINES");
            if (custom && custom[0]) {
                fputs(custom, stdout);
                if (custom[strlen(custom) - 1] != '\n') fputc('\n', stdout);
                return 0;
            }
            const char *ev = getenv("ENABLE_V6");
            if (!ev) ev = "0";
            if (strcmp(ev, "1") == 0) {
                puts("inet6 2409:8a00::1234/64 scope global");
            } else if (strcmp(ev, "ula") == 0) {
                puts("inet6 fd33:3fb0:7a3::8d/64 scope global");
            } else if (strcmp(ev, "pending") == 0 || strcmp(ev, "mixed") == 0) {
                puts("inet6 2409:8a00::1/64 scope global tentative");
                puts("inet6 2409:8a00::1/64 scope global dadfailed");
                puts("inet6 2409:8a00::1/64 scope global deprecated");
                if (strcmp(ev, "mixed") == 0) {
                    puts("inet6 2409:8a00::2/64 scope global dynamic");
                }
            }
        } else {
            puts("inet 192.168.49.1/24");
        }
        return 0;
    }

    if (nargs >= 2 && (strcmp(args[0], "route") == 0 || strcmp(args[0], "rule") == 0)
            && strcmp(args[1], "show") == 0) {
        for (int i = 0; i < g_nrows; i++) {
            if (g_cols[i] >= 2 && strcmp(g_rows[i][0], family) == 0 && strcmp(g_rows[i][1], args[0]) == 0) {
                if (strcmp(args[0], "rule") == 0 && g_cols[i] >= 4) {
                    printf("%s:", g_rows[i][3]);
                    for (int j = 4; j < g_cols[i]; j++) printf(" %s", g_rows[i][j]);
                    putchar('\n');
                } else {
                    for (int j = 2; j < g_cols[i]; j++) {
                        if (j > 2) putchar(' ');
                        fputs(g_rows[i][j], stdout);
                    }
                    putchar('\n');
                }
            }
        }
        return 0;
    }

    if (nargs >= 2 && (strcmp(args[0], "route") == 0 || strcmp(args[0], "rule") == 0)) {
        char entry[MAX_COLS][MAX_TOK];
        int nc = 0;
        strncpy(entry[nc++], family, MAX_TOK - 1);
        strncpy(entry[nc++], args[0], MAX_TOK - 1);
        for (int i = 2; i < nargs && nc < MAX_COLS; i++) {
            strncpy(entry[nc], args[i], MAX_TOK - 1);
            entry[nc][MAX_TOK - 1] = '\0';
            nc++;
        }
        int idx = find_row(entry, nc);
        if (strcmp(args[1], "add") == 0 && idx < 0 && g_nrows < MAX_ROWS) {
            memcpy(g_rows[g_nrows], entry, sizeof(entry));
            g_cols[g_nrows++] = nc;
        } else if (strcmp(args[1], "del") == 0 && idx >= 0) {
            for (int k = idx; k + 1 < g_nrows; k++) {
                memcpy(g_rows[k], g_rows[k + 1], sizeof(g_rows[k]));
                g_cols[k] = g_cols[k + 1];
            }
            g_nrows--;
        } else {
            return 1;
        }
        save_db(db);
        return 0;
    }

    const char *op = NULL;
    char entry[MAX_COLS][MAX_TOK];
    int nc = 0;
    strncpy(entry[nc++], family, MAX_TOK - 1);
    strncpy(entry[nc++], "fw", MAX_TOK - 1);
    for (int i = 0; i < nargs && nc < MAX_COLS; i++) {
        if (!op && (strcmp(args[i], "-C") == 0 || strcmp(args[i], "-I") == 0 || strcmp(args[i], "-D") == 0)) {
            op = args[i];
            continue;
        }
        strncpy(entry[nc], args[i], MAX_TOK - 1);
        entry[nc][MAX_TOK - 1] = '\0';
        nc++;
    }
    if (!op) return 1;
    int idx = find_row(entry, nc);
    if (strcmp(op, "-C") == 0) return idx >= 0 ? 0 : 1;
    if (strcmp(op, "-I") == 0) {
        if (g_nrows < MAX_ROWS) {
            memcpy(g_rows[g_nrows], entry, sizeof(entry));
            g_cols[g_nrows++] = nc;
        }
    } else if (strcmp(op, "-D") == 0) {
        if (idx < 0) return 1;
        for (int k = idx; k + 1 < g_nrows; k++) {
            memcpy(g_rows[k], g_rows[k + 1], sizeof(g_rows[k]));
            g_cols[k] = g_cols[k + 1];
        }
        g_nrows--;
    }
    save_db(db);
    return 0;
}
'''

FAKE_NET_PY = '''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
db = Path(os.environ["NETWORK_DB"])
state = json.loads(db.read_text())
family = "v6" if ("-6" in sys.argv[1:] or Path(sys.argv[0]).name == "ip6tables") else "v4"
args = [arg for arg in sys.argv[1:] if arg not in ("-4", "-6", "-w")]
if " ".join(args[:3]) in os.environ.get("FAIL_AT", "").split(";"):
    sys.exit(int(os.environ.get("FAIL_CODE", "1")))
if args == ["route", "show", "table", "250"] and os.environ.get("MISSING_TABLE") == "1":
    print("Error: FIB table does not exist.", file=sys.stderr)
    sys.exit(2)
if args[:2] == ["addr", "show"]:
    if family == "v6":
        if os.environ.get("V6_ADDR_LINES"):
            print(os.environ["V6_ADDR_LINES"].rstrip("\\n"))
        elif os.environ.get("ENABLE_V6") == "1":
            print("inet6 2409:8a00::1234/64 scope global")
        elif os.environ.get("ENABLE_V6") == "ula":
            print("inet6 fd33:3fb0:7a3::8d/64 scope global")
        elif os.environ.get("ENABLE_V6") in ("pending", "mixed"):
            for flag in ("tentative", "dadfailed", "deprecated"):
                print("inet6 2409:8a00::1/64 scope global", flag)
            if os.environ["ENABLE_V6"] == "mixed":
                print("inet6 2409:8a00::2/64 scope global dynamic")
    else:
        print("inet 192.168.49.1/24")
elif args[:2] in (["route", "show"], ["rule", "show"]):
    for key in state:
        if key[0] == family and key[1] == args[0]:
            if key[1] == "rule":
                print(key[3] + ":", *key[4:])
            else:
                print(*key[2:])
elif args[0] in ("route", "rule"):
    kind, cmd, *rest = args
    entry = [family, kind] + rest
    if cmd == "add" and entry not in state:
        state.append(entry)
    elif cmd == "del" and entry in state:
        state.remove(entry)
    else:
        sys.exit(1)
else:
    op = next(a for a in args if a in ("-C", "-I", "-D"))
    entry = [family, "fw"] + [a for a in args if a != op]
    if op == "-C":
        sys.exit(0 if entry in state else 1)
    if op == "-I":
        state.append(entry)
    else:
        state.remove(entry)
db.write_text(json.dumps(state))
'''


def build_fake_net_binary(cache_dir: Path):
    import hashlib
    cc = shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
    if not cc:
        return None
    digest = hashlib.sha256(FAKE_NET_C.encode()).hexdigest()[:12]
    exe = Path(tempfile.gettempdir()) / f"tabs9_fake_net_{os.getuid()}_{digest}"
    if exe.is_file() and os.access(exe, os.X_OK):
        return exe
    src = cache_dir / "fake_net.c"
    tmp_exe = cache_dir / "fake_net"
    src.write_text(FAKE_NET_C)
    res = subprocess.run([cc, "-O2", str(src), "-o", str(tmp_exe)], capture_output=True)
    if res.returncode != 0:
        return None
    try:
        shutil.copy2(tmp_exe, exe)
        exe.chmod(0o755)
        return exe
    except OSError:
        return tmp_exe


class RouteTest(unittest.TestCase):
    _bin_tmp = None
    _fake_net_bin = None

    @classmethod
    def setUpClass(cls):
        cls._bin_tmp = tempfile.TemporaryDirectory()
        cls._fake_net_bin = build_fake_net_binary(Path(cls._bin_tmp.name))

    @classmethod
    def tearDownClass(cls):
        if cls._bin_tmp is not None:
            cls._bin_tmp.cleanup()

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.db = self.base / "net.json"
        self.db.write_text("[]")
        self.state = self.base / "journal"
        self.conf = self.base / "conf"
        self.conf6 = self.base / "conf6"
        sysnet = self.base / "net"
        for i, name in enumerate(("all", "vdata0", "p2p-test")):
            net = sysnet / name
            net.mkdir(parents=True)
            (net / "ifindex").write_text(str(i + 1))
            conf = self.conf / name
            conf.mkdir(parents=True)
            (conf / "forwarding").write_text("0\n")
            (conf / "rp_filter").write_text("1\n")
            conf6 = self.conf6 / name
            conf6.mkdir(parents=True)
            (conf6 / "forwarding").write_text("0\n")
        script = (ROOT / "native/p2p_route.sh").read_text()
        self.script = self.base / "route.sh"
        self.script.write_text(script.replace("/dev/.tabs9_vdata_route", str(self.state))
                               .replace("/proc/sys/net/ipv4/conf", str(self.conf))
                               .replace("/proc/sys/net/ipv6/conf", str(self.conf6))
                               .replace("/sys/class/net", str(sysnet)))
        for name in ("ip", "iptables", "ip6tables"):
            file = self.base / name
            if self._fake_net_bin is not None:
                os.symlink(self._fake_net_bin, file)
            else:
                file.write_text(FAKE_NET_PY)
                file.chmod(0o755)

    def route(self, action, *, fail_at="", fail_code=1, enable_v6=False, gw6="",
              missing_table=False, v6_addr_lines=""):
        v6_mode = enable_v6 if isinstance(enable_v6, str) else ("1" if enable_v6 else "0")
        env = dict(os.environ, NETWORK_DB=str(self.db), FAIL_AT=fail_at,
                   ENABLE_V6=v6_mode, FAIL_CODE=str(fail_code), MISSING_TABLE=str(int(missing_table)),
                   V6_ADDR_LINES=v6_addr_lines,
                   PATH=str(self.base) + ":" + os.environ["PATH"])
        cmd = ["sh", str(self.script), action, "192.168.49.2", "p2p-test"]
        if gw6:
            cmd.append(gw6)
        return subprocess.run(cmd, env=env, capture_output=True, text=True).returncode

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
        existing = [["v4", "rule", "pref", "12500", "lookup", "77"],
                    ["v4", "fw", "FORWARD", "-i", "vdata0", "-o", "p2p-test", "-j", "ACCEPT"]]
        self.db.write_text(json.dumps(existing))
        self.assertNotEqual(self.route("apply", fail_at="route add default"), 0)
        self.assertFalse(self.state.exists())
        self.assertEqual(json.loads(self.db.read_text()), existing)
        self.assertEqual((self.conf / "p2p-test/rp_filter").read_text().strip(), "1")
        self.assertEqual(self.route("apply"), 0)
        self.assertTrue((self.state / "active").exists())
        self.assertFalse((self.state / "v6_active").exists())
        (self.conf / "p2p-test/rp_filter").write_text("0\n")
        self.assertEqual(self.route("clear"), 0)
        self.assertEqual(self.route("clear"), 0)
        self.assertEqual(json.loads(self.db.read_text()), existing)
        self.assertEqual((self.conf / "p2p-test/rp_filter").read_text().strip(), "0")
        self.assertEqual((self.conf / "vdata0/forwarding").read_text().strip(), "0")

    def test_ipv6_dual_stack_apply_and_clear(self):
        # P2P-local ULA alone must NOT activate IPv6 (avoids Happy Eyeballs blackhole).
        self.assertEqual(self.route("apply", enable_v6="ula", gw6="fe80::1"), 0)
        self.assertTrue((self.state / "active").exists())
        self.assertFalse((self.state / "v6_active").exists())
        self.assertEqual(self.route("clear", enable_v6="ula"), 0)

        # Globally routable 2000::/3 address activates dual-stack IPv6 and cleans up cleanly.
        self.assertEqual(self.route("apply", enable_v6=True, gw6="fe80::1"), 0)
        self.assertTrue((self.state / "active").exists())
        self.assertTrue((self.state / "v6_active").exists())
        self.assertEqual((self.conf6 / "vdata0/forwarding").read_text().strip(), "1")
        self.assertEqual(self.route("clear", enable_v6=True), 0)
        self.assertFalse(self.state.exists())
        self.assertEqual(json.loads(self.db.read_text()), [])
        self.assertEqual((self.conf6 / "vdata0/forwarding").read_text().strip(), "0")

    def test_ipv6_cleanup_can_retry(self):
        self.assertEqual(self.route("apply-status", enable_v6=True, gw6="fe80::1"), 10)
        state = json.loads(self.db.read_text())
        self.assertTrue(any(row[:4] == ["v6", "route", "fd59:7ab9::/64", "dev"] for row in state))
        self.assertTrue(any(row[:2] == ["v6", "fw"] and "fd59:7ab9::/64" in row for row in state))
        self.assertNotEqual(self.route("clear", fail_at="-t nat -D"), 0)
        self.assertTrue((self.state / "v6_nat").exists())
        self.assertFalse((self.state / "v6_active").exists())
        self.assertEqual(self.route("clear"), 0)
        self.assertEqual(json.loads(self.db.read_text()), [])
        self.assertFalse(self.state.exists())

    def test_occupied_table_and_priority(self):
        for existing in ([["v4", "route", "default", "dev", "foreign"]],
                         [["v4", "rule", "pref", "12505", "lookup", "77"]]):
            self.db.write_text(json.dumps(existing))
            self.assertNotEqual(self.route("apply"), 0)
            self.assertEqual(json.loads(self.db.read_text()), existing)
            self.assertFalse(self.state.exists())

    def test_ipv4_cleanup_preserves_journal_after_query_errors(self):
        for failure, marker in (("-t nat -C", "nat"),
                                ("route del default;route show table", "default")):
            with self.subTest(marker=marker):
                self.assertEqual(self.route("apply"), 0)
                self.assertNotEqual(self.route("clear", fail_at=failure, fail_code=4), 0)
                self.assertTrue((self.state / marker).exists())
                self.assertFalse((self.state / "active").exists())
                self.assertEqual(self.route("clear"), 0)
                self.assertEqual(json.loads(self.db.read_text()), [])

    def test_table_query_distinguishes_missing_table_from_failure(self):
        self.assertNotEqual(self.route("apply", fail_at="route show table", fail_code=2), 0)
        self.assertFalse(self.state.exists())
        self.assertEqual(self.route("apply-status", missing_table=True, enable_v6=True, gw6="fe80::1"), 10)
        self.assertEqual(self.route("clear"), 0)

    def test_apply_preserves_foreign_firewall_rule_on_query_error(self):
        existing = [["v4", "fw", "FORWARD", "-i", "vdata0", "-o", "p2p-test", "-j", "ACCEPT"]]
        self.db.write_text(json.dumps(existing))
        self.assertNotEqual(self.route("apply", fail_at="-C FORWARD -i", fail_code=4), 0)
        self.assertFalse(self.state.exists())
        self.assertEqual(json.loads(self.db.read_text()), existing)

    def test_ipv6_selects_only_a_ready_preferred_source(self):
        self.assertEqual(self.route("apply-status", enable_v6="pending", gw6="fe80::1"), 0)
        self.assertFalse((self.state / "v6_active").exists())
        self.assertEqual(self.route("apply-status", enable_v6="mixed", gw6="fe80::1"), 10)
        self.assertEqual((self.state / "v6_active").read_text().split()[-1], "2409:8a00::2")
        self.assertEqual(self.route("clear"), 0)

    def test_ipv6_rejects_short_hextet_reserved_prefixes(self):
        # Counterexample regression: 200::1 and 3::1 start with '2'/'3' but are NOT in 2000::/3!
        reserved = "inet6 200::1/64 scope global\ninet6 3::1/64 scope global\ninet6 2a::1/64 scope global\n"
        self.assertEqual(self.route("apply-status", gw6="fe80::1", v6_addr_lines=reserved), 0)
        self.assertFalse((self.state / "v6_active").exists())
        self.assertEqual(self.route("clear"), 0)

if __name__ == "__main__":
    unittest.main()
