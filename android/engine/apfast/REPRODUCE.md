# libavfilter.so(apfast) 다시 만들기

바꾸는 파일은 `android/libs/aar/jni/arm64-v8a/libavfilter.so` 하나다. FFmpeg 8.1.2에 `apfast.patch`만 더했고 나머지는 지금 쓰는 `libmpv-release.aar`의 빌드와 같다. 소스와 NDK 압축 파일은 넣지 않고 주소와 해시만 적는다.

| 파일 | SHA-256 | 크기 |
|---|---|---:|
| 새 `libavfilter.so` | `7a7ff54b43da83fb36852b92b97a8eb435669d1e8a299a82adf806f07348db14` | 4,278,904 |
| 원래 `libavfilter.so` | `04dea9c62ee0be341934fec9037608b56c54a15c827de1447e8f1ad3a9a0698d` | 4,276,216 |
| 패치 없이 같은 방법으로 만든 것(확인용) | `ada110ff94586e470fe2a074e41a38c6421280da8fb6108ad579dfd17c7fc438` | 4,276,376 |

## 준비물

- **FFmpeg 8.1.2**: https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz
  - SHA-256 `464beb5e7bf0c311e68b45ae2f04e9cc2af88851abb4082231742a74d97b524c`
  - 서명: 같은 주소에 `.asc`를 붙인 파일. 열쇠 지문 `FCF986EA15E6E293A5644F10B4322F04D67658D8`(https://ffmpeg.org/ffmpeg-devel.asc)로 확인했다.
- **Android NDK r29(29.0.14206865), Windows**: https://dl.google.com/android/repository/android-ndk-r29-windows.zip
  - 833,850,862바이트, SHA-1 `ab3bb30fbb9e6903666d60c55d11e78b04e07472`
  - SHA-1의 출처는 두 곳이다. https://github.com/android/ndk/wiki 의 Unsupported Downloads, https://dl.google.com/android/repository/repository2-3.xml
  - 받은 파일에서 직접 계산한 SHA-256 `4f83a1a87ea0d33ae2b43812ce27b768be949bc78acf90b955134d19e3068f1c`
  - 아무 폴더에나 풀면 된다. 시스템 설치, SDK 폴더, PATH는 바꾸지 않는다.
- **원래 AAR의 arm64-v8a 폴더**: 링크할 때 필요하다. 다시 만드는 방법은 `docs/engine-rebuild.md`에 있다.
- Git Bash와 Python 3.11.4 이상(3.11.9로 확인).

## 만들기

```bash
bash build.sh <빈 작업 폴더> <ffmpeg-8.1.2.tar.xz> <NDK 폴더> <원래 arm64-v8a 폴더> apfast.patch
```

결과는 `<작업 폴더>/out/libavfilter.so`다. 소스와 원래 `libavfilter.so`의 해시가 다르면 멈춘다. 8코어 PC에서 세 개를 동시에 돌렸을 때 8분 38초 걸렸고, 대부분 configure 시간이다. 마지막 인자를 빼면 패치 없는 확인용 파일이 나온다.

## 확인하기

```bash
export PATH=<NDK 폴더>/toolchains/llvm/prebuilt/windows-x86_64/bin:$PATH
python -I compare.py  <원래 libavfilter.so> <새 libavfilter.so>             # 필터, 심볼, 라이브러리, 정렬, API 수준, 크기
python -I sections.py <원래 libavfilter.so> <패치 없이 만든 libavfilter.so>   # .comment와 .shstrtab의 위치 말고는 모두 같아야 한다
ASAN=1 bash test/run.sh <빈 폴더> <ffmpeg-8.1.2.tar.xz> <NDK 폴더> apfast.patch  # PC 동작 시험, Visual Studio 2022 Build Tools 필요
```

패치 없이 만든 파일이 원래 것과 같은지를 먼저 본다. 같으면 설정과 도구가 맞은 것이다.

## 원래 빌드와 맞추지 못한 것

원래 빌드는 GitHub Actions의 Linux에서 돌았다. 아래 차이가 남지만, 패치 없이 만든 파일에서 실행 때 메모리에 올라가는 구역이 모두 원래와 바이트까지 같으므로 `libavfilter.so`에는 영향이 없다.

| 다른 점 | 이유 | 결과에 준 영향 |
|---|---|---|
| Windows용 NDK r29 | 이 PC에서 만들기 위해 | `.comment`에 컴파일러 이름 한 줄이 더 붙어 160바이트 커진다. 실행 때 읽지 않는 구역이다 |
| dav1d, libxml2, mbedTLS 대신 빈 라이브러리 | configure가 같은 설정을 만들게 하기 위해. libavfilter는 셋을 쓰지 않는다 | 없음 |
| git 태그 대신 배포 압축 파일 | 주소와 해시로 고정하기 위해. `VERSION`을 `n8.1.2`로 바꿔 버전 글자를 맞춘다 | 없음 |
| 다른 FFmpeg 라이브러리는 만들지 않고 원래 .so에 링크 | 바꾸는 파일이 하나라서 | 없음 |
| 링크 명령을 make가 아니라 bash에서 실행 | Windows의 명령 길이 한계 | 없음. 줄은 make가 만든 그대로다 |

configure에 준 인자는 원래 파일에 들어 있는 글자와 똑같다. `/home/runner/...` 경로도 그대로 두었으며 이 PC에는 없는 폴더라 아무것도 읽지 않는다.

## 배포할 때

FFmpeg를 GPL v3로 켠 빌드다. 앱을 다른 사람에게 줄 때는 고친 소스를 받을 방법도 함께 줘야 하므로 이 패치와 문서를 저장소에 남긴다.
