#!/bin/bash
# libavfilter.so 하나를 원래 AAR과 같은 설정으로 다시 만든다. Windows의 Git Bash에서 실행한다.
#   build.sh <빈 작업 폴더> <ffmpeg-8.1.2.tar.xz> <NDK 폴더> <원래 arm64-v8a 폴더> [패치]
# 작업 폴더 밖에는 쓰지 않는다. 결과는 <작업 폴더>/out/libavfilter.so
set -euo pipefail
export LC_ALL=C
kit=$(cd "$(dirname "$0")" && pwd); work=$1; src_tar=$(realpath "$2"); ndk=$(cygpath -u "$3"); aar=$(realpath "$4"); patch=${5:+$(realpath "$5")}
[ ! -e "$work" ] || [ -z "$(ls -A "$work")" ] || { echo "작업 폴더가 비어 있지 않음"; exit 1; }
mkdir -p "$work"; work=$(cd "$work" && pwd); cd "$work"
echo "464beb5e7bf0c311e68b45ae2f04e9cc2af88851abb4082231742a74d97b524c *$src_tar" | sha256sum -c --quiet
echo "04dea9c62ee0be341934fec9037608b56c54a15c827de1447e8f1ad3a9a0698d *$aar/libavfilter.so" | sha256sum -c --quiet
bin=$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin
export PATH="$kit/tools:$bin:$PATH" MAKE="$ndk/prebuilt/windows-x86_64/bin/make.exe" APSTUB="$(cygpath -m "$work")/stub"
export TMPDIR="$work/tmp"; mkdir -p tmp out stub/include/{dav1d,libxml2/libxml,mbedtls}

python -I - "$(cygpath -w "$src_tar")" <<'P'
import sys, tarfile
tarfile.open(sys.argv[1]).extractall(".", filter="data")
P
ff=ffmpeg-8.1.2
echo n8.1.2 > $ff/VERSION                  # 원래 빌드는 git 태그 n8.1.2에서 만들어 버전 글자가 이렇다
[ -z "$patch" ] || (cd $ff && command patch -p1 --binary --fuzz=0 < "$patch")

# configure가 찾는 함수만 있는 빈 라이브러리
echo 'const char *dav1d_version(void);' > stub/include/dav1d/dav1d.h
echo 'void xmlCheckVersion(int);' > stub/include/libxml2/libxml/xmlversion.h
echo 'void mbedtls_x509_crt_init(void *);' > stub/include/mbedtls/x509_crt.h
echo 'const char *dav1d_version(void){return "";} void xmlCheckVersion(int v){} void mbedtls_x509_crt_init(void *p){}' > stub/s.c
aarch64-linux-android26-clang -c stub/s.c -o stub/s.o && llvm-ar rcs stub/libapstub.a stub/s.o

# 원래 build.sh와 ffmpeg.sh의 환경과 인자. --disable-{...,filters}에서 filters만 뺀 것이 포크의 수정이다
export AR=llvm-ar RANLIB=llvm-ranlib LDFLAGS="-Wl,-O1,--icf=safe -Wl,-z,max-page-size=16384"
prefix=/home/runner/work/libmpv-android/libmpv-android/buildscripts/prefix/arm64-v8a
mkdir $ff/_build-arm64; cd $ff/_build-arm64
export MSYS2_ARG_CONV_EXCL="-I$prefix;-L$prefix"
../configure \
	--target-os=android --enable-cross-compile --cross-prefix=aarch64-linux-android- --cc=aarch64-linux-android26-clang \
	--arch=aarch64 --cpu=armv8-a --pkg-config=pkg-config --nm=llvm-nm \
	--extra-cflags="-I$prefix/include " --extra-ldflags="-L$prefix/lib" \
	--enable-{jni,mediacodec,mbedtls,libdav1d,libxml2} --disable-vulkan \
	--disable-static --enable-shared --enable-{gpl,version3} \
	--disable-{stripping,doc,programs} \
	--disable-{muxers,encoders,devices} \
	--disable-v4l2-m2m > ../../out/configure.txt 2>&1 || { tail -5 ../../out/configure.txt; tail -40 ffbuild/config.log; exit 1; }
cp config.h config_components.h ffbuild/config.mak ffbuild/config.log ../../out/

# 라이브러리는 원래 AAR의 것을 그대로 쓰고 libavfilter.so만 컴파일하고 링크한다. src는 원래 빌드처럼 소스를 가리킨다
MSYS_NO_PATHCONV=1 cmd /c "mklink /J src .." > /dev/null
old=()
for l in swscale.9 avformat.62 avcodec.62 swresample.6 avutil.60; do
	n=lib${l%.*}; mkdir -p $n; cp "$aar/$n.so" $n/$n.so; cp "$aar/$n.so" $n/$n.so.${l#*.}; old+=(-o $n/$n.so.${l#*.} -o $n/$n.so)
done
mk() { "$MAKE" -f src/Makefile SRC_PATH=src SRC_LINK=src V=1 "${old[@]}" "$@"; }
# 링크 줄이 Windows의 명령 길이 한계를 넘어 make가 직접 실행하지 못한다. 같은 줄을 받아 bash에서 실행한다
mk -n libavfilter/libavfilter.so.11 | grep -e " -shared " > ../../out/link.sh
mk -j"${JOBS:-6}" $(grep -oE "libavfilter/[^ ]+\.o( |$)" ../../out/link.sh) libavfilter/libavfilter.ver > ../../out/make.txt 2>&1 || { grep -E "error:|\*\*\*" ../../out/make.txt | head -20; exit 1; }
bash ../../out/link.sh
cp libavfilter/libavfilter.so.11 ../../out/libavfilter-debug.so
llvm-strip --strip-unneeded -o ../../out/libavfilter.so ../../out/libavfilter-debug.so
rm src                                   # 연결만 지운다
cd ../../out; sha256sum libavfilter.so; stat -c %s libavfilter.so
