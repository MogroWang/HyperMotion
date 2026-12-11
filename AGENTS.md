# AGENTS.md · 给接手的智能体

这个仓库是把一篇系统级动画文章的<b>设计约束</b>实现成一个可安装的 Android 模块。
如果你要改它，先读这三段，能省掉大半返工。

## 一、这个项目的「真」

**不要为了让功能看起来完整而伪造接入。** 仓库里有一条明确的界线：

- `<b>能验证的</b>`：`core/` 全部、`tools/HostTest.java`、`tools/verify_motion.py`、
  `ksu-hypermotion/tools/sf_patch.py --selftest`。这些必须在每次提交前跑过。
- `<b>能跑但依赖设备的</b>`：`rt/`（加法偏移）、`xposed/`（hook）。写的时候守住「失败即降级」，
  不要假设某台机器上一定解析得到某个类。
- `<b>实验性的</b>`：`ksu-hypermotion/`（SurfaceFlinger 补丁）。文档里必须继续标成实验性，
  除非有人在真机上跑通并留下了证据。

如果新增一项功能依赖 HyperOS 的私有类名，把它加进 `xposed/Targets.java` 的候选表，并标上
`Level.CANDIDATE`，同时在 `docs/HYPEROS3.md` 记录你是怎么找的。**不要**把猜测写成事实。

## 二、改代码时不能破坏的性质

这几条是文章的核心，测试里都有对应用例。改动前先看 `tools/HostTest.java` 里对应的断言。

1. **弹簧必须闭式求值。** 不许改成逐帧积分。掉帧只应改变采样点，不改变轨迹。
2. **重定目标必须保留速度。** `Spring.retarget` 先 `evaluate` 再 `start(value, velocity, ...)`，
   顺序反了或漏传 velocity 就会在每次打断时掉速。
3. **每个属性只有一个写入者。** 谁要改通道的值，只能走 `retarget` / `follow` / `jump`；
   `jump` 必须带原因字符串。别在 hook 里直接写图层。
4. **时钟要有界。** 所有求值用同一个 τ（`MotionClock.timeNanos()`）。别在别处用
   `System.nanoTime()` 直接算动画时间。
5. **到位判定用幅值。** `Spring.isSettled` 用 √(x²+(v/ω)²)，不要改成只看位移 —— 否则
   高速经过目标时会误判到位。
6. **收尾在推送之后。** `MotionController.frame` 里 `pendingFinish` 要放在 `listener.onFrame`
   之后处理，这是「旧的表示在新的表示确认上屏后再移除」的落地。

## 三、动手前

```sh
./tools/host_test.sh          # 纯 Java 断言 + Python 参考实现，都不碰手机
./apk/build.sh                # 出 out/HyperMotion.apk（只需 Android SDK，不需要 Gradle）
```

改完必跑这两条。`apk/build.sh` 里有防御：libxposed API 只在编译期存在，一旦被编进 APK 直接失败；
`META-INF/xposed/` 三件元数据缺任何一个也失败 —— 那两件事都会让模块「装上了但完全不加载」，
而且没有任何报错。调试签名还钉了证书指纹（`DEBUG_CERT_SHA256`），换密钥却不改那一行也会失败 ——
那正是「签名不固定 → 装不上、只能卸载重装」的守门人。

**只用 API 102。** 入口在 `Module extends XposedModule`，元数据在
`apk/src/resources/META-INF/xposed/`。不要加 `assets/xposed_init` —— 那是 legacy 入口，
留着会让同时支持两套 API 的框架重复加载。

**时间基只有两个，别混。** 速度拟合用 `System.nanoTime()`（只关心差分），弹簧状态用
`MotionRuntime.tau()`（必须和别的通道同一刻）。混用会让 `Spring.evaluate` 把 t 钳到 0，
偏移永远是 0 —— 1.0.0 就是这么坏的，见 CHANGELOG。

## 四、风格

- 注释写「为什么」，不写「做了什么」。代码已经说了做了什么。
- 涉及文章结论的地方，注释里带上依据（公式、测量值、章节），方便下次对照。
- 中文注释、英文标识符。对外文档用中文。
- 不引第三方依赖。没有 AndroidX、没有 Kotlin、没有 Gradle —— 这是刻意的：模块的依赖只有
  `android.jar`，多一层构建系统就多一处「在我机器上能编译」。

## 四·五、已经踩过的坑

- **自定义 View 上 `setClickable(true)` 不等于有反应。** 它会吃掉触摸，`performClick()` 什么
  也不做。`M3.Pill` 就这么「不灵敏」过一版：只有点文字区域能触发整行的监听器。
- **`WindowMotion.start()` 只摆弹簧，不更新网格缓存。** 不在之后立刻 `evaluate()` 一次，
  第一帧会拿全 0 的 `ws/cs/ys` 去建渐变色标（零宽的行）—— 看上去像崩溃或无内容。
- **`WindowMotion` 的网格数组长度必须跟着 `rows` 走。** 1.3.0 之前 `ys/ws/cs` 写死成
  `new double[Genie.ROWS]`（9），而演示页用 24 行 —— 一 `evaluate` 就
  `ArrayIndexOutOfBoundsException`，点「运动演示」当场闪退。宿主机测试只覆盖 9 行，
  所以从没抓到。现在按行数分配，`ensureGeometry` 在 `start/update/copyFrom` 里都兜一遍，
  测试里有一组 24 行的回归用例。**新增按行数变化的缓冲时，照这个规矩来。**
- **apksigner 的 `--key` 只吃 DER 的 PKCS#8。** 喂 PEM 会报
  `Not an RSA, EC, or DSA private key` —— 它按 DER 解头几个字节取算法 OID，
  `-----BEGIN` 那行让它读不出来。所以调试私钥是 `apk/keys/debug-key.pk8`，
  `.pem` 只是给人看的副本，`build.sh` 会核对两者是同一把钥匙。

## 五、别做的事

- 不要为了让代码「看起来完整」而实现一个空壳功能然后声称它能用。
- 不要在没有真机证据的情况下把「实验性」改成「已验证」。
- 不要提交 `signing/` 下的密钥材料、`out/`、以及任何抓下来的固件 binary。
  **唯一的例外是 `apk/keys/`**：调试密钥对是故意跟着仓库走的，签名固定才能覆盖安装，
  理由和换钥匙的手续写在 `signing/README.md`。发布密钥（`release.jks`）仍然绝不上传。
- 不要碰 `personal_files_safety` 那类目录（Desktop / Downloads 等）；这个项目只需要仓库内的路径。

