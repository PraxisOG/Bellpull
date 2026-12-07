#!/usr/bin/env python3
"""Build and sign the self-contained Android test APK with Google's SDK tools."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build"
CACHE = Path(os.environ.get("FOLDCHAT_CACHE", Path.home()/".cache/foldchat"))
RUNTIME = "llama-b12977"
ARCH = "lib/arm64-v8a/"
ASSETS = {
    "runtime.tgz": ("https://github.com/ggml-org/llama.cpp/releases/download/b12977/llama-b12977-bin-android-arm64.tar.gz",
                    "e3d3d0f3a643a3ede58be8d9d9dfde936fdaa61f589c6d9f62d7e0f22aa6dd27"),
    "ecj.jar": ("https://repo.maven.apache.org/maven2/org/eclipse/jdt/ecj/3.38.0/ecj-3.38.0.jar",
                "97c566b120009c203a2fc8b291f4a9adbc171cf1ccb70f06f6b4e1828c00ce8e"),
    "build-tools.zip": ("https://dl.google.com/android/repository/build-tools_r35_linux.zip",
                        "bd3a4966912eb8b30ed0d00b0cda6b6543b949d5ffe00bea54c04c81e1561d88"),
    "platform.zip": ("https://dl.google.com/android/repository/platform-35_r02.zip",
                     "0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0"),
}
def run(*args):
    subprocess.run([str(x) for x in args], check=True)

def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def fetch(name):
    path = CACHE/name
    url, digest = ASSETS[name]
    if not path.exists():
        tmp = path.with_suffix(".partial")
        with urllib.request.urlopen(url, timeout=90) as src, tmp.open("wb") as dest:
            shutil.copyfileobj(src,dest)
        if sha(tmp) != digest:
            raise ValueError(f"Unexpected checksum for {name}")
        tmp.replace(path)
    if sha(path) != digest:
        raise ValueError(f"Invalid cache entry {path}")
    return path

def unzip_sdk(archive, directory, root):
    folder = CACHE/directory/root
    if not folder.exists():
        run("unzip","-qo",fetch(archive),"-d",CACHE/directory)
    return folder

def add_native(apk, temp):
    strip = os.environ.get("FOLDCHAT_STRIP") or shutil.which("llvm-strip") or shutil.which("aarch64-linux-gnu-strip")
    if not strip:
        raise RuntimeError("Install llvm or binutils-aarch64-linux-gnu, or set FOLDCHAT_STRIP")
    libraries = {"libggml.so","libggml-base.so","libllama.so","libmtmd.so","libllama-common.so","libllama-server-impl.so"}
    # Baseline, dot-product/i8mm, and SVE2. ggml picks the best supported CPU backend.
    libraries.update("libggml-cpu-android_"+variant+".so" for variant in ("armv8.0_1","armv8.6_1","armv9.0_1"))
    with tarfile.open(fetch("runtime.tgz")) as archive:
        for member in archive:
            name = Path(member.name).name
            if not member.isfile(): continue
            if name == "LICENSE":
                apk.writestr("assets/llama.cpp-LICENSE.txt",archive.extractfile(member).read())
                continue
            if name not in libraries and name != "llama-server": continue
            target = temp / ("libfoldchat_exec.so" if name=="llama-server" else name)
            with archive.extractfile(member) as src, target.open("wb") as dst:
                shutil.copyfileobj(src,dst)
            run(strip,"--strip-unneeded",target)
            apk.write(target,ARCH+target.name)
    names=set(apk.namelist())
    if not {ARCH+n for n in libraries|{"libfoldchat_exec.so","libggml-cpu-android_armv8.0_1.so"}} <= names:
        raise RuntimeError("Incomplete Android backend")

def main():
    CACHE.mkdir(parents=True,exist_ok=True)
    OUT.mkdir(exist_ok=True)
    bt=unzip_sdk("build-tools.zip","build-tools","android-15")
    android=unzip_sdk("platform.zip","platform","android-35")/"android.jar"
    keystore=Path(os.environ.get("FOLDCHAT_KEYSTORE",Path.home()/".config/foldchat/test.p12")).resolve()
    os.environ.setdefault("FOLDCHAT_KEYPASS","android")
    if not keystore.exists():
        keystore.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
        run("keytool","-genkeypair","-keystore",keystore,"-storetype","PKCS12",
            "-storepass:env","FOLDCHAT_KEYPASS","-keypass:env","FOLDCHAT_KEYPASS",
            "-alias","foldchat","-keyalg","RSA","-keysize","3072","-validity","3650",
            "-dname","CN=FoldChat Test")
        keystore.chmod(0o600)
    with tempfile.TemporaryDirectory(dir=OUT) as w:
        tmp=Path(w)
        classes=tmp/"classes"; classes.mkdir()
        run(bt/"aapt2","compile","--dir",ROOT/"res","-o",tmp/"res.zip")
        run(bt/"aapt2","link","-I",android,"--manifest",ROOT/"AndroidManifest.xml",
            "-o",tmp/"base.apk",tmp/"res.zip")
        run("java","-jar",fetch("ecj.jar"),"-proc:none","-source","1.8","-target","1.8",
            "-bootclasspath",os.pathsep.join(map(str,(android,bt/"core-lambda-stubs.jar"))),"-encoding","UTF-8","-d",classes,*sorted((ROOT/"src").rglob("*.java")))
        jar=tmp/"classes.zip"
        with zipfile.ZipFile(jar,"w") as z:
            for f in sorted(classes.rglob("*.class")): z.write(f,f.relative_to(classes))
        run(bt/"d8","--release","--min-api","30","--lib",android,"--output",tmp,jar)
        with zipfile.ZipFile(tmp/"base.apk","a",compression=zipfile.ZIP_DEFLATED,compresslevel=9) as apk:
            apk.write(tmp/"classes.dex","classes.dex"); add_native(apk,tmp)
        run(bt/"zipalign","-P","16","-f","4",tmp/"base.apk",tmp/"aligned.apk")
        result=OUT/"FoldChat.apk"
        run(bt/"apksigner","sign","--ks",keystore,"--ks-key-alias","foldchat","--ks-pass","env:FOLDCHAT_KEYPASS",
            "--v4-signing-enabled","false","--out",result,tmp/"aligned.apk")
        run(bt/"apksigner","verify","--verbose",result)
        run(bt/"zipalign","-P","16","-c","4",result)
        print(f"{result}  SHA-256 {sha(result)}")

if __name__ == "__main__":
    main()
