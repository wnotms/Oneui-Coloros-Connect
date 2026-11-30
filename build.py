"""Build the app-scoped LSPosed module with the Android 15 donor framework."""
import argparse
from pathlib import Path
import os
import subprocess
import tempfile
from zipfile import ZipFile, ZIP_STORED

ROOT = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("--sdk", type=Path, required=True)
parser.add_argument("--api", type=Path, required=True, help="libxposed API 102 classes jar")
parser.add_argument("--framework", type=Path, required=True, help="ColorOS 15 oplus-framework.jar")
parser.add_argument("--odmf", type=Path, default=ROOT / "donor" / "pad-odmf",
                    help="ODMF files extracted from the matching ColorOS tablet firmware")
args = parser.parse_args()
jdk = args.sdk / "jdk" / "bin"
if not (jdk / "javac.exe").is_file() and os.environ.get("JAVA_HOME"):
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
tools = args.sdk / "build-tools" / "35.0.0"
android = args.sdk / "platforms" / "android-35" / "android.jar"
module = ROOT / "module"
out = ROOT / "dist"
out.mkdir(exist_ok=True)
env = dict(os.environ, JAVA_HOME=str(jdk.parent))

def run(*argv):
    subprocess.run([str(v) for v in argv], check=True, env=env)

odmf_libraries = ("libortc_so.oplus.so", "libsoundtouch.oplus.so", "libsoundtouch_jni.oplus.so")

with tempfile.TemporaryDirectory(dir=ROOT) as work:
    stage = Path(work)
    classes = stage / "classes"
    classes.mkdir()
    stubs_dir = module / "stubs"
    javac_cp = [android, args.api]
    if stubs_dir.exists():
        stub_sources = list(stubs_dir.rglob("*.java"))
        if stub_sources:
            stub_classes = stage / "stubs"
            stub_classes.mkdir()
            run(jdk / "javac.exe", "-encoding", "UTF-8", "--release", "8", "-classpath", str(android),
                "-d", stub_classes, *stub_sources)
            javac_cp.append(stub_classes)
    run(jdk / "javac.exe", "-encoding", "UTF-8", "--release", "8", "-classpath",
        os.pathsep.join(map(str, javac_cp)), "-d", classes, *(module / "src").glob("*.java"))
    d8_cmd = [tools / "d8.bat", "--min-api", "34", "--lib", android, "--classpath", args.api]
    if len(javac_cp) > 2:
        d8_cmd.extend(["--classpath", javac_cp[2]])
    d8_cmd.extend(["--output", stage, *classes.rglob("*.class")])
    run(*d8_cmd)
    apk = stage / "base.apk"
    run(tools / "aapt.exe", "package", "-f", "-M", module / "AndroidManifest.xml",
        "-S", module / "res", "-I", android, "-F", apk)
    with (ZipFile(apk, "a", compression=ZIP_STORED) as dest,
          ZipFile(args.framework) as donor, ZipFile(args.odmf / "javalib" / "odmf.jar") as odmf):
        dest.write(stage / "classes.dex", "classes.dex")
        dex_files = [n for n in donor.namelist() if n.startswith("classes") and n.endswith(".dex")]
        if not dex_files:
            raise ValueError("Missing donor framework dex")
        for i, name in enumerate(sorted(dex_files), start=2):
            dest.writestr(f"classes{i}.dex", donor.read(name))
        dest.writestr(f"classes{len(dex_files) + 2}.dex", odmf.read("classes.dex"))
        for library in odmf_libraries:
            dest.write(args.odmf / "lib64" / library, f"lib/arm64-v8a/{library}")
        dest.writestr("META-INF/xposed/java_init.list", "local.tabs9.opluscompat.LinkerCompat\n")
        dest.writestr("META-INF/xposed/scope.list",
                      "com.oplus.linker\ncom.heytap.accessory\ncom.oplus.padconnect\ncom.oplus.ndsf\ncom.oplus.account\n")
        dest.writestr("META-INF/xposed/module.prop", "minApiVersion=102\ntargetApiVersion=102\nstaticScope=true\n")
    aligned = stage / "aligned.apk"
    run(tools / "zipalign.exe", "-f", "4", apk, aligned)
    key = ROOT / ".local-signing.p12"
    if not key.exists():
        run(jdk / "keytool.exe", "-genkeypair", "-keystore", key, "-alias", "tabs9",
            "-storepass", "android", "-keypass", "android", "-keyalg", "RSA", "-keysize", "3072",
            "-validity", "3650", "-dname", "CN=Local Tab S9 Development")
    final = out / "TabS9-OplusCompat.apk"
    run(tools / "apksigner.bat", "sign", "--ks", key, "--ks-pass", "pass:android",
        "--v4-signing-enabled", "false", "--out", final, aligned)
    run(tools / "apksigner.bat", "verify", "--verbose", final)
    print(final)
