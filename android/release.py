"""Play packaging for build_apk.ps1 -Release. Requires a JDK and the local tool cache."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent
WORK = ROOT / "out/work"
CACHE = Path.home() / ".gradle/caches/modules-2/files-2.1"
TOOLS = Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk/build-tools/36.0.0"
UPLOAD_SHA256 = "733C75BD9B217ECC60C1AEAD0DBD956F874D22C4629EDB886970D030DE003147"


def external(path, label):
    f = Path(path).resolve()
    if ROOT.parent in f.parents or not f.is_file():
        sys.exit(f"{label} must be an existing file outside the repository")
    return f


def configuration(test_key):
    path = os.environ.get("ALLPLAY_SIGNING_PROPERTIES")
    if not path:
        sys.exit("Missing -SigningProperties or ALLPLAY_SIGNING_PROPERTIES for the upload key")
    props = external(path, "Signing properties")
    fields = {}
    for line in props.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        k, sep, v = line.partition("=")
        if not sep:
            sys.exit("Signing properties must use name=value")
        fields[k.strip()] = v
    for k in ("storeFile", "keyAlias", "storePassword", "keyPassword"):
        if not fields.get(k):
            sys.exit("Missing signing property " + k)
    fields["storeFile"] = external(props.parent / fields["storeFile"], "Upload keystore")
    debug = ROOT / "debug.keystore"
    if debug.exists() and debug.samefile(fields["storeFile"]):
        sys.exit("An upload key is required")
    cert = subprocess.check_output(["keytool", "-exportcert", "-keystore", fields["storeFile"],
                                    "-alias", fields["keyAlias"], "-storepass:env", "AP_STORE"],
                                   env=dict(os.environ, AP_STORE=fields["storePassword"]))
    fields["fingerprint"] = hashlib.sha256(cert).hexdigest().upper()
    if test_key:
        print("TEST SIGNING ONLY. Do not upload this bundle.", flush=True)
    elif fields["fingerprint"] != UPLOAD_SHA256:
        sys.exit("Upload certificate SHA-256 mismatch. For test builds only, specify -AllowTestKey.")
    return fields


def bundletool(*args):
    # The Maven artifact is not the standalone distribution. Include its runtime jars.
    cp = []
    for module in ("com.android.tools.build/bundletool/1.18.1", "com.android.tools.build/aapt2-proto",
                   "com.google.protobuf/protobuf-java", "com.google.protobuf/protobuf-java-util",
                   "com.google.guava/guava", "com.google.guava/failureaccess", "com.google.code.gson/gson",
                   "com.google.dagger/dagger", "javax.inject/javax.inject", "org.bitbucket.b_c/jose4j",
                   "org.slf4j/slf4j-api", "com.google.auto.value/auto-value-annotations",
                   "com.google.errorprone/error_prone_annotations"):
        jars = sorted((CACHE / module).rglob("*.jar"))
        jars = [p for p in jars if not p.name.endswith(("-sources.jar", "-javadoc.jar"))]
        if not jars:
            sys.exit("Missing cached JAR for " + module)
        cp.append(str(jars[-1]))
    subprocess.run(["java", "-cp", os.pathsep.join(cp),
                    "com.android.tools.build.bundletool.BundleToolMain", *args], check=True)


def build(app, fields, test_key):
    with ZipFile(WORK/"base.apk") as src, ZipFile(WORK/"base.zip","w") as z:
        for entry in src.namelist():
            name = "manifest/AndroidManifest.xml" if entry == "AndroidManifest.xml" else entry
            z.writestr(name, src.read(entry))
        for dex in (WORK/"dex").glob("classes*.dex"):
            z.write(dex, "dex/"+dex.name)
        libs = ROOT/"libs/aar/jni/arm64-v8a"
        for so in [*libs.glob("*.so"), ROOT.parent/"core/target/aarch64-linux-android/release/liballplay_core.so"]:
            if so.name != "libplayer.so":
                z.write(so, "lib/arm64-v8a/"+so.name)
    bundletool("build-bundle", "--modules="+str(WORK/"base.zip"), "--output="+str(WORK/"unsigned.aab"))
    signed = WORK/"signed.aab"
    env = dict(os.environ, AP_STORE=fields["storePassword"], AP_KEY=fields["keyPassword"])
    subprocess.run(["jarsigner","-keystore", fields["storeFile"], "-storepass:env","AP_STORE",
                    "-keypass:env","AP_KEY","-signedjar",signed,WORK/"unsigned.aab",fields["keyAlias"]],
                   env=env, check=True)
    subprocess.run(["jarsigner","-verify",signed],check=True,stdout=subprocess.DEVNULL)
    info = subprocess.check_output(["keytool", "-printcert", "-rfc", "-jarfile", signed])
    signer = re.search(rb"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", info, re.S)
    if not signer or hashlib.sha256(base64.b64decode(signer[1])).hexdigest().upper() != fields["fingerprint"]:
        sys.exit("Signed bundle certificate does not match the checked keystore")
    bundletool("validate","--bundle="+str(signed))
    bundletool("build-apks","--bundle="+str(signed),"--output="+str(WORK/"check.apks"),
               "--mode=universal","--aapt2="+str(TOOLS/"aapt2.exe"))
    with ZipFile(WORK/"check.apks") as z:
        z.extract("universal.apk",WORK)
    subprocess.run([sys.executable,ROOT/"tests/check_apks.py","--release",app,"--inputs"],check=True)
    dest = ROOT/"out"/(app+(".test.aab" if test_key else ".aab"))
    signed.replace(dest)
    print("Build Successful:",dest)


if __name__=="__main__":
    task, package, *options = sys.argv[1:]
    if options not in ([], ["--allow-test-key"]):
        sys.exit("Invalid signing option")
    test_key = bool(options)
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+",package):
        sys.exit("Invalid -PackageId")
    keys = configuration(test_key)
    if task=="bundle":
        build(package,keys,test_key)
    else:
        bundletool("version")
