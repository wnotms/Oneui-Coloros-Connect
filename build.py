"""Cross-platform (Windows & Linux) builder for the Tab S9 OPPO Interconnectivity LSPosed APK."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile, ZIP_STORED

ROOT = Path(__file__).resolve().parent
IS_WINDOWS = os.name == "nt"


def find_sdk(explicit):
    if explicit:
        return explicit
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(key)
        if val and Path(val).is_dir():
            return Path(val)
    return None


def find_jdk(sdk):
    candidates = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]) / "bin")
    if sdk:
        candidates.append(sdk / "jdk" / "bin")
    javac_path = shutil.which("javac")
    if javac_path:
        candidates.append(Path(javac_path).resolve().parent)
    exe = "javac.exe" if IS_WINDOWS else "javac"
    for d in candidates:
        if (d / exe).is_file():
            return d
    return None


def find_tool(directory, name):
    suffixes = (".exe", ".bat", ".cmd", "") if IS_WINDOWS else ("",)
    for suffix in suffixes:
        candidate = directory / f"{name}{suffix}"
        if candidate.is_file():
            return candidate
    raise FileNotFoundError(f"Tool '{name}' not found in {directory}")


def find_build_tools(sdk):
    bt_root = sdk / "build-tools"
    if not bt_root.is_dir():
        raise FileNotFoundError(f"Missing build-tools directory: {bt_root}")
    versions = sorted(
        (p for p in bt_root.iterdir() if p.is_dir()),
        key=lambda p: tuple(int(x) if x.isdigit() else 0 for x in p.name.split(".")),
        reverse=True,
    )
    for v in versions:
        if v.name.startswith("35."):
            return v
    if versions:
        return versions[0]
    raise FileNotFoundError(f"No Android build-tools installed in {bt_root}")


def find_android_jar(sdk):
    platforms = sdk / "platforms"
    for api in (35, 36):
        jar = platforms / f"android-{api}" / "android.jar"
        if jar.is_file():
            return jar
    jars = sorted(platforms.glob("android-*/android.jar"), reverse=True)
    if jars:
        return jars[0]
    raise FileNotFoundError(f"No android.jar found in {platforms}")


def find_api_jar(explicit):
    if explicit:
        return explicit
    for pattern in ("libs/libxposed-api-*.jar", "libxposed-api-*.jar"):
        matches = sorted(ROOT.glob(pattern), reverse=True)
        if matches:
            return matches[0]
    return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, default=None,
                        help="Android SDK path (defaults to ANDROID_HOME / ANDROID_SDK_ROOT)")
    parser.add_argument("--api", type=Path, default=None,
                        help="libxposed API 102 classes jar (auto-discovered in libs/ if omitted)")
    parser.add_argument("--framework", type=Path, default=None,
                        help="ColorOS 15 oplus-framework.jar (required unless --compile-only)")
    parser.add_argument("--odmf", type=Path, default=ROOT / "donor" / "pad-odmf",
                        help="ODMF files extracted from the matching ColorOS tablet firmware")
    parser.add_argument("--compile-only", action="store_true",
                        help="Compile Java & DEX only to verify sources without donor framework/ODMF")
    args = parser.parse_args()

    sdk = find_sdk(args.sdk)
    if not sdk or not sdk.is_dir():
        parser.error("Android SDK not found; pass --sdk or set ANDROID_HOME / ANDROID_SDK_ROOT")
    jdk = find_jdk(sdk)
    if not jdk:
        parser.error("JDK (javac) not found; set JAVA_HOME or install JDK in PATH")

    api_jar = find_api_jar(args.api)
    if api_jar is not None and not api_jar.is_file():
        parser.error(f"Missing libxposed API jar: {api_jar}")
    if not args.compile_only:
        if not args.framework or not args.framework.is_file():
            parser.error("Missing --framework oplus-framework.jar (use --compile-only to verify sources without donor blobs)")
        if not (args.odmf / "javalib" / "odmf.jar").is_file():
            parser.error(f"Missing ODMF jar: {args.odmf / 'javalib' / 'odmf.jar'} (use --compile-only for source check)")

    tools = find_build_tools(sdk)
    android = find_android_jar(sdk)
    javac = find_tool(jdk, "javac")
    keytool = find_tool(jdk, "keytool")
    d8 = find_tool(tools, "d8")
    aapt = find_tool(tools, "aapt")
    zipalign = find_tool(tools, "zipalign")
    apksigner = find_tool(tools, "apksigner")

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
        javac_cp = [android]
        if api_jar:
            javac_cp.append(api_jar)
        stub_classes = None
        if stubs_dir.exists():
            # Compile libxposed stubs only when no external --api jar is provided.
            stub_sources = [
                p for p in stubs_dir.rglob("*.java")
                if not (api_jar and "io" in p.parts and "libxposed" in p.parts)
            ]
            if stub_sources:
                stub_classes = stage / "stubs"
                stub_classes.mkdir()
                run(javac, "-encoding", "UTF-8", "--release", "8", "-classpath", str(android),
                    "-d", stub_classes, *stub_sources)
                javac_cp.append(stub_classes)
        run(javac, "-encoding", "UTF-8", "--release", "8", "-classpath",
            os.pathsep.join(map(str, javac_cp)), "-d", classes, *(module / "src").glob("*.java"))
        classes_jar = stage / "classes.jar"
        with ZipFile(classes_jar, "w", compression=ZIP_STORED) as jar:
            for cls_file in sorted(classes.rglob("*.class")):
                jar.write(cls_file, cls_file.relative_to(classes).as_posix())
        d8_cmd = [d8, "--min-api", "34", "--lib", android]
        if api_jar:
            d8_cmd.extend(["--classpath", api_jar])
        if stub_classes:
            d8_cmd.extend(["--classpath", stub_classes])
        d8_cmd.extend(["--output", stage, classes_jar])
        run(*d8_cmd)
        if args.compile_only:
            print(f"Compile-only verification passed ({len(list(classes.rglob('*.class')))} classes -> classes.dex)")
            return

        apk = stage / "base.apk"
        run(aapt, "package", "-f", "-M", module / "AndroidManifest.xml",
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
                          "com.oplus.linker\ncom.heytap.accessory\ncom.oplus.padconnect\ncom.oplus.ndsf\ncom.oplus.account\ncom.oplus.dfs\n")
            dest.writestr("META-INF/xposed/module.prop", "minApiVersion=102\ntargetApiVersion=102\nstaticScope=true\n")
        aligned = stage / "aligned.apk"
        run(zipalign, "-f", "4", apk, aligned)
        key = ROOT / ".local-signing.p12"
        if not key.exists():
            run(keytool, "-genkeypair", "-keystore", key, "-alias", "tabs9",
                "-storepass", "android", "-keypass", "android", "-keyalg", "RSA", "-keysize", "3072",
                "-validity", "3650", "-dname", "CN=OneUI-ColorOS-Connect")
        final = out / "TabS9-OplusCompat.apk"
        run(apksigner, "sign", "--ks", key, "--ks-pass", "pass:android",
            "--v4-signing-enabled", "false", "--out", final, aligned)
        run(apksigner, "verify", "--verbose", final)
        print(final)


if __name__ == "__main__":
    main()
