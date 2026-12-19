# glesbench4Android

A self-contained OpenGL ES benchmark / profiling tool for Android. It is written in pure Java using `EGL14` + `GLES20/GLES30`, with no third-party libraries, no network access, and no UI beyond a full-screen `SurfaceView`.

It is designed to measure frame pacing, GPU fill-rate, draw-call submission, texture upload, offscreen rendering, GLES3 instancing, and higher-level engine-like workloads (`load`, `gameplay`, `streaming`, `coastline`), while logging detailed frame-time statistics to logcat.

## Download

Prebuilt APKs are attached to [GitHub Releases](../../releases):

- `p0glesbench.apk` — x86_64 / default package `com.p0.glesbench`
- `p0glesbench-arm64.apk` — contains `lib/arm64-v8a/libp0arch.so`, package `com.p0.glesbench.arm64`; useful for testing arm64 translation (e.g. `libndk_translation`) on x86_64 devices/emulators.

APKs are signed with a local debug key for testing; do not use them for production distribution.

## Install and run

```sh
# x86_64 / default APK
adb install -r p0glesbench.apk
adb shell am start -n com.p0.glesbench/.MainActivity --ei seconds 30 --es scene mesh

# arm64 APK (note the activity class name stays com.p0.glesbench.MainActivity)
adb install -r p0glesbench-arm64.apk
adb shell am start -n com.p0.glesbench.arm64/com.p0.glesbench.MainActivity --ei seconds 30 --es scene fill
```

Press Back to exit. The benchmark keeps the screen on while running and runs for `seconds` (default 30; `0` runs until Back/kill).

### Intent extras

| Extra | Default | Meaning |
| --- | --- | --- |
| `scene` | `mesh` | Scene name (see table below). |
| `seconds` | `30` | Run time in seconds; `0` = run until Back/kill. For `engine-bench`/`scene-bench`, this is the total or per-scene duration depending on `sceneseconds`. |
| `interval` | `1` | `eglSwapInterval`: `1` = vsync, `0` = uncapped (throughput measurement). |
| `passes` | `8` | Fragment fill passes for `fill` / `mix`. |
| `quads` | `128` | Textured quads for `draws` / `mix`. |
| `cubes` | `48` | Rotating cubes for `mesh` / `mix`. |
| `texsize` | `512` | Texture edge length for `tex` (`1024` = 4 MB/frame, `2048` = 16 MB/frame). |
| `slowms` | `25` | Log per-frame `FRAME` lines for frames at or above this duration (set `100000` to suppress). |
| `verbose` | `0` | `1` = log every frame. |
| `tag` | empty | Free-form tag appended to log lines. |
| `items` | `0` | Per-frame object/draw count for benchmark scenes; `0` = scene default. |
| `intensity` | `100` | Global workload multiplier in percent (`25..800`) for benchmark scenes. |
| `uploads` | `96` | Small texture uploads per frame (`small-upload` / `streaming`). |
| `uploadsize` | `32` | Small upload sub-rect edge (`4..256`). |
| `bufupdates` | `32` | `glBufferSubData` calls per frame (`small-upload` / `streaming`). |
| `syncmode` | `0` | `paced-swap`: `0` none, `1` `glFinish`, `2` `readPixels`, `3` fence wait. |
| `seed` | `1234` | Deterministic scene layout seed. |
| `verify` | `-1` | `-1` auto, `0` off, `1` on (`glReadPixels` correctness check). |
| `sceneseconds` | `0` | `scene-bench`: per-scene seconds; `0` = split `seconds`. |
| `streamms` | `1000` | `engine-bench` streaming chunk interval in ms. |

### Scenes

| Scene | Purpose |
| --- | --- |
| `clear` | Clear + swap only; measures present/composition path. |
| `fill` | Full-screen noise fragment shader × `passes`; measures fill rate. |
| `draws` | `quads` textured quads with individual draw calls; measures submission overhead. |
| `mesh` | `cubes` rotating textured cubes with depth test; typical 3D workload. |
| `mix` | `passes` fill passes + `quads` quads + `cubes` cubes per frame. |
| `tex` | Uploads a `texsize×texsize` RGBA texture each frame and draws a fullscreen quad. |
| `fbo` | Renders `passes` into an offscreen FBO texture + depth renderbuffer, then samples it. |
| `es3` | `#version 300 es`, VAO, VBO, `glDrawArraysInstanced`. |
| `msaa` | Requests a 4× MSAA EGL config and draws the cube mesh; falls back if unavailable. |
| `submit` | Draw-submission focused stress scene. |
| `small-upload` | Many small texture uploads + buffer sub-updates per frame. |
| `paced-swap` | Present-path sync experiments controlled by `syncmode`. |
| `verify` | Visual/readback correctness scene. |
| `coastline` | Heavy combined high-pressure scene (fill + geometry + uploads) for sustained load testing. |
| `load` | Engine startup/load phase: shader/texture/buffer creation and upload. |
| `gameplay` | Engine-like gameplay frame loop with transforms/uploads/draws. |
| `streaming` | Chunked streaming workload with periodic chunk intervals (`streamms`). |
| `engine-bench` | Runs `load` → `gameplay` → `streaming` in sequence. |
| `scene-bench` | Runs the built-in benchmark scene suite; use `sceneseconds` for per-scene duration. |

## Logging and metrics

All output uses logcat tag `P0GLESB`:

```sh
adb logcat -s P0GLESB:* | grep -E 'INFO|SUMMARY|HIST|SPIKES|STUTTER|FRAME|SCENE_PROFILE|VERIFY'
```

Typical lines:

- `INFO renderer="..." vendor="..." version="..." ... scene=mesh size=1280x720 interval=1 ...`
- `FRAME i=... dt=<ms> draw=<ms> swap=<ms> off=<ms>` — slow frames (`dt >= slowms`) or all frames with `verbose=1`.
- `SUMMARY frames=.. dur_ms=.. fps=.. avg_ms=.. p50=.. p90=.. p99=.. max=.. over33=.. over50=.. over100=.. swapFailed=0/1 ...`
- `HIST <8=… 8-12=… ... >=100=…` — frame-interval histogram.
- `SPIKES n=.. thr=..` — frames with `dt >= max(slowms, 2*p50)`.
- `STUTTER count=.. avg_gap_ms=.. jitter_ms=..` — spike interval and jitter.
- `SCENE_PROFILE ...`, `BENCH_END ...`, `VERIFY ...`, `VERIFY_DEFERRED ...` for engine-style scenes.

Interpretation tips:

- `clear` is slow and `swap=` is large while `draw=` is tiny → present/composition/host flip path.
- `draw=` grows with `draws` → guest GL command submission or translation overhead.
- `swapFailed=1` or `verify_ok=0` indicates EGL/GL correctness failure.
- `STUTTER avg_gap_ms ≈ 1000` indicates a roughly once-per-second stall.

## Build from source

Requirements: Windows PowerShell 7+, Android SDK (`ANDROID_HOME` or `ANDROID_SDK_ROOT`) with build-tools and a platform `android.jar`, JDK 11+, and optionally an Android NDK (`ANDROID_NDK_HOME`) for the arm64 APK.

```powershell
pwsh -NoProfile -File .\build.ps1 -Abi all
# outputs:
#   p0glesbench.apk
#   p0glesbench-arm64.apk
```

The build script uses `aapt2`, `d8`, `zipalign`, `apksigner` from the SDK build-tools and `javac`/`jar`/`keytool` from the JDK. It generates a local `debug.keystore` if missing. The arm64 APK cross-compiles `native/p0arch.c` with NDK `clang` into a tiny marker `.so` so Android selects `arm64-v8a` as the app ABI.

## License

MIT License. See [LICENSE](LICENSE).

---

# 中文说明

`glesbench4Android` 是一个自包含的 Android OpenGL ES 基准测试/排查工具。纯 Java 实现，仅使用 Android 系统自带的 `EGL14` 与 `GLES20/GLES30`，无第三方库、无联网、无额外界面（全屏 `SurfaceView`）。

它用于测量帧节奏、GPU 填充率、draw call 提交、纹理上传、离屏 FBO、GLES3 实例化，以及模拟引擎生命周期的 `load` / `gameplay` / `streaming` / `coastline` 等场景，并将逐帧耗时统计输出到 logcat。

## 下载

预编译 APK 见 [GitHub Releases](../../releases)：

- `p0glesbench.apk`：x86_64 / 默认包名 `com.p0.glesbench`
- `p0glesbench-arm64.apk`：内嵌 `lib/arm64-v8a/libp0arch.so`，包名 `com.p0.glesbench.arm64`；可用于在 x86_64 设备/模拟器上测试 arm64 转译路径（如 `libndk_translation`）。

APK 使用本地调试签名，仅供测试，不用于商店发布。

## 安装与运行

```sh
# x86_64 / 默认版
adb install -r p0glesbench.apk
adb shell am start -n com.p0.glesbench/.MainActivity --ei seconds 30 --es scene mesh

# arm64 版（Activity 类名仍为 com.p0.glesbench.MainActivity）
adb install -r p0glesbench-arm64.apk
adb shell am start -n com.p0.glesbench.arm64/com.p0.glesbench.MainActivity --ei seconds 30 --es scene fill
```

运行中会保持屏幕常亮，按返回键退出；`seconds` 默认 30 秒，`0` 表示一直运行到返回/杀进程。

### Intent 参数

| 参数 | 默认 | 含义 |
| --- | --- | --- |
| `scene` | `mesh` | 场景名，见下表。 |
| `seconds` | `30` | 运行秒数；`0` = 一直运行。`engine-bench`/`scene-bench` 下为总时长或由 `sceneseconds` 控制分段时长。 |
| `interval` | `1` | `eglSwapInterval`：`1` = 跟随 vsync，`0` = 不限帧率（测吞吐）。 |
| `passes` | `8` | `fill`/`mix` 的片段重填充遍数。 |
| `quads` | `128` | `draws`/`mix` 的纹理 quad 数量。 |
| `cubes` | `48` | `mesh`/`mix` 的旋转立方体数量。 |
| `texsize` | `512` | `tex` 场景纹理边长（`1024`=4MB/帧，`2048`=16MB/帧）。 |
| `slowms` | `25` | 帧耗时 ≥ 该值时输出 `FRAME`（设 `100000` 可关闭慢帧刷屏）。 |
| `verbose` | `0` | `1` = 每帧都输出 `FRAME`。 |
| `tag` | 空 | 附加到日志行尾的标记。 |
| `items` | `0` | 基准场景每帧对象/draw 数；`0` = 用场景默认值。 |
| `intensity` | `100` | 基准场景负载倍率（百分比，`25..800`）。 |
| `uploads` | `96` | `small-upload`/`streaming` 每帧小纹理上传次数。 |
| `uploadsize` | `32` | 小上传子矩形边长（`4..256`）。 |
| `bufupdates` | `32` | `small-upload`/`streaming` 每帧 `glBufferSubData` 次数。 |
| `syncmode` | `0` | `paced-swap`：`0` 无同步，`1` `glFinish`，`2` `readPixels`，`3` fence wait。 |
| `seed` | `1234` | 确定性场景布局种子。 |
| `verify` | `-1` | `-1` 自动，`0` 关闭，`1` 开启（`glReadPixels` 正确性校验）。 |
| `sceneseconds` | `0` | `scene-bench` 每场景秒数；`0` = 平均拆分 `seconds`。 |
| `streamms` | `1000` | `engine-bench` streaming 分块间隔（ms）。 |

### 场景说明

| 场景 | 用途 |
| --- | --- |
| `clear` | 仅 `glClear` + swap，测 present/合成链路。 |
| `fill` | 全屏噪声着色器 × `passes`，测填充率。 |
| `draws` | `quads` 次独立 draw call 的纹理 quad，测提交开销。 |
| `mesh` | `cubes` 个带深度测试的旋转纹理立方体，模拟普通 3D 场景。 |
| `mix` | 每帧 `passes` 遍重填充 + `quads` quad + `cubes` 立方体。 |
| `tex` | 每帧上传 `texsize×texsize` RGBA 纹理并画全屏 quad，测纹理上传。 |
| `fbo` | `passes` 遍画进离屏 FBO 纹理+深度 renderbuffer，再全屏采样。 |
| `es3` | `#version 300 es` + VAO/VBO + `glDrawArraysInstanced`。 |
| `msaa` | 请求 4× MSAA EGL 配置并画立方体，不支持则回退。 |
| `submit` | 面向 draw 提交的压力场景。 |
| `small-upload` | 每帧大量小纹理上传 + buffer 子更新。 |
| `paced-swap` | 由 `syncmode` 控制的 present 同步测试。 |
| `verify` | 画面/回读正确性测试。 |
| `coastline` | 重型综合高压场景（填充+几何+上传），用于持续负载测试。 |
| `load` | 引擎启动加载阶段：shader/纹理/buffer 创建与上传。 |
| `gameplay` | 类引擎 gameplay 帧循环（变换、上传、绘制）。 |
| `streaming` | 周期性分块 streaming 负载（`streamms`）。 |
| `engine-bench` | 顺序执行 `load` → `gameplay` → `streaming`。 |
| `scene-bench` | 运行内置场景套件，`sceneseconds` 控制单场景时长。 |

## 日志与指标

日志统一使用 logcat tag `P0GLESB`：

```sh
adb logcat -s P0GLESB:* | grep -E 'INFO|SUMMARY|HIST|SPIKES|STUTTER|FRAME|SCENE_PROFILE|VERIFY'
```

主要输出：

- `INFO renderer="..." vendor="..." version="..." ... scene=mesh size=1280x720 interval=1 ...`
- `FRAME i=... dt=<ms> draw=<ms> swap=<ms> off=<ms>`：慢帧（`dt >= slowms`）或 `verbose=1` 时全部帧。
- `SUMMARY frames=.. dur_ms=.. fps=.. avg_ms=.. p50=.. p90=.. p99=.. max=.. over33=.. over50=.. over100=.. swapFailed=0/1 ...`
- `HIST <8=… 8-12=… ... >=100=…`：帧间隔直方图。
- `SPIKES n=.. thr=..`：`dt >= max(slowms, 2*p50)` 的尖峰帧。
- `STUTTER count=.. avg_gap_ms=.. jitter_ms=..`：尖峰间隔均值与抖动。
- `SCENE_PROFILE ...`、`BENCH_END ...`、`VERIFY ...`、`VERIFY_DEFERRED ...`：engine 类场景的阶段统计/校验结果。

判读建议：

- `clear` 卡且 `swap=` 很大、`draw=` 很小：问题在 present/合成/宿主翻转链路。
- `draw=` 随 `draws` 增大：guest GL 命令提交或翻译开销。
- `swapFailed=1` 或 `verify_ok=0`：EGL/GL 正确性异常。
- `STUTTER avg_gap_ms ≈ 1000`：存在约每秒一次的周期性卡顿。

## 从源码构建

需要 Windows PowerShell 7+、Android SDK（`ANDROID_HOME` 或 `ANDROID_SDK_ROOT`，含 build-tools 和 platform `android.jar`）、JDK 11+；构建 arm64 APK 还需要 Android NDK（`ANDROID_NDK_HOME`）。

```powershell
pwsh -NoProfile -File .\build.ps1 -Abi all
# 产物：
#   p0glesbench.apk
#   p0glesbench-arm64.apk
```

构建脚本使用 SDK build-tools 中的 `aapt2`、`d8`、`zipalign`、`apksigner`，以及 JDK 的 `javac`/`jar`/`keytool`；缺少本地 `debug.keystore` 时会自动生成。arm64 版用 NDK `clang` 将 `native/p0arch.c` 交叉编译为一个极小的标记 `.so`，使 Android 选择 `arm64-v8a` ABI。

## 许可证

MIT License，见 [LICENSE](LICENSE)。