# allplay Android 엔진 재빌드 (필터 활성 libmpv)

2026-07-21. 오디오 시각화·EQ가 mpv lavfi 필터를 요구하는데, 기존 번들 libmpv는 FFmpeg가
`--disable-filters`로 빌드돼 필터가 전무했다(libavfilter.so 141KB 스텁). 필터 활성 재빌드로 교체.

## 재빌드 방법 (재현용)
1. 포크: https://github.com/abner33/libmpv-android (upstream: jarnedemeulemeester/libmpv-android)
2. 수정 한 줄 — `buildscripts/scripts/ffmpeg.sh`:
   `--disable-{muxers,encoders,devices,filters}` → `--disable-{muxers,encoders,devices}` (filters만 제거)
3. main push → GitHub Actions `build.yaml` 자동 빌드(포크 Actions는 최초 1회 활성화 필요 — API PUT 또는 웹 버튼)
4. 아티팩트 `libmpv-release.aar` 회수 → arm64-v8a .so 10종을 `android/libs/aar/jni/arm64-v8a/`에 덮어씀
   (MPVLib classes.jar API는 upstream과 동일 — 교체 불필요, javap 대조 확인함)

## 검증 (교체 전)
- libavfilter.so: 141KB 스텁 → **4.1MB** 풀빌드
- 필터 문자열 존재: showwaves·showcqt·showspectrum·equalizer·anequalizer·superequalizer·firequalizer·lowpass·highpass·bandpass·asplit·vstack·volume — **전부 ✓**
- 기존 스텁 백업: `android/libs/aar/jni/arm64-v8a_stub_backup/`

## 검증 (교체 후, S25)
- mpv v0.41.0 정상, HW 디코드(mediacodec), Shader-based GPU Renderer — 기존 재생 무회귀
- APK 12.2MB → 14.0MB (필터 포함)

## 주의
- `android/libs/`는 .gitignore 대상(바이너리) — 이 문서가 재빌드 정본. AAR은 Actions 아티팩트로 재생성 가능.
- 엔진 .so 전체가 교체됐으므로 시각화·EQ 외에도 기존 재생/디코드/오디오 경로 전면 회귀 검증 필요.

## v2 음악 신호 추출

[apfast 빌드와 대조 시험](../android/engine/apfast/REPRODUCE.md)에 따라 패치를 적용한 libavfilter.so를 android/libs/aar/jni/arm64-v8a/에 둔다. APK 빌드와 검사에서 확인하는 SHA-256은 `7a7ff54b43da83fb36852b92b97a8eb435669d1e8a299a82adf806f07348db14`이다. 바이너리와 원본 소스 압축 파일은 저장소에 포함하지 않는다. 앱을 배포할 때는 변경한 소스와 빌드 자료도 함께 제공한다.
