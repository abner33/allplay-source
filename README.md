# allplay

A video and music player for Android 8.0 and later (arm64). It plays files with mpv and FFmpeg.

This is the source of the app. It is licensed under the GNU General Public License, version 3 or later. See [LICENSE](LICENSE).
The licenses of the libraries, as shown in the app, are in `android/assets/licenses`.

| Folder | Contents |
|---|---|
| `android` | Java app, resources, build scripts and tests |
| `core` | Rust library: playback, subtitles, playlist, equalizer, music visuals |
| `android/engine/apfast` | the change to FFmpeg and how to build it |
| `docs/ENGINE_SOURCES.md` | exact source versions and build options of every native library |

## Build

The build runs on Windows. It needs:

- Android SDK platform 36, build-tools 36.0.0 and NDK 27.0.12077973 in `%LOCALAPPDATA%\Android\Sdk`
- JDK 17, Python 3.11 or later
- Rust with the `aarch64-linux-android` target

### 1. Native libraries

Put these files in `android/libs/aar/jni/arm64-v8a`:
`libavcodec.so libavdevice.so libavfilter.so libavformat.so libavutil.so libc++_shared.so libmpv.so libswresample.so libswscale.so`.

The files used in the published app are attached to the GitHub Release of this repository. Take eight of them from `jni/arm64-v8a` in
`libmpv-release.aar` (an AAR is a zip file) and use the separate `libavfilter.so` in place of the one in the AAR.
The release also has copies of all the library sources and `SHA256SUMS`.

To build them from source on Linux:

1. Clone <https://github.com/abner33/libmpv-android> at commit `185964caf64fc51327b997fbc10e45b83ca5a70b`.
2. Copy `android/engine/apfast/apfast.patch` to `buildscripts/patches/ffmpeg/apfast.patch` in that clone.
3. In `buildscripts`, run `./download.sh`, `./patch.sh` and `./build.sh --arch arm64`.
4. Take the libraries from `jni/arm64-v8a` in `libmpv/build/outputs/aar/libmpv-release.aar`.

`android/build_apk.ps1` and `android/tests/check_apks.py` compare the SHA-256 of `libavfilter.so` with the file in the
published app. Your own build can have a different hash. If so, replace the value in both files.

`android/engine/apfast/REPRODUCE.md` describes how the published `libavfilter.so` itself was made.

### 2. App

```powershell
.\android\build_apk.ps1              # APK signed with a local debug key, in android\out
.\android\build_apk.ps1 -Regression  # test APK, installs next to the app as dev.abner.allplay.test
```

The debug key is created on the first build. This APK has the package name `dev.abner.allplay`, so it installs next to the app from Google Play (`com.mills.allplay`).

For a signed bundle, run `.\android\build_apk.ps1 -Release -PackageId <your.package.name> -SigningProperties <file>`.
The file is outside the repository and has one `name=value` per line: `storeFile`, `keyAlias`, `storePassword`, `keyPassword`.
The script accepts only the upload key of the published app. To use your own key, put the SHA-256 of its certificate in `UPLOAD_SHA256` in
`android/release.py`, or add `-AllowTestKey`.
This mode also needs bundletool 1.18.1 and its dependencies in the local Gradle cache.

## Tests

`cargo test` in `core` runs on Windows. Put the folder with `libmpv-2.dll` (mpv 0.41) on `PATH`, set `MPV` to the path of `mpv.com`, and install Node.js.
`android/tests/*_pc.py` run without a phone. Run them from the root folder after building the app. `video_frames_pc.py` needs `LIBMPV` set to the path of `libmpv-2.dll`.

The sounds, pictures and subtitles in `core/tests` were made for these tests. They contain only tones, plain colors and test sentences.
