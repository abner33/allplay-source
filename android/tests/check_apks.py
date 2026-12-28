"""Check packaged identities, instrumentation, extension filters and test-only code."""
import hashlib
import os
import re
import subprocess
import zipfile
import sys
import struct
import json
import xml.etree.ElementTree as ET
from pathlib import Path

def dex_methods(data):
    def u32(i):return struct.unpack_from("<I",data,i)[0]
    def string(i):
        k=u32(u32(60)+4*i)
        while data[k]&128:k+=1
        return data[k+1:data.index(b"\0",k+1)]
    for i in range(u32(88)):
        cls,proto,name=struct.unpack_from("<HHI",data,u32(92)+8*i)
        yield string(u32(u32(68)+4*cls)),string(name)

root=Path(__file__).resolve().parents[1]
out=root/"out"
bt=Path(os.environ["LOCALAPPDATA"])/"Android/Sdk/build-tools/36.0.0"
rules=(root/"src/dev/abner/allplay/LibraryRules.java").read_text(encoding="utf8")
extensions=set()
for field in ("VIDEO","MUSIC","PLAYLIST"):
    for ext in re.search("String "+field+r' = "([^"]+)"',rules)[1].split():
        extensions.update((ext,ext.upper()))
def formats(directory):
    resources=ET.parse(root/"res"/directory/"strings.xml").getroot()
    result={}
    for item in resources:
        key=(item.tag,item.attrib["name"])
        assert key not in result,key
        result[key]=[sorted(re.findall(r"%(?:\d+\$)?[-+0 #,]*(?:\d+)?(?:\.\d+)?[a-zA-Z%]",t.text or ""))
                     for t in (list(item) or [item])]
    return result

english=formats("values")
for locale in ("ko","ja"):
    local=formats("values-"+locale)
    assert local.keys()==english.keys(),(locale,local.keys()^english.keys())
    for key in english:assert english[key]==local[key],(key,locale)
print("PASS English, Korean, Japanese",len(english),"keys and format specifiers")

metadata=json.loads(subprocess.check_output(["cargo","metadata","--offline","--locked","--format-version","1",
                    "--filter-platform","aarch64-linux-android"],cwd=root.parent/"core"))
crates={p["name"]+" "+p["version"] for p in metadata["packages"] if p["name"]!="allplay-core"}
release = sys.argv[1:2]==["--release"]
for test in ([False] if release else [False,True]):
    reference=max(out.glob("allplay_[0-9]*.apk"),key=lambda p:p.stat().st_mtime,default=None)
    apk=out/"work/universal.apk" if release else out/"regression.apk" if test else reference
    def dump(*args):
        return subprocess.check_output([bt/"aapt.exe","dump",args[0],apk,*args[1:]]).decode("utf-8")
    app="dev.abner.allplay"+(".test" if test else "")
    if release: app=sys.argv[2]
    tags=dump("badging")
    assert f"package: name='{app}'" in tags, tags.splitlines()[0]
    version=re.search(r"versionCode='(\d+)' versionName='([^']+)'",tags)
    assert version and version[2]==f"{int(version[1])/100:.2f}",tags.splitlines()[0]
    assert version[1]=="203"
    assert "application-label:'"+("allplay 시험" if test else "allplay")+"'" in tags
    assert "targetSdkVersion:'36'" in tags
    assert "application-debuggable" not in tags
    permissions=set(re.findall(r"uses-permission(?:-sdk-23)?: name='([^']+)'",tags))
    assert permissions=={"android.permission."+name for name in (
        "INTERNET","READ_MEDIA_VIDEO","READ_MEDIA_VISUAL_USER_SELECTED","READ_MEDIA_AUDIO",
        "READ_EXTERNAL_STORAGE","FOREGROUND_SERVICE","FOREGROUND_SERVICE_MEDIA_PLAYBACK","WAKE_LOCK")},permissions
    xml=dump("xmltree","AndroidManifest.xml")
    assert re.search(r'android:supportsPictureInPicture\([^)]+\)=\(type 0x12\)0xffffffff',xml)
    assert '="androidx.window.extensions"' in xml
    assert "android:fullBackupContent" in xml and "android:dataExtractionRules" in xml
    for name,count in (("backup",1),("data_extraction",2)):
        backup=dump("xmltree","res/xml/"+name+".xml")
        assert backup.count("E: include")==backup.count('domain="sharedpref"')==backup.count('path="allplay_settings.xml"')==count
    assert ('E: instrumentation' in xml)==test
    assert ('="dev.abner.allplay.Regression$Proxy"' in xml)==test
    assert ('="dev.abner.allplay.test.proxy"' in xml)==test
    assert ('=":slow"' in xml)==test
    if test:
        assert re.search(r'android:targetPackage\([^)]+\)="dev.abner.allplay.test"',xml)
        assert '="dev.abner.allplay.Regression"' in xml
        assert '="dev.abner.allplay.test.slow"' in xml
    for activity in ["MainActivity","LibraryActivity","PlaybackService","SettingsActivity","LicenseActivity","StorageActivity"]:
        assert '="dev.abner.allplay.'+activity+'"' in xml
    patterns=set(re.findall(r'android:pathPattern\([^)]+\)="([^"]+)"',xml))
    suffixes=set(re.findall(r'android:pathSuffix\([^)]+\)="([^"]+)"',xml))
    assert patterns=={r".*\\."*n+ext for n in range(1,7) for ext in extensions}
    assert suffixes=={"."+ext for ext in extensions}
    for sample in ("Show.S01E02.mkv","Show.S01E02.MKV","a.b.c.d.e.f.DIVX","t.divx"):
        assert any(re.fullmatch(p.replace("\\\\","\\"), sample) for p in patterns)
    assert '"*/*"' not in xml and '"text/plain"' not in xml
    with zipfile.ZipFile(apk) as z:
        engine=json.loads(z.read("assets/licenses/engine.json"))
        rust=json.loads(z.read("assets/licenses/rust.json"))
        assert {item["name"] for item in rust}==crates
        assert set(engine["notice"])=={"en","ja","ko"}
        project=engine["components"][0]
        assert project["name"]=="allplay" and project["license"]=="GPL-3.0-or-later"
        assert project["source"].startswith("https://") and project["files"]==["GPLv3.txt"]
        assert z.read("assets/licenses/GPLv3.txt")==(root.parent/"LICENSE").read_bytes()
        by_name={item["name"]:item for item in engine["components"]}
        ft=by_name["FreeType 2.14.3"]
        assert set(ft["credit"])=={"en","ko","ja"} and "2026 The FreeType Project" in ft["copyright"]
        assert by_name["Material Icons"]["files"]==["Apache-2.0.txt"]
        assert "5e96669f06077099aa41290cdb4c5e6fa0f59349" in by_name["LLVM libc++"]["source"]
        for item in engine["components"]+rust:
            assert item["files"] and item["source"] and item["license"]
            for f in item["files"]:
                body=z.read("assets/licenses/"+f)
                assert body==(root/"assets/licenses"/f).read_bytes() and body.decode().strip(),f
        dex=b"".join(z.read(p) for p in z.namelist() if p.endswith(".dex"))
        refs=[ref for p in z.namelist() if p.endswith(".dex") for ref in dex_methods(z.read(p))]
        assert (b"Landroid/provider/MediaStore;",b"createTrashRequest") in refs
        assert not any(name in (b"createDeleteRequest",b"deleteDocument") or
            (owner==b"Landroid/content/ContentResolver;" and name==b"delete") for owner,name in refs)
        settings=(root/"src/dev/abner/allplay/SettingsActivity.java").read_text(encoding="utf8")
        privacy=re.search(r'PRIVACY_URL\s*=\s*"(https://[^"]+)"',settings)[1]
        assert privacy.encode() in dex
        assert b"Lkotlin/jvm/internal/Intrinsics;" not in dex, "unexpected Kotlin runtime"
        for token in [b"mediaStoreProbe",b"allplay.probe",b"dev/abner/allplay/Regression",b"libraryPartial",b"extractOnly",b"\x0aextraction\0",b"sceneOnly",b"sceneStress",b"videoOnly",b"coldActions",b"killRead"]:
            assert (token in dex)==test
        if hashlib.sha256(z.read("lib/arm64-v8a/libavfilter.so")).hexdigest()!="7a7ff54b43da83fb36852b92b97a8eb435669d1e8a299a82adf806f07348db14":
            raise RuntimeError(f"wrong libavfilter in {apk}")
        native=z.read("lib/arm64-v8a/liballplay_core.so")
        for token in [b"Regression_forceDecoder",b"Regression_switchTime",b"Regression_signalRows",b"Regression_useFull",b"allplay-viz",b"start v=1 scene=",b"stat sec=",b"f n=",b"a t="]:
            assert (token in native)==test,token
        assert b"allplay-measure" in dex
        for token in (b"FILE_LOADED attempt=",b"END_FILE reason=",b"Provider open failed",
                      b"Subtitle preparation failed",b"Cannot open stream",b"EQ frame confirmed revision="):
            assert (token in dex)==test,token
        for blob in (native,dex):
            assert not re.search(rb"(?i)[a-z]:/users/|/home/[^/]+/\.cargo/",blob.replace(b"\\",b"/")), "local build path"
        assert b"dev/abner/allplay/StateFiles" not in dex
        assert b"dev.abner.allplay.slow" not in dex
    print("PASS",app,apk.name,len(patterns),"patterns",len(suffixes),"suffixes")

    if release:
        subprocess.run([bt/"zipalign.exe","-c","-P","16","4",apk],check=True)
        with zipfile.ZipFile(apk) as generated:
            def hashes(z):
                return {n:hashlib.sha256(z.read(n)).digest() for n in z.namelist() if n.endswith(".so")}
            if "--inputs" in sys.argv:
                src=root/"libs/aar/jni/arm64-v8a"
                files=[*src.glob("*.so"),root.parent/"core/target/aarch64-linux-android/release/liballplay_core.so"]
                libs={"lib/arm64-v8a/"+p.name:hashlib.sha256(p.read_bytes()).digest() for p in files if p.name!="libplayer.so"}
            else:
                with zipfile.ZipFile(reference) as original:libs=hashes(original)
            assert len(libs)==10 and hashes(generated)==libs,"native libraries differ from regular APK"
            for name in libs:
                elf=generated.read(name)
                off=struct.unpack_from("<Q",elf,32)[0]
                size,num=struct.unpack_from("<HH",elf,54)
                loads=[struct.unpack_from("<IIQQQQQQ",elf,off+i*size) for i in range(num)]
                align=[h[-1] for h in loads if h[0]==1]
                assert align and min(align)>=16384,(name,align)
            # Only the measurement's Log.i call may survive in app DEX.
            methods=[name for cls,name in refs if cls==b"Landroid/util/Log;"]
            assert methods==[b"i"],methods
            assert b"__android_log_write" not in native
            print("PASS release ELF, ZIP, native hashes, non-debuggable, measurement only")
