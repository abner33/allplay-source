# Sources of the native libraries

The APK contains ten arm64-v8a libraries. `liballplay_core.so` is built from `core/` in this repository.
Eight of the others come unchanged from one build of <https://github.com/abner33/libmpv-android>.
`libavfilter.so` was then rebuilt with one patch, `android/engine/apfast/apfast.patch`.

- Build scripts: commit `185964caf64fc51327b997fbc10e45b83ca5a70b`.
  The only change from its upstream (`jarnedemeulemeester/libmpv-android`, commit `22b12638bfe7e4188665a566b5db96fa7af719f8`)
  is that FFmpeg is configured without `--disable-filters`.
- Build: GitHub Actions run `29754499358`, 2026-07-20, `ubuntu-latest`, artifact `libmpv-release.aar`,
  SHA-256 `4c78e8c3b015f6f2de011adfa6f8448beacfa187e19b412905ded70dff49ce28`. GitHub no longer keeps the artifact or the log.
- Toolchain: Android NDK r29 (29.0.14206865), API level 26.

## Libraries

| File | SHA-256 | Built from |
|---|---|---|
| `libmpv.so` | `e82bf14bdc9381ac36192b73eaf37132352249a43e2509f95a5a2de258863ab3` | mpv, with libplacebo, libass, FreeType, HarfBuzz, FriBidi, Fontconfig, libunibreak, libxml2 and Lua linked in |
| `libavcodec.so` | `306df8116b7999003db0de5b1654bc2355984355348a50a0904d5919b85891dc` | FFmpeg, with dav1d linked in |
| `libavformat.so` | `0e49a8e3005688e76ae8c99f74282baf1ced35f98ca028b14a3bb176ceef7046` | FFmpeg, with Mbed TLS and libxml2 linked in |
| `libavfilter.so` | `7a7ff54b43da83fb36852b92b97a8eb435669d1e8a299a82adf806f07348db14` | FFmpeg with `apfast.patch`, see [REPRODUCE.md](../android/engine/apfast/REPRODUCE.md) |
| `libavutil.so` | `06c23eb9b840ec0069afa05974868fcbf9141a97b0c96cc02883f21a853b4b6b` | FFmpeg |
| `libavdevice.so` | `e6c46d0503af93efbdb1e18e38499dd3c403d64f1da16a8ae186823d0e785df4` | FFmpeg |
| `libswresample.so` | `3394012deaf56455a61f5178105defe4f7f91bc0d15e38e3bdeb4eefd4e0169d` | FFmpeg |
| `libswscale.so` | `cb3a5b03d5a32869addafbfab95f63f927b13bfb911c17f3fa6bcaf5c0a6c4c0` | FFmpeg |
| `libc++_shared.so` | `c4c2fe5cbcb1fba0003a31fc7ab29a9bb12df6cc187ec45a806462540e83d93b` | the copy in NDK r29, after `llvm-strip --strip-unneeded` |

## Source versions

"In the binary" is what the shipped library itself reports.

| Component | Tag | Commit | Source | In the binary |
|---|---|---|---|---|
| mpv | `v0.41.0` | `41f6a645068483470267271e1d09966ca3b9f413` | <https://github.com/mpv-player/mpv> | `mpv v0.41.0` |
| FFmpeg | `n8.1.2` | `38b88335f99e76ed89ff3c93f877fdefce736c13` | <https://github.com/FFmpeg/FFmpeg> | `FFmpeg version n8.1.2` |
| libplacebo | `v7.360.1` | `cee9b076f2c63104ccfd497fa79c39a867293ec4` | <https://code.videolan.org/videolan/libplacebo> (with submodules) | `v7.360.1 (v7.360.1)` |
| libass | `0.17.5` | `4a05d8127f525943ebf45fdc6497c9e665947f0d` | <https://github.com/libass/libass> | `0.17.5-0-g4a05d812…`, full commit |
| FreeType | `VER-2-14-3` | `0a0221a1347e2f1e07c395263540026e9a0aa7c7` | <https://gitlab.freedesktop.org/freetype/freetype> | version constants 2, 14, 3 |
| HarfBuzz | `14.2.1` | `56feae4035bdd48f62ba2b8d8c16232d4d89b3a4` | <https://github.com/harfbuzz/harfbuzz> | `14.2.1` |
| FriBidi | `v1.0.16` | `68162babff4f39c4e2dc164a5e825af93bda9983` | <https://github.com/fribidi/fribidi> | `FriBidi 1.0.16` |
| Fontconfig | `2.18.2` | `a4e25ec391d417e4bca052fbfa5cd7ce5f7fd39e` | <https://gitlab.freedesktop.org/fontconfig/fontconfig> | version constant 21802 |
| libxml2 | `v2.15.3` | `c94eb0210183b9d7cb43f8e7fddc6be55843ef49` | <https://gitlab.gnome.org/GNOME/libxml2> | `21503-GITv2.15.3` |
| Mbed TLS | `v3.6.7` | `068ff080b369adfac81509f9b57b2afabaf82dc5` | <https://github.com/Mbed-TLS/mbedtls> (with submodules) | `Mbed TLS 3.6.7` |
| dav1d | `1.5.4` | `54706fc6bc0cdecab7e9593974a4039cc038fca7` | <https://code.videolan.org/videolan/dav1d> | `1.5.4-0-g54706fc` |
| Lua | 5.2.4 | – | <https://www.lua.org/ftp/lua-5.2.4.tar.gz>, SHA-256 `b9e2e4aad6789b3b63a056d442f7b39f0ecfca3ae0f1fc0ae4e9614401b69f4b` | `Lua 5.2.4` |
| libunibreak | 7.0 | – | <https://github.com/adah1972/libunibreak/releases/download/libunibreak_7_0/libunibreak-7.0.tar.gz>, SHA-256 `8c9a6e121736cd0d5c890ae3ae96f3f4010a19aa040f1dbded833a62a87717d3` | no version; taken from the build script |

The build used the tags. The commits are what those tags pointed to on 2026-12-26.

## Build options

Common: `-Wl,-O1,--icf=safe -Wl,-z,max-page-size=16384`, static dependencies, Meson `buildtype=release`.
No source patches are applied by the fork. The full commands are in its `buildscripts/scripts/`.

| Component | Options |
|---|---|
| FFmpeg | `--arch=aarch64 --cpu=armv8-a --enable-{jni,mediacodec,mbedtls,libdav1d,libxml2} --disable-vulkan --disable-static --enable-shared --enable-{gpl,version3} --disable-{stripping,doc,programs} --disable-{muxers,encoders,devices} --disable-v4l2-m2m` |
| mpv | `--default-library shared -Diconv=disabled -Dlua=enabled -Dlibmpv=true -Dcplayer=false -Dmanpage-build=disabled` |
| libplacebo | `-Dvulkan=disabled -Ddemos=false` |
| libass | `--with-pic --enable-static --disable-shared --enable-libunibreak --enable-fontconfig` |
| HarfBuzz | `-Dtests=disabled -Ddocs=disabled` |
| FriBidi | `-Dtests=false -Ddocs=false` |
| FreeType | defaults |
| Fontconfig | `-D{tests,doc,tools,nls}=disabled -Dxml-backend=libxml2` |
| libxml2 | `-Dminimum=true -D{push,reader,sax1,iso8859x,pattern}=enabled` |
| dav1d | `-Denable_tests=false -Db_lto=true -Dstack_alignment=16` |
| Mbed TLS | `make no_test` |
| Lua | `PLAT=linux MYCFLAGS="-fPIC -Dgetlocaledecpoint()=('.')"` |
| libunibreak | `--with-pic --enable-static --disable-shared` |

The FFmpeg and mpv options above are also stored in the shipped libraries.
The versions of Meson, Ninja and the other tools on the build machine were not recorded.
