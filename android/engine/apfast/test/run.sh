#!/bin/bash
# 패치의 동작을 PC에서 시험한다(MSVC). 앱에 넣는 빌드가 아니다.
#   run.sh <빈 작업 폴더> <ffmpeg-8.1.2.tar.xz> <NDK 폴더(make.exe만 쓴다)> <패치>
# ASAN=1을 주면 주소 검사 빌드로 한 번 더 돌린다
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); tar=$(realpath "$2"); ndk=$(cygpath -u "$3"); patch=$(realpath "$4"); mkdir -p "$1"; cd "$1"
[ -z "$(ls -A)" ] || { echo "작업 폴더가 비어 있지 않음"; exit 1; }
echo "464beb5e7bf0c311e68b45ae2f04e9cc2af88851abb4082231742a74d97b524c *$tar" | sha256sum -c --quiet
vc=$(cygpath -d "/c/Program Files (x86)/Microsoft Visual Studio/2022/BuildTools")\\VC\\Auxiliary\\Build\\vcvars64.bat
eval "$(cmd //c "$vc >nul 2>&1 && set" | tr -d '\r' | grep -iE '^(INCLUDE|LIB|LIBPATH)=' | sed "s/=/='/;s/$/'/;s/^/export /")"
export PATH="$(cygpath -u "$(cmd //c "$vc >nul 2>&1 && where cl" | tr -d '\r' | head -1 | xargs -0 dirname)"):$ndk/prebuilt/windows-x86_64/bin:$PATH" LC_ALL=C TMPDIR=$PWD/tmp
mkdir tmp
python -I -c 'import sys, tarfile; tarfile.open(sys.argv[1]).extractall(".", filter="data")' "$(cygpath -w "$tar")"
cd ffmpeg-8.1.2
# 끝에 "can't open file"이 나올 수 있으나 처음 만드는 파일을 비교하려다 나는 말이다. 필요한 파일이 생겼는지로 판단한다
./configure --toolchain=msvc --disable-x86asm --disable-inline-asm --disable-autodetect --disable-everything --disable-programs --disable-doc --disable-debug --disable-network --disable-avdevice --disable-avformat --disable-swscale --enable-filter=abuffer,abuffersink,aresample,aformat,astats > ../conf.txt 2>&1 || true
[ -s config.h ] && [ -s libavfilter/filter_list.c ] && [ -s ffbuild/config.sh ] || { tail ../conf.txt; exit 1; }
make.exe CCDEP= HOSTCCDEP= CC_DEPFLAGS= -j6 libavutil/avutil.lib libswresample/swresample.lib libavfilter/avfilter.lib > ../make.txt 2>&1 || { grep -a "rror" ../make.txt | tail; exit 1; }
cd ..
for v in plain patched; do
	mkdir -p $v/libavfilter; cp ffmpeg-8.1.2/libavfilter/af_astats.c $v/libavfilter/; [ $v = plain ] || (cd $v && command patch -s -p1 --binary --fuzz=0 < "$patch")
	for t in t dump0; do for a in "" ${ASAN:+asan}; do
		cl.exe -nologo -utf-8 -std:c17 -O2 -Zi ${a:+-fsanitize=address} -wd4576 -wd4133 -I. -Iffmpeg-8.1.2 -Iffmpeg-8.1.2/libavfilter -Iffmpeg-8.1.2/compat/atomics/win32 -DHAVE_AV_CONFIG_H -D_USE_MATH_DEFINES -D_CRT_SECURE_NO_WARNINGS \
			-Fo"$v/" -Fd"$v/" -Fe"$v/$t$a.exe" "$(cygpath -w "$here/$t.c")" $v/libavfilter/af_astats.c ffmpeg-8.1.2/lib{avfilter/avfilter,swresample/swresample,avutil/avutil}.lib bcrypt.lib user32.lib ole32.lib advapi32.lib > $v/$t.log 2>&1 || { tail -15 $v/$t.log; exit 1; }
	done; done
done
# apfast를 쓰지 않을 때: 5가지 설정 x 6가지 형식의 모든 항목과 끝날 때의 로그가 패치 전과 같아야 한다
for v in plain patched; do ./$v/dump0.exe > $v/dump0.txt 2>&1; done
[ "$(wc -l < plain/dump0.txt)" -gt 100000 ] && cmp plain/dump0.txt patched/dump0.txt && echo "통과 apfast를 쓰지 않을 때 $(wc -l < plain/dump0.txt)줄이 패치 전과 같음"
for a in "" ${ASAN:+asan}; do echo "== t$a"; ./patched/t$a.exe; done
