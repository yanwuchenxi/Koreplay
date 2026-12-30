#!/bin/bash
# YanPlay 自编译 libmpv（替换 midasvo 裁剪版 AAR 的 native 库）。
#
# 为什么自编译：midasvo libmpv 1.5.1 的 libavfilter 被裁剪到仅
# abuffer/abuffersink/aresample，dynaudnorm/loudnorm/firequalizer 等 lavfi
# 音效滤镜不存在，MPV 内核音效做不了。本脚本基于 mpv-android 官方
# buildscripts（其 ffmpeg 配置不裁滤镜），锁定与现版一致的组件版本：
#   mpv v0.42.0 / FFmpeg n9.1 / libplacebo v7.387.0 / libass 0.17.5 /
#   dav1d 1.5.3 / NDK r30（mpv-android depinfo 要求）
# 增强项：
#   - FFmpeg 全量滤镜（lavfi 音效：dynaudnorm/loudnorm/firequalizer/
#     sofalizer/stereowiden 等），encoders/muxers 仍按 mpv-android 裁剪
#   - libsoxr 高质量重采样、libmysofa（sofalizer 空间音频）
#   - libplacebo Vulkan（gpu-next 可选 Vulkan 渲染；失败自动回退 GLES，
#     构建日志与 BUILD-INFO.txt 明示，不静默）
# 产物（$OUT_DIR/<abi>/）：libmpv.so + ffmpeg 七库 + libc++_shared.so，
# SONAME/DT_NEEDED 已用 patchelf 归一为无版本后缀名，与旧 AAR 同名，
# player/build.gradle 的等长改名补丁可直接复用；jdtech Java/JNI 层
# （classes.jar + libplayer.so）仍取自 AAR，client API 稳定兼容。
#
# 环境：ubuntu + JDK + Android SDK（ANDROID_HOME，含 sdkmanager）。
# 本地与 GitHub Actions 共用；Actions 里结果按本目录哈希缓存。
set -euo pipefail
trap 'echo "!!! build-libmpv 失败 line=$LINENO cmd=$BASH_COMMAND" >&2' ERR

OUT_DIR="${OUT_DIR:-$PWD/build/libmpv-out}"
WORK_DIR="${WORK_DIR:-$PWD/build/libmpv-work}"
MPV_ANDROID_COMMIT="3ea7bc3f94c75d239fbb1d34baad031e5b498cf6"
NDK_VERSION="30.0.16248370"
mkdir -p "$OUT_DIR" "$WORK_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
WORK_DIR="$(cd "$WORK_DIR" && pwd)"
cd "$WORK_DIR"

echo "==> [1/6] 工具链检查"
for tool in git wget unzip patchelf meson ninja nasm pkg-config autoconf gperf python3; do
	command -v "$tool" >/dev/null || { echo "缺工具: $tool" >&2; exit 1; }
done
: "${ANDROID_HOME:?需要 ANDROID_HOME（Android SDK 根目录）}"
if [ ! -d "$ANDROID_HOME/ndk/$NDK_VERSION" ]; then
	echo "==> 安装 NDK $NDK_VERSION"
	yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" "ndk;$NDK_VERSION" >/dev/null
fi
NDK_DIR="$ANDROID_HOME/ndk/$NDK_VERSION"
echo "NDK: $NDK_DIR"

echo "==> [2/6] 拉取 mpv-android buildscripts（锁定 $MPV_ANDROID_COMMIT）"
# 缓存恢复可能只有 prefix/_build 子目录而无 .git，clone 会因目录非空失败；
# 原地 init+fetch 保留缓存内容
if [ ! -d mpv-android/.git ]; then
	mkdir -p mpv-android
	git -C mpv-android init -q
	git -C mpv-android remote add origin https://github.com/mpv-android/mpv-android.git 2>/dev/null || \
		git -C mpv-android remote set-url origin https://github.com/mpv-android/mpv-android.git
fi
cd mpv-android
git fetch -q origin "$MPV_ANDROID_COMMIT"
git checkout -q -f "$MPV_ANDROID_COMMIT"
cd buildscripts

# SDK/NDK 软链到 buildscripts 期望的位置，免 download-sdk 全量下载
mkdir -p sdk/bin
ln -sfn "$ANDROID_HOME" sdk/android-sdk-linux
ln -sfn "$NDK_DIR" sdk/android-ndk-r30
if [ ! -x sdk/bin/gas-preprocessor.pl ]; then
	wget -q https://github.com/FFmpeg/gas-preprocessor/raw/master/gas-preprocessor.pl \
		-O sdk/bin/gas-preprocessor.pl
	chmod +x sdk/bin/gas-preprocessor.pl
fi

echo "==> [3/6] 下载依赖源码并锁定版本"
IN_CI=1 ./include/download-deps.sh
pin() { # pin <dir> <tag> <url>
	if [ ! -d "deps/$1/.git" ]; then
		mkdir -p "deps/$1"
		git -C "deps/$1" init -q
		git -C "deps/$1" remote add origin "$3" 2>/dev/null || git -C "deps/$1" remote set-url origin "$3"
	fi
	git -C "deps/$1" fetch -q --depth 1 origin "refs/tags/$2" 2>/dev/null || git -C "deps/$1" fetch -q origin --tags
	git -C "deps/$1" checkout -q -f "$2"
	echo "pin $1 -> $2 ($(git -C "deps/$1" rev-parse --short HEAD))"
}
pin mpv v0.42.0 https://github.com/mpv-player/mpv.git
pin libplacebo v7.387.0 https://github.com/haasn/libplacebo.git
git -C deps/libplacebo submodule update -q --init 3rdparty/Vulkan-Headers 3rdparty/glad 3rdparty/jinja 3rdparty/markupsafe 3rdparty/fast_float || true
if [ ! -f deps/libplacebo/3rdparty/Vulkan-Headers/include/vulkan/vulkan_core.h ]; then
	rm -rf deps/libplacebo/3rdparty/Vulkan-Headers
	git clone -q --depth 1 -b v1.4.328 https://github.com/KhronosGroup/Vulkan-Headers.git \
		deps/libplacebo/3rdparty/Vulkan-Headers
fi
echo "Vulkan-Headers: $(ls deps/libplacebo/3rdparty/Vulkan-Headers/include/vulkan/vulkan_core.h)"
# libplacebo 的 glslang find_library 没带 dirs（SPIRV 带了），非系统 prefix
# 下必找不到 libglslang.a；给它补上 vulkan_lib_dirs
python3 - <<'PYEOF'
p = 'deps/libplacebo/src/glsl/meson.build'
s = open(p).read()
old = "cxx.find_library('glslang', required: required, static: static)"
new = "cxx.find_library('glslang', required: required, static: static, dirs: vulkan_lib_dirs)"
if old in s:
    open(p, 'w').write(s.replace(old, new))
    print('libplacebo glslang find_library patched')
PYEOF
pin libass 0.17.5 https://github.com/libass/libass.git
pin dav1d 1.5.3 https://github.com/videolan/dav1d.git
# ffmpeg 已由 IN_CI=1 锁定 n9.1
echo "ffmpeg: $(git -C deps/ffmpeg describe --tags 2>/dev/null || git -C deps/ffmpeg rev-parse --short HEAD)"

echo "==> [4/6] 应用 YanPlay 增强补丁（soxr/mysofa/vulkan/全滤镜确认）"
# --- 额外依赖源码：libsoxr、libmysofa、Vulkan 头文件与 glslang（libplacebo Vulkan 用）
cd deps
[ -d soxr ] || git clone -q --depth 1 -b 0.1.3 https://github.com/chirlu/soxr.git soxr
[ -d libmysofa ] || git clone -q --depth 1 -b v1.3.4 https://github.com/hoene/libmysofa.git libmysofa
[ -d vulkan-headers ] || git clone -q --depth 1 -b v1.4.328 https://github.com/KhronosGroup/Vulkan-Headers.git vulkan-headers
[ -d glslang ] || git clone -q --depth 1 -b 16.0.0 https://github.com/KhronosGroup/glslang.git glslang
cd ..

# --- 构建脚本：soxr / libmysofa / glslang（cmake + NDK toolchain，静态）
cat > scripts/soxr.sh <<'EOS'
#!/bin/bash -e
. ../../include/path.sh
if [ "$1" == "clean" ]; then rm -rf _build$ndk_suffix; exit 0; fi
cmake -S . -B _build$ndk_suffix \
	-DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="${ANDROID_ABI:?}" -DANDROID_PLATFORM=android-23 \
	-DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTS=OFF \
	-DWITH_OPENMP=OFF -DCMAKE_INSTALL_PREFIX="$prefix_dir" \
	-DCMAKE_INSTALL_LIBDIR=lib
cmake --build _build$ndk_suffix -j$cores
cmake --install _build$ndk_suffix
EOS
cat > scripts/libmysofa.sh <<'EOS'
#!/bin/bash -e
. ../../include/path.sh
if [ "$1" == "clean" ]; then rm -rf _build$ndk_suffix; exit 0; fi
cmake -S . -B _build$ndk_suffix \
	-DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="${ANDROID_ABI:?}" -DANDROID_PLATFORM=android-23 \
	-DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTS=OFF \
	-DCMAKE_INSTALL_PREFIX="$prefix_dir" -DCMAKE_INSTALL_LIBDIR=lib
cmake --build _build$ndk_suffix -j$cores
cmake --install _build$ndk_suffix
EOS
cat > scripts/glslang.sh <<'EOS'
#!/bin/bash -e
. ../../include/path.sh
if [ "$1" == "clean" ]; then rm -rf _build$ndk_suffix; exit 0; fi
# libplacebo Vulkan 需要 glslang 做 GLSL->SPIR-V；静态链接进 libmpv
cmake -S . -B _build$ndk_suffix \
	-DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="${ANDROID_ABI:?}" -DANDROID_PLATFORM=android-23 \
	-DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
	-DENABLE_GLSLANG_BINARIES=OFF -DENABLE_HLSL=OFF -DENABLE_OPT=OFF \
	-DCMAKE_INSTALL_PREFIX="$prefix_dir" -DCMAKE_INSTALL_LIBDIR=lib
cmake --build _build$ndk_suffix -j$cores
cmake --install _build$ndk_suffix
echo "!!! glslang libs lib: $(ls "$prefix_dir/lib" 2>/dev/null | grep -iE 'glslang|spirv|machine|osdep|generic|ogl' | tr '\n' ' ')"
echo "!!! glslang libs lib64: $(ls "$prefix_dir/lib64" 2>/dev/null | grep -iE 'glslang|spirv|machine|osdep|generic|ogl' | tr '\n' ' ')"
# 若装到 lib64，搬回 lib（meson find_library 只看 vulkan-sdk/lib）
if [ -d "$prefix_dir/lib64" ]; then cp -a "$prefix_dir/lib64/." "$prefix_dir/lib/" 2>/dev/null || true; fi
# Vulkan 头文件直接铺进 prefix（header-only）
cp -r ../vulkan-headers/include/vulkan "$prefix_dir/include/"
cp -r ../vulkan-headers/include/vk_video "$prefix_dir/include/" 2>/dev/null || true
# vulkan.pc：只给头文件（-lvulkan 由 libplacebo.sh 经 libplacebo.pc
# 链入，stub 取 NDK sysroot API24 目录；见 libplacebo.sh 注释）
mkdir -p "$prefix_dir/lib/pkgconfig"
cat > "$prefix_dir/lib/pkgconfig/vulkan.pc" <<'PC'
prefix=/usr/local
Name: vulkan
Description: Vulkan headers (loader dlopened at runtime)
Version: 1.4.328
Cflags: -I${prefix}/include
PC
EOS
chmod +x scripts/soxr.sh scripts/libmysofa.sh scripts/glslang.sh

# --- depinfo：把新依赖挂进依赖树（ffmpeg 依赖 soxr/mysofa，libplacebo 依赖 glslang）
python3 - <<'PY'
import re
p = 'include/depinfo.sh'
s = open(p).read()
if 'dep_soxr' not in s:
    s = s.replace('dep_ffmpeg=(mbedtls dav1d libxml2)',
                  'dep_soxr=()\ndep_libmysofa=()\ndep_glslang=()\n'
                  'dep_ffmpeg=(mbedtls dav1d libxml2 soxr libmysofa)')
    s = s.replace('dep_libplacebo=()', 'dep_libplacebo=(glslang)')
    open(p, 'w').write(s)
print('depinfo patched')
PY

# --- ffmpeg.sh：启用 soxr/mysofa；滤镜保持全量（上游本就不裁，显式断言防上游改配置）
python3 - <<'PY'
p = 'scripts/ffmpeg.sh'
s = open(p).read()
if 'libsoxr' not in s:
    s = s.replace('--enable-{jni,mediacodec,mbedtls,libdav1d,libxml2} --disable-vulkan',
                  '--enable-{jni,mediacodec,mbedtls,libdav1d,libxml2,libsoxr,libmysofa} --disable-vulkan')
    # 静态 soxr/mysofa 的链接依赖（m/z）经 pkg-config 传递不全时兜底
    s = s.replace('--extra-ldflags="-L$prefix_dir/lib"',
                  '--extra-ldflags="-L$prefix_dir/lib" --extra-libs="-lm -lz"')
    open(p, 'w').write(s)
assert '--disable-filters' not in s, '上游开始裁滤镜了，停下来检查'
print('ffmpeg.sh patched: full filters + soxr + mysofa')
PY

# --- libplacebo.sh：尝试启用 Vulkan，失败由外层回退 GLES 重编
cat > scripts/libplacebo.sh <<'EOS'
#!/bin/bash -e
. ../../include/path.sh
build=_build$ndk_suffix
if [ "$1" == "clean" ]; then rm -rf $build; exit 0; fi
unset CC CXX
vulkan_opt=disabled
glslang_opt=disabled
if [ "${YANPLAY_VULKAN:-1}" == "1" ]; then vulkan_opt=enabled; glslang_opt=enabled; fi
rm -rf $build
# glslang 靠 cxx.find_library('SPIRV', dirs=vulkan-sdk/lib) 找，头文件靠
# 编译器 include 路径：显式给 prefix，否则 Vulkan 构建必失败回退 GLES
# cross 编译 meson 不吃 CFLAGS 环境变量，把 prefix include/lib 写进 crossfile 副本
# c_args 等必须在 [built-in options] 段内（追加到文件尾会落进
# [host_machine] 段，meson 直接 AssertionError，实测踩过）
python3 - "$prefix_dir" <<'PYEOF'
import sys
prefix = sys.argv[1]
src = open(prefix + '/crossfile.txt').read()
extra = ("c_args = ['-I%s/include']\n"
         "cpp_args = ['-I%s/include']\n"
         "c_link_args = ['-L%s/lib']\n"
         "cpp_link_args = ['-L%s/lib']\n") % (prefix, prefix, prefix, prefix)
src = src.replace("prefix = '/usr/local'\n", "prefix = '/usr/local'\n" + extra)
open(prefix + '/crossfile-placebo.txt', 'w').write(src)
PYEOF
export LIBRARY_PATH="$prefix_dir/lib${LIBRARY_PATH:+:$LIBRARY_PATH}"
# vk-proc-addr 必须开：关时 libplacebo 直调 vkEnumeratePhysicalDevices/
# vkGetPhysicalDeviceProperties2/QueueFamilyProperties2 等符号，mpv 的
# androidvk 上下文也直调 vkCreateAndroidSurfaceKHR；不链 libvulkan.so
# 时这些符号未定义，BIND_NOW 加载 libmpv.so 直接 UnsatisfiedLinkError
# （1.0.15 真机实测）。开后 placebo 只直链 vkGetInstanceProcAddr，
# 其余走 proc addr；再把 NDK sysroot 的 libvulkan.so stub（API24+，
# minSdk 26 可用）铺进 prefix 并经 libplacebo.pc 链入 libmpv，
# DT_NEEDED 带上 libvulkan.so，运行时由系统 loader 提供符号。
vk_proc_opt=disabled
extra_libs="-lc++"
if [ "$vulkan_opt" == "enabled" ]; then
	vk_proc_opt=enabled
	toolchain=$(echo "$ANDROID_NDK_ROOT"/toolchains/llvm/prebuilt/*)
	cp "$toolchain/sysroot/usr/lib/$ndk_triple/24/libvulkan.so" "$prefix_dir/lib/"
	extra_libs="-lc++ -lvulkan"
fi
meson setup $build --cross-file "$prefix_dir"/crossfile-placebo.txt \
	-Dvulkan=$vulkan_opt -Dglslang=$glslang_opt -Ddemos=false \
	-Dvk-proc-addr=$vk_proc_opt -Dvulkan-sdk="$prefix_dir"
ninja -C $build -j$cores
DESTDIR="$prefix_dir" ninja -C $build install
${SED:-sed} "/^Libs:/ s|\$| $extra_libs|" "$prefix_dir/lib/pkgconfig/libplacebo.pc" -i
EOS
chmod +x scripts/libplacebo.sh

# ANDROID_ABI 供 cmake 脚本用，按 arch 注入 buildall 环境
# （buildall.sh 不认识它，子脚本从环境继承）
echo "==> [5/6] 双 ABI 编译（arm64 + armv7）"
build_arch() {
	local arch="$1" abi="$2"
	echo "--- arch=$arch abi=$abi ---"
	ANDROID_ABI="$abi" ./buildall.sh --arch "$arch" mpv || {
		if [ "${YANPLAY_VULKAN:-1}" == "1" ]; then
			echo "!!! Vulkan 构建失败，回退 GLES 重编 libplacebo+mpv（$arch）" >&2
			for log in "deps/libplacebo/_build_$arch/meson-logs/meson-log.txt" \
					"deps/mpv/_build_$arch/meson-logs/meson-log.txt"; do
				[ -f "$log" ] && grep -iE 'error|not found|FAILED' "$log" | tail -n 5 | \
					sed 's/^/!!! vkdiag: /' >&2 || true
			done
			echo "vulkan_fallback_$arch=1" >> "$OUT_DIR/BUILD-INFO.txt"
			# 清掉 libplacebo/mpv 构建目录与 prefix 产物后以 GLES 重编
			rm -rf "deps/libplacebo/_build_$arch" "deps/mpv/_build_$arch"
			ANDROID_ABI="$abi" YANPLAY_VULKAN=0 ./buildall.sh --arch "$arch" mpv
		else
			return 1
		fi
	}
}
: > "$OUT_DIR/BUILD-INFO.txt"
{
	echo "mpv=v0.42.0 ffmpeg=n9.1 libplacebo=v7.387.0 libass=0.17.5 dav1d=1.5.3"
	echo "mpv-android=$MPV_ANDROID_COMMIT ndk=$NDK_VERSION"
	echo "extras=soxr-0.1.3,libmysofa-1.3.4,glslang-16.0.0,vulkan-headers-1.4.328"
} >> "$OUT_DIR/BUILD-INFO.txt"
build_arch arm64 arm64-v8a
build_arch armv7l armeabi-v7a

echo "==> [6/6] 收集产物、SONAME 归一、滤镜探针"
STRIP="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
READELF="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
collect() {
	local arch="$1" abi="$2"
	local prefix="prefix/$arch"
	local dest="$OUT_DIR/$abi"
	mkdir -p "$dest"
	local libs=(libmpv libavcodec libavdevice libavfilter libavformat libavutil libswresample libswscale)
	for lib in "${libs[@]}"; do
		# prefix 里是版本名（libavcodec.so.63）或无版本名，取实体文件
		local src
		src="$(ls "$prefix/lib/$lib.so"* 2>/dev/null | grep -v '\.so\..*\.' | sort | tail -1 || true)"
		[ -n "$src" ] || src="$(ls "$prefix/lib/$lib.so"* | head -1)"
		cp -L "$src" "$dest/$lib.so"
	done
	# libc++_shared 取构建所用 NDK 的版本，与 libmpv 的 C++ ABI 对齐
	cp "$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$3/libc++_shared.so" "$dest/"
	# SONAME 与 DT_NEEDED 归一：libavcodec.so.63 -> libavcodec.so 等
	for f in "$dest"/*.so; do
		patchelf --set-soname "$(basename "$f")" "$f"
		"$READELF" -d "$f" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' | while read -r need; do
			case "$need" in
				libav*.so.*|libsw*.so.*|libmpv.so.*)
					patchelf --replace-needed "$need" "${need%%.so.*}.so" "$f" ;;
			esac
		done
		"$STRIP" --strip-unneeded "$f"
	done
	echo "--- $abi ---"
	ls -la "$dest"
	# 滤镜探针：音效滤镜必须在 libavfilter 里，缺一个就失败（这正是自编译的目的）
	# 注意 pipefail + grep -q 早退会让 strings 吃 SIGPIPE 误判缺失，
	# 先落临时文件再 grep（release 实测踩过，standalone 侥幸通过）
	strings -n 3 "$dest/libavfilter.so" > "$dest/.avfilter-strings.txt"
	for filter in dynaudnorm loudnorm firequalizer sofalizer stereowiden \
			acompressor equalizer bass treble pan; do
		if ! grep -qx "$filter" "$dest/.avfilter-strings.txt"; then
			echo "!!! libavfilter 缺滤镜 $filter（$abi）" >&2
			exit 1
		fi
	done
	rm -f "$dest/.avfilter-strings.txt"
	echo "滤镜探针通过: dynaudnorm/loudnorm/firequalizer/sofalizer/stereowiden/... ($abi)"
	strings "$dest/libmpv.so" > "$dest/.mpv-strings.txt"
	if grep -q "vkCreateInstance" "$dest/.mpv-strings.txt"; then
		echo "vulkan_$abi=present" >> "$OUT_DIR/BUILD-INFO.txt"
	else
		echo "vulkan_$abi=absent" >> "$OUT_DIR/BUILD-INFO.txt"
	fi
	rm -f "$dest/.mpv-strings.txt"
	# Vulkan 符号探针：libmpv 未定义 vk* 符号必须有 DT_NEEDED libvulkan.so
	# 兜底，否则 BIND_NOW 加载即 UnsatisfiedLinkError（1.0.15 真机实测）
	NM="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
	"$NM" -D --undefined-only "$dest/libmpv.so" > "$dest/.mpv-undef.txt" || true
	vk_undef=$(grep -cE ' vk[A-Z]' "$dest/.mpv-undef.txt" || true)
	rm -f "$dest/.mpv-undef.txt"
	echo "vk_undef_$abi=$vk_undef" >> "$OUT_DIR/BUILD-INFO.txt"
	if [ "$vk_undef" -gt 0 ] && ! "$READELF" -d "$dest/libmpv.so" | grep -q 'libvulkan\.so'; then
		echo "!!! libmpv 有 $vk_undef 个未定义 vk 符号但未链 libvulkan.so（$abi）" >&2
		exit 1
	fi
	"$READELF" -d "$dest/libmpv.so" | grep -E 'NEEDED|SONAME' || true
	echo "collect 完成 $abi"
}
collect arm64 arm64-v8a aarch64-linux-android
collect armv7l armeabi-v7a arm-linux-androideabi
cat "$OUT_DIR/BUILD-INFO.txt"
echo "==> 完成: $OUT_DIR"
