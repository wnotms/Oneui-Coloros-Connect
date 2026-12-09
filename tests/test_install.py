"""Run the Android installer with a temporary user-0 package store on a POSIX host."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.oplus.padconnect"
ACCOUNT = "com.oplus.account"
PM = """#!/bin/sh
case "$1" in
    path) [ -f "$STORE/$4" ] && echo "package:$STORE/$4" ;;
    install)
        apk=$(cat)
        if [ "$FAIL_PACKAGE" = "$apk" ]; then
            echo "Failure [INSTALL_FAILED_TEST]" >&2
            exit 1
        fi
        printf "%s" "$apk" > "$STORE/$apk" ;;
    *) exit 1 ;;
esac
"""


class InstallTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.store = self.base / "installed"
        self.store.mkdir()
        self.module = self.base / "module"
        self.payload = self.module / "apk"
        self.payload.mkdir(parents=True)
        (self.module / "bin").mkdir()
        for name in ("service.sh", "p2p_route.sh", "bin/tabs9_p2p_bridge"):
            (self.module / name).touch()
        (self.base / "pm").write_text(PM)
        (self.base / "pm").chmod(0o755)
        commands = []
        for pkg in (ACCOUNT, PACKAGE):
            (self.payload / pkg).write_text(pkg)
            digest = hashlib.sha256(pkg.encode()).hexdigest()
            failure = "optional_account_failure" if pkg == ACCOUNT else 'abort "required package failed"'
            commands.append(f"install_user0_apk {pkg} {pkg} 1 {digest} || {failure}")
        template = (ROOT / "native/customize.sh").read_text()
        self.script = """
ui_print() { echo "$*"; }
abort() { echo "$*"; exit 1; }
getprop() { case "$1" in
    ro.product.model) echo "${MODEL:-SM-X710}" ;;
    ro.product.manufacturer) echo "${MFR:-samsung}" ;;
    ro.build.version.sdk) echo "${SDK:-35}" ;;
    sys.boot_completed) echo "$BOOTED" ;;
esac; }
""" + template.replace("@INSTALL_PACKAGES@", "\n".join(commands))

    def install(self, fail="", booted="1", model="SM-X710", mfr="samsung", sdk="35"):
        env = dict(os.environ, PATH=f"{self.base}:/usr/bin:/bin", MODPATH=str(self.module),
                   STORE=str(self.store), FAIL_PACKAGE=fail, BOOTED=booted,
                   MODEL=model, MFR=mfr, SDK=sdk)
        return subprocess.run(["sh"], input=self.script, text=True, env=env,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

    def test_required_failure_preserves_payload_and_pm_error(self):
        result = self.install(fail=PACKAGE)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("INSTALL_FAILED_TEST", result.stdout)
        self.assertNotIn("Done.", result.stdout)
        self.assertTrue(self.payload.exists())

    def test_optional_missing_allows_install_but_conflicting_account_aborts(self):
        result = self.install(fail=ACCOUNT)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("Optional OPPO account login unavailable", result.stdout)
        self.assertFalse(self.payload.exists())
        (self.store / ACCOUNT).write_text("wrong APK")
        self.assertNotEqual(0, self.install().returncode)

    def test_slim_requires_exact_installed_apk(self):
        (self.payload / PACKAGE).unlink()
        (self.store / PACKAGE).write_text("unsupported version or signer")
        self.assertNotEqual(0, self.install().returncode)
        (self.store / PACKAGE).write_text(PACKAGE)
        self.assertEqual(0, self.install(fail=PACKAGE).returncode)

    def test_mismatched_payload_never_reaches_package_manager(self):
        (self.payload / PACKAGE).write_text("unexpected-package")
        result = self.install()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("payload checksum mismatch", result.stdout)
        self.assertFalse((self.store / "unexpected-package").exists())

    def test_boot_incomplete_fails_before_package_changes(self):
        self.assertNotEqual(0, self.install(booted="0").returncode)
        self.assertEqual([], list(self.store.iterdir()))
        self.assertTrue(self.payload.exists())

    def test_other_samsung_sdk35_warns_and_succeeds(self):
        result = self.install(model="SM-X810", mfr="samsung", sdk="36")
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("Warning: untested device/SDK", result.stdout)
        self.assertIn("Done.", result.stdout)

    def test_rejects_old_sdk_or_non_samsung(self):
        old_sdk = self.install(sdk="34")
        self.assertNotEqual(0, old_sdk.returncode)
        self.assertIn("SDK >= 35", old_sdk.stdout)
        other_mfr = self.install(model="Pixel", mfr="Google", sdk="35")
        self.assertNotEqual(0, other_mfr.returncode)
        self.assertIn("Samsung One UI", other_mfr.stdout)


if __name__ == "__main__":
    unittest.main()
