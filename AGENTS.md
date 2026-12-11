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

`tools/host_test.sh` 除了 `core/` 还会编译三个**同样不许引用 Android** 的文件：
`rt/WritePoints.java`、`rt/Reentry.java`、`ui/RootShell.java`（脚本里有 `import android` 的守卫）。
它们进主机测试是因为各自都对应一个「装上了但没效果」的真实故障 —— 漏一个重载、偏移被叠两遍、
su 卡住时超时形同虚设。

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

- **心跳不是「进程活着」的信号。** `diagTick` 写在 `onFrame` 里，而帧循环只在被 poke 之后的
  1.2 s 内续帧（poke 来自触摸、活动中的接管、手势区探针）。空闲设备上本来就没有心跳，这与
  「注入了」不矛盾。1.5.0 之前诊断把两者混成一句「未检测到心跳 = 没注入」，把人引向错的
  方向。现在 `boot`（装入时刻）/ `alive`（独立线程每 2 s）/ `beat`（跑过一帧）是三个键。
  **改诊断时不要把它们合回去**，也不要把存活写入挪回主线程（那是框架侧 IPC，会拖住触摸按下）。
- **`diagTick` 必须在 `finally` 里。** 它原来在 try 的末尾、`layerWatch.frame()` 之后：
  一个每帧都抛的故障会让诊断在第一次异常就失明，而 `degraded` 之后 `onFrame` 第一行就 return
  —— 页面只剩「没心跳」，恰好是最误导的那一句。降级原因由 `fail()` 立刻落盘。
- **演示页的变形不要「一行一个矩形」。** 1.4.0 是每行画一个自己的矩形 + 每行一条独立渐变 +
  一行一条深色带，24 行叠起来就是 24 条带子，行间有台阶、内容被切成 24 份 —— 看起来像
  「错位」。现在是内容烘焙成一张位图，每帧只算 `drawBitmapMesh` 的顶点（`core/GenieMesh`），
  物理模型仍是每行一根弹簧、着色器只吃两行、绘制加密到 48 行。
- **`g` 由图标在窗口中的纵向位置决定，图标在正中时形变是零。** 演示里把图标网格放在 0.30h
  时 `g ≈ −0.1`，画面上几乎看不出变形；现在从 0.15h 起、默认目标取第一行（`g ≈ −0.47`）。
  调整桌面布局时记得这一点，否则会误以为「变形没接上」。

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
- **事务写入点必须按重载逐个认领。** 1.3.0 只挂了 `setMatrix(sc, Matrix, float[])`，
  固件直接调四参 `setMatrix` 或 `setScale` 时模块**一次写入都看不到**（诊断里「写入 0」）。
  分类表在 `rt/WritePoints`，主机测试里锁着；新增写入点时改那张表，别在 hook 里写死签名。
- **三参 `setMatrix` 自己不落 native。** AOSP 里它把矩阵拆成四参 `setMatrix` + `setPosition`
  再调一遍，这两个调用同样会走进 hook —— 同一帧被观测两次、偏移被叠两遍。
  外层 `proceed` 期间靠 `rt/Reentry` 挡住，别把它当多余的间接层删掉。
- **`su` 的候选路径不要用 `canExecute()` 预筛。** 预筛会把 KernelSU / APatch 那种「文件在、
  但当前域 stat 不到可执行位」的 su 直接跳过，最后一个都没试，只报一句「没有可用的 su」——
  1.5.1 之前的「su 无法运行」就是这个。每条候选都真的 exec 一次，errno 留在
  `RootShell.Result.trail` 里；子进程的 `PATH` 要显式加上各家 su 的目录（前缀，别覆盖）。
- **没有 root 也能重启作用域：让注入进程自己退出。** 设置页写 `restart_request` + 包名，
  注入进程的存活线程每 2 s 看一次，比自己 `bootAt` 新就 `killProcess(myPid())`。
  **`system_server` 绝不走这条**（那是整机重启），这个判断在 `honorRestartRequest` 里，别删。
- **演示页里「一碰就重置」是最容易犯的错。** `ACTION_DOWN` 里必须 `enterManual()`（停脚本、
  保留窗口），不能用 `playManual()` —— 后者会 `reset()`，正在飞的窗口当场消失、桌面缩放跳回去。
- **交接要留到真实图标出现。** 「立刻藏」模式下飞行窗口与真实图标之间那一帧两边都没有，
  桌面上就是一次闪缺；`flyingUntil` 至少取到 `iconFrom`。图 11 的差别看的是真实图标的时刻。
- **抓住飞行中的窗口要从「抓住的那一点」接续。** 进度按手指绝对位置算的话，第一帧会把窗口
  拽到手指算出来的位置（一次明显的跳变）。`beginDrag` 记下 `grabP`/`grabY`，`drag` 从那里接着算。
- **别用 `killall` / `pkill -f` 重启进程。** toybox 的 `killall` 按 comm 匹配，comm 被截到
  15 个字符（`com.android.systemui` 有 20 个）；`pkill -f com.miui.home` 会匹配到我们自己那条
  命令行，把自己的 shell 杀掉。用 `pidof` 拿 pid 再 `kill`，让系统自己把进程拉回来。
- **「先读输出再 `waitFor(timeout)`」的超时是假的。** 读输出会阻塞到子进程关管道，
  su 在等用户点「允许」时线程永远卡在读上。输出必须在独立线程里读（`ui/RootShell`）。

## 五、别做的事

- 不要为了让代码「看起来完整」而实现一个空壳功能然后声称它能用。
- 不要在没有真机证据的情况下把「实验性」改成「已验证」。
- 不要提交 `signing/` 下的密钥材料、`out/`、以及任何抓下来的固件 binary。
  **唯一的例外是 `apk/keys/`**：调试密钥对是故意跟着仓库走的，签名固定才能覆盖安装，
  理由和换钥匙的手续写在 `signing/README.md`。发布密钥（`release.jks`）仍然绝不上传。
- 不要碰 `personal_files_safety` 那类目录（Desktop / Downloads 等）；这个项目只需要仓库内的路径。

