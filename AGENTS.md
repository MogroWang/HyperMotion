# AGENTS.md · 给接手这个仓库的智能体

这个仓库把一篇文章的<b>设计约束</b>实现成一个可安装的 HyperOS 3 模块。
如果你只读一段，读下面三条命令和第一节。

```sh
./tools/host_test.sh     # 纯 Java 断言 + Python 参考实现 + 版本号一致性，不碰手机
python3 ksu-hypermotion/tools/sf_patch.py --selftest
python3 tools/version.py selftest
```

改完跑以上测试，APK 由 GitHub Actions 构建，本地不打包。`build.sh` 里有防御：签名指纹对不上、框架 API 被编进 APK、
`META-INF/xposed/` 三件元数据缺任何一个，都会直接失败。

---

## 一、这个项目的「真」

**不要为了让功能看起来完整而伪造接入。** 仓库里有一条明确的界线：

- **能验证的**：`core/` 全部、`tools/HostTest.java`、`tools/verify_motion.py`、
  `tools/version.py`、`ksu-hypermotion/tools/sf_patch.py --selftest`。每次提交前都要跑过。
- **能跑但依赖设备的**：`rt/`（观察与改写）、`xposed/`（hook）。写的时候守住「失败即降级」，
  不要假设某台机器上一定解析得到某个类、某个方法。
- **实验性的**：`ksu-hypermotion/`（SurfaceFlinger 补丁）。文档里必须继续标成实验性，
  除非有人在真机上跑通并留下了证据。

如果新增一项功能依赖 HyperOS 的私有类名，把它加进 `xposed/Targets.java` 的候选表并标
`Level.CANDIDATE`，同时在 `docs/HYPEROS3.md` 记下怎么找到的。**不要**把猜测写成事实。
README 里「没有在真机上验证」这句话，在有人留下证据之前都要保留。

---

## 二、目录地图

```
apk/
  version.properties        版本号的唯一来源（x.y.z 或 x.y.z-beta.N）
  build.sh                  aapt2 / javac / d8 / zipalign / apksigner，无 Gradle
  keys/                     固定的调试密钥对（故意进仓库，见 signing/README.md）
  src/AndroidManifest.xml   包名 com.mws.hypermotion；权限、ApkProvider
  src/res/                  图标、主题、字符串
  src/resources/META-INF/xposed/
                            module.prop / java_init.list / scope.list（API 102 三件套）
  src/java/com/mws/hypermotion/
    core/                   纯 Java 运动引擎，零 Android 依赖
      Spring                临界阻尼弹簧的闭式解（唯一允许的求值方式）
      SpringAlign           把 easeOutExpo 翻译成 ω（T95 相等准则，牛顿法）
      Channel               单一写入者：retarget / follow / jump
      Arbiter               事实 → 优先级规则表 → 目标
      MotionClock           有界步长的统一时钟（c = 2.5）
      Hysteresis            施密特触发器（停住判定）
      VelocityFit           最小二乘直线 + 二次拟合
      Genie                 变形几何：g、e(ν)、f(ν)、N 行拟合到 2 行
      GenieMesh             两行模型 → drawBitmapMesh 的顶点
      WindowMotion          一个窗口的 5 根通道 × N 行，可打断、可反转
      FlightRecord          每段飞行的记录 + 代号（丢弃迟到的通知）
      MotionController      把上面串成每帧一条流水线
      GestureProgress       手势 → 进度（绝对映射 + 增量映射 + 松手投影）
      ReleaseVersion        版本号解析与比较（检查更新用）
      LogScan               模块日志 → 「在哪个进程、哪一版、有没有写入点」（主机可测）
      TakeoverPolicy        接管护栏：系统动画倍率 1×、带裁剪图层覆盖视口（主机可测）
      LayerPick             松手时挑 hot layer 的纯选择规则（主机可测）
      ShapeCurve            形状覆盖层：可见比例→进度→两行 genie 宽度（主机可测）
      ShaderPatch           在原厂合成器/图形库里找段换 genie 着色器（主机可测，APK 一键安装用）
    rt/                     运行时：观察、改写、帧驱动、设置
      WritePoints           事务写入点的分类表（含 setCrop，只观察）
      Reentry               三参 setMatrix 转发出来的调用不算第二次
      LayerWatch            观察每个图层、拟合速度、加法偏移、接管、变形
      Additive / Takeover   两条改写路径
      MotionRuntime         注入进程里的单例；诊断、存活线程、重启请求、动画倍率护栏
      FrameDriver           只在有活动时跑 1.2 s 的 Choreographer 回调
      TouchTrace / Sf / HLog / Prefs
    xposed/                 API 102 入口
      Module                onModuleLoaded / onPackageLoaded / onPackageReady / onSystemServerStarting
      Hooks                 唯一允许的挂载写法：先试、失败即降级
      TransactionHooks      按 WritePoints 认领全部重载（桌面与 system_server 共用）
      LauncherHooks / SystemServerHooks / TouchHooks / Targets
    ui/                     设置页 + 演示
      M3                    M3E 设计系统：颜色角色、滑块、开关、分段、悬浮导航
      SettingsActivity      设置 / 诊断 / 关于三页
      MotionPreview         手感页顶部的循环预览（可暂停；只复用 core 的弹簧与曲线）
      Sheet                 自定义底部弹窗（confirm / choice / list / progress）
      DemoActivity          演示的外壳（情境条、三个开关、返回）
      DemoView              演示本体：进度驱动的窗口、24 行变形、脚本与实操
      UpdateChecker         GitHub Release 查询、gh-proxy、下载
      ApkProvider           把下载的 APK 交给系统安装器（自实现的最小 FileProvider）
      ModuleLog             用 root 读 logcat（不带 -t），交给 core/LogScan 解析
      Env / RootShell       环境检测（root / 框架 / 安装权限）与 su（含二进制读写通道）
      SfPatchManager        一键安装 / 卸载合成器补丁：按 SF 进程映射找目标、写 mount.list 模块、备份与回读校验
tools/
  HostTest.java             主机断言（数量以实际输出为准）
  version.py                版本解析、versionCode、发布类型、CHANGELOG 抽取
  verify_motion.py          独立重算文章里的数（46 项）
  fakes/                    假的事务类型（分类表按简单名匹配）
  host_test.sh
ksu-hypermotion/            SurfaceFlinger 补丁 + 着色器 + 打补丁工具（实验性）
docs/                       架构对照、HyperOS 3 适配笔记
```

---

## 三、版本与发布

- **唯一来源**：`apk/version.properties` 里的 `version=`。不要在任何别处再写一遍版本号。
- **格式**：`x.y.z`（正式版）或 `x.y.z-beta.N`（预发布，N ∈ 1..8）。
- **versionCode**（`tools/version.py`，`build.sh` 与 CI 共用同一套算术）：

  ```
  base = major·10000 + minor·100 + patch·10
  code = base + N     # 1.0.0-beta.5 → 10005
  code = base + 9     # 1.0.0        → 10009
  ```

  末位就是 beta 号，正式版固定占 9 —— 所以 `1.0.0-beta.8 < 1.0.0`，beta 能直接升到正式版；
  `1.0.0 < 1.0.1 < 2.0.0`。**约束：minor ≤ 99、patch ≤ 9、beta 号 1..8**，`version.py` 会拒绝
  越界的写法（否则会算出和别的版本撞车的 code）。不要退回「base − 50 + N」那种余量写法 ——
  code 会变成 999951 这种没人看得懂的数字。
- **发布类型**：CI 读版本号，含 `-beta` 发 Pre-Release，纯 `x.y.z` 发正式 Release。
  标签 `v<version>` 由发布步骤自动生成，不要手动打。
- **发布说明**：CI 从 `CHANGELOG.md` 里取同名小节。所以每个版本都要在 CHANGELOG 里有一段。
- **包名**：`com.mws.hypermotion`。Java 包同名。改名要同时动：manifest、`java/` 目录、
  `java_init.list`、`Prefs.PKG`、`tools/host_test.sh` 的路径、`tools/HostTest.java` 的 import。
- **签名**：`apk/keys/` 里的调试密钥跟着仓库走，`build.sh` 会核对证书指纹
  （`DEBUG_CERT_SHA256`）。换钥匙就必须改那一行，否则装不上旧版本。发布密钥绝不上传。

---

## 四、不能破坏的性质

这几条是文章的核心，测试里都有对应用例。改动前先看 `tools/HostTest.java` 里对应的断言。

1. **弹簧必须闭式求值。** 不许改成逐帧积分（`Spring.evaluate`）。掉帧只改变采样点，不改变轨迹。
2. **重定目标必须保留速度。** `Spring.retarget` 先 `evaluate` 再 `start(value, velocity, ...)`，
   顺序反了或漏传 velocity 就会在每次打断时掉速。
3. **每个属性只有一个写入者。** 改通道的值只能走 `retarget` / `follow` / `jump`；
   `jump` 必须带原因字符串。别在 hook 里直接写图层。
4. **时钟要有界。** 所有求值用同一个 τ（`MotionRuntime.tau()`）。别在别处用
   `System.nanoTime()` 直接算动画时间。速度拟合可以用真实时间 —— 它只关心差分。
5. **到位判定用幅值。** `Spring.isSettled` 用 √(x²+(v/ω)²)，不要改成只看位移。
6. **收尾在推送之后。** `MotionController.frame` 里 `pendingFinish` 要在 `listener.onFrame`
   之后处理。
7. **窗口只由进度 p 驱动。** 演示页里位置、尺寸、图标、genie 全部是 p 的函数；
   不要再引入第二套「按绝对坐标摆窗口」的路径（见下一节）。

---

## 五、演示页的进度模型（上滑错乱的根因）

`ui/DemoView` 里窗口的矩形只由 `p` 决定：`p=0` 全屏，`p=1` 图标，
`rectFor(icon, p)` 在全屏与图标之间线性插值。拖动、松手、飞行改的都是这一个量。

- **拖动**：`p = p0 + towardHome · (fingerY − grabY) / travel`
  （`GestureProgress.dragged`；演示与脚本固定 `HOME_DIR = −1`，上下排图标都上滑回家）。
- **抓住飞行中的窗口**：先 `evaluate`，再用**宽度**反推 `p`，并记下当时的矩形。
  之后走「偏移形式」`r = grabRect + path(p) − path(grabP)` —— `p = grabP` 时正好重合，
  第一帧不会跳。绝对坐标映射做不到这一点。
- **松手**：`p` 的变化率 `vp` 经链式法则换成窗口速度
  （`vy = vp·(iconCy − fullCy)`，`vw = vp·(iconW − fullW)`），交给 `WindowMotion.start`。
  不要直接用手指标速度：上滑时窗口在屏幕上的速度明显低于手指。
- **回家判定**：`GestureProgress.settlesHome(p, vp, 0.12)`，把落点投影到 0.12 s 后看过不过半。
  不要退回「进度过半 OR 速度够大」的硬切换。
- **脚本的手**：在 `DOWN` 时记锚点 `(grabP, fingerY)`，之后 `fingerY` 由 `p` 反推
  （`scriptAnchorY + HOME_DIR·(p − scriptAnchorP)·travel`），并通过 `drag()` 回到同一个 `p`。
  不要在脚本里直接写 `fingerY = 高度 × 比例` —— 那又变成两套映射。

**收进图标的三条曲线**都在 `core/WindowPath`（`contentAlpha` / `iconAlpha` / `cornerRadius`），
主机测试逐点锁着。它们解决的是同一个问题：`p=1` 那一帧本来会「啪」地消失。

- 内容不透明度 `p ≤ 0.58` 全实、`p = 1` 为 0 —— 拖动阶段窗口必须是实的，落地时已经没有东西可消失；
- 图标从 `p = 0.72` 起交叉淡入，与内容淡出有重叠；落地后窗口与桌面图标再用 140 ms
  （`ICON_HANDOFF_NS`）交叉，别把 `flyingUntil` 缩回一帧；
- 圆角从全屏圆角插值到图标圆角（`iconSize × 0.12`，与 `drawIcon` 的 `r × 0.30` 对齐）。
  **不要**再把圆角烘进内容位图：按位图宽度定死的圆角，缩小后和图标接不上。绘制时按
  `cornerRadius` 裁剪（`clipPath`），无位图时退回 `drawRoundRect`。

绘制：内容烘焙成一张位图，每帧只算 `GenieMesh.verts` 的顶点给 `drawBitmapMesh`。
**不要**退回「每行一个矩形 + 每行一条渐变」—— 行间台阶就是「画面错位」的来源。

---

## 六、注入链

作用域（`scope.list`）：`com.miui.home` / `system`（1.0.0-beta.8 起 SystemUI 已移出）。
`system_server` 里的窗口过渡写入 **必须** 靠第二个，否则「打开应用」那段一次都看不到。
SystemUI 不再注入：那里只收得到触摸、不挂任何写入点，各进程静态状态又不互通 —— 它的触摸
服务不了桌面或 system_server，只多一条热路径 hook 与 SystemUI 美化模块的接触面。

- **接管有两条护栏（`core/TakeoverPolicy`）。** 三个系统动画倍率（`Settings.Global` 的
  窗口 / 过渡 / 动画程序）不是 1× 或为 0 时，`MotionRuntime` 自动停用接管、只留加法偏移；
  带裁剪通道的图层裁剪没覆盖视口 85% 以上（疑似小窗 / 分屏 / PiP）时不接管。
  读不到设置时按 1× 处理；读不到不能让接管永久关掉。
- **`setAlpha` 不计入图层热度。** 透明度不改几何；它若计入 `recentWrites`，别的模块或自定义
  视图写透明度会把静止图层推成松手时的 hot layer。`hottest()` 的过滤/排序在 `core/LayerPick`
  （主机测试锁着），图层表有 128 条硬上限。
- **挑目标按几何速度、不按写入次数；裁剪通道用自己的速度。** 可见性过滤（`scale` 0.04..4、
  `alpha ≥ 0.02`、裁剪 > 4 px）挡掉 `s=0` 的隐藏层；矩阵平移与裁剪边缘速度取大者排序。
  `onRelease` 用 `useCrop` 决定走裁剪还是矩阵；`resolvePending` 在裁剪通道下用裁剪左/上边缘
  位移算 `v_后`，且 `TransactionHooks` 在 `setCrop`/`setAlpha`/`setGeometry` 后也要调用它 ——
  只写 `setCrop` 的图层，新曲线第一帧就在这些通道上。
- **触摸观察挂 `InputEventReceiver.dispatchInputEvent(int, InputEvent)`（`xposed/TouchHooks`）。**
  不要退回 `ViewRootImpl.dispatchInputEvent(InputEvent)`：它不在 Android 16 的正常输入链路上，
  hook 会「成功」但一次都收不到（真机日志：`松手 0（推断 0）`）。桌面与 system_server 都挂；
  system_server 靠 InputManagerService 的 PointerEventDispatcher（也是 InputEventReceiver）收到
  全屏触摸的 `ACTION_UP`。同一事件可能重复投递，`TouchTrace.feed` 按事件时间去重；无目标松手
  日志每秒最多一行。
- **共存模块只提示不阻断。** `ui/Env` 检测 HyperCeiler / HyperLight（清单 `<queries>` 里也有
  这两个包名，漏了 `getPackageInfo` 会看不见），设置页「共存模块」只给建议文案；不要写
  「已兼容」的结论。
- **SF 协议 2。** `GeniePacket` 将宽度与中心各量化为 11 位，`vectorX` 符号只控制混合，不代表哪行窄。`mappedChildBounds.left/top` 打包局部原点、缩放和圆角；不要假设 `maxAmount` 或右下边界能直接进 uniform。普通帧保留系统拉伸。改协议要同步 `Sf`、SkSL、安装器与开机脚本，并更新 `tools/render_shader.py`。
- **开机验证。** `post-fs-data.sh` 只校验、挂载、标记待确认。`service.sh` 核对每项目标 SHA、运行映射的设备号与 inode，确认 `sys.hypermotion.sf` 和 `persist.hypermotion.sf` 同为 2 后才允许发送。禁止整盘重挂 `/data`。不要把映射或调用成功宣传为屏幕已生效。
- **层与输入。** 三参矩阵的数组是输出缓冲；必须读 Matrix、返回修改后的副本。不同包装优先按 `getLayerId` 对齐；事务目标不可跨线程共享。清除按实际写入层和当前持有者执行，不可重搜新子树替代旧目标。裁剪偏移不再同时叠加到位置；推断松手用 τ。`tools/runtime_test` 用模拟事务执行真实运行时代码，不可编入 APK。
- **演示与注入。** `WindowMotion` 接收原始图标 g，打开时内部取反，关闭只改水平通道；松手速度 x、y、宽度都由进度变化率换算。`ShapeCurve` 是未知端点时的进度近似，不是完整桌面手势状态机。

- **子进程也要注入。** 桌面的最近任务常在 `com.miui.home:recents`；旧版把子进程
  `detach()` 掉，于是从最近任务开始的手势完全没有 hook。每个进程各有一份静态状态，互不影响。
- **装不上要重试。** `Module.onPackageLoaded` 之后还有 `onPackageReady`；只有真的挂上至少一个
  写入点才算 `installed`。不要回到「先置 true 再尝试」。
- **写入点按重载逐个认领。** 分类表在 `rt/WritePoints`，主机测试锁着。
  新增写入点时改那张表，不要在 hook 里写死签名。`setMatrix` 有三个重载，hook id 带参数个数，
  否则平台会把它们当成同一个 id 互相替换。
- **三参 `setMatrix` 自己不落 native。** 它拆成四参 `setMatrix` + `setPosition` 再调一遍，
  两个调用同样会走进 hook。外层 `proceed` 期间靠 `rt/Reentry` 挡住。
- **注入侧不能写远程设置。** `getRemotePreferences()` 在注入进程里是**只读**实现，
  `edit()` 会抛 `UnsupportedOperationException`。旧版把「装入 / 存活 / 最后一帧」写回 prefs，
  等于写进一个不存在的通道：模块在跑，设置页也永远显示「未装入」。诊断只走日志
  （`HLog` → logcat），设置页用 `ui/ModuleLog` 执行 `su -c logcat -d -s HyperMotion:V` 读回来。
  **不要**在 `rt/` 里再出现 `sp.edit()`；`Prefs.raw()` 只读。
- **读日志不要带 `-t N`。** `-t` 截的是**整个缓冲区**的最后 N 行，不是本 tag 的最后 N 行。
  空闲设备上帧循环只在被 poke 之后 1.2 s 内续帧，几小时里别的应用会把缓冲刷过好几轮，
  模块装入那几行早就滚出去 —— 界面于是断言「没有任何进程加载模块」。读整个缓冲区
  （它自身有上限），要截在内存里截。
- **「日志里没有装入」≠「没注入」。** 判据顺序是：日志里有任意一条本 tag 输出 → 注入成立；
  再看主进程的 `pid` 是否还活着（`/proc/<pid>/cmdline`）；都没有才说「没加载」。
  root 没授权时只能说「无法判断」，**不要**说成「没有」。
- **诊断必须按 pid 分组。** 日志里通常同时有桌面（新装的那一版）和 system_server（开机时装进去
  的旧版，每 2 秒刷一条「存活写不进去」）。取「最后一条输出的 pid」会把两者拼成
  「pid 2606（system_server），模块版本 v1.0.0-beta.3」这种自相矛盾的句子。
  `core/LogScan` 的 `procs` 是唯一允许的表述方式；`ModuleLog.View` 各自带上版本与存活。
  system_server 的旧 dex 只能靠重启手机换掉，文案里要写明「不影响桌面侧」。
- **App 升级不会换掉已经在跑的进程。** 旧进程里仍是旧版 dex，所以「装了 beta.3 却和 beta.1 一样」
  是常态而不是 bug。日志与诊断都带版本（`rt/BuildInfo`，构建时由 `apk/build.sh` 生成，
  **不要**手写同名类，会和生成的那份撞车），不一致就提示「重启作用域」。
- **框架检测不要只用 PackageManager。** 管理器 APK 可能被「隐藏管理器」藏起来，包名也各家不同；
  有 root 时看 `pm list packages` 与框架目录 `/data/adb/lspd`，两样都比 `getPackageInfo` 硬。
- **写入点认领情况写进诊断**：`MotionRuntime.noteWritePoints`，日志里有一行
  「写入点：认出 N 个 … 挂上 M 个」。用户报「没效果」时先看这一行 ——
  但**必须按进程看**（`LogScan.Proc.writePoints`）：system_server 可能还停在初始值
  「本进程还没认领」，取全日志最后一条会把桌面认领成功的数字盖掉。
- **「写入」和「松手」可能不在同一个进程。** 真机证据：窗口过渡的 `SurfaceControl.Transaction`
  写入发生在 **system_server**（一个图层，裁剪为主），而手指抬起只出现在**桌面**的触摸 hook 里。
  两个进程各有各的静态状态，`LayerWatch` 里靠 `onRelease` 起跳的偏移永远起不来 ——
  表现就是「写入几千次、松手 0、接管 0、画面不动」。
  现在的兜底是 `LayerWatch.inferRelease`：连续 ≥6 次写入后停顿 ≥80 ms 视为「系统曲线接手」。
  改动这段前先想清楚：**不要把「必须有触摸」当成前提。**
- **裁剪（setCrop）是这条路上的唯一可写通道。** 走裁剪的图层从来没有 `setPosition`，
  所以偏移只能落到裁剪矩形上（`patchCrop`）。裁剪是「图层里哪一块可见」，平移它就是平移画面；
  源矩形、目标帧、几何那几条各自有自己的坐标系，别混着改。
- **每个通道都要有分项计数**（矩阵 / 位置 / 缩放 / 透明 / 裁剪 / 几何）。只有「写入 N」时，
  用户报「没效果」根本判断不了走的是哪条路 —— 这是 beta.7 之前一直瞎猜的原因。
- **日志正文前面还有一层 `HH:mm:ss.SSS`。** `HLog` 自己加了时间前缀，`LogScan.bodyOf` 必须
  先剥掉再按开头判断类型 —— 否则「活动 / 松手」一条都认不出来（beta.6 的页面一直说
  「还没有活动记录」就是这个）。新增正文格式时优先用 `indexOf` 而不是 `startsWith`。
- **诊断依赖的日志必须是 INFO。** 松手（无论有没有目标）与每秒一条的「活动 写入 …」都在
  `HLog.i`：默认 verbose 关着，写进 `HLog.v` 等于诊断页永远读不到 —— 上一版页面一直写
  「松手 0 · 还没见到接管」就是因为它打了 verbose。新增任何「页面要显示的计数」时先确认级别。
- **`setGeometry` 的目标帧也接受加法偏移**（`LayerWatch.patchGeometry`）。这条路径以前只观察，
  于是「geom 在涨、画面不动」。源裁剪（`src`）是图层自己的坐标系，**绝不能**一起平移。
- **`LayerWatch` 的共享状态必须并发安全。** 写入点在 Binder 线程上跑（system_server 里每条事务
  一个线程），帧推进可能在另一条线程上。上一版 `tracks` 是普通 `HashMap`，真机上直接抛
  `ConcurrentModificationException` 在 `recycleStale` 里 —— 一帧作废，表现是「挂上了却什么都不动」。
  规矩：
  - `tracks` 用 `ConcurrentHashMap`，回收名单必须是方法内的局部变量；
  - `Track.lastWriteReal` 要 `volatile`：跨线程读，否则活着的图层会被当成死的回收；
  - `MotionRuntime.tick` 认领帧要加锁（多条 Binder 线程会一起涌进来），`onFrame` 用
    `tryLock` 单飞 —— 拿不到就丢这一帧，下一帧马上还会来。**不要**让两条线程同时改观测状态。
- **root 探测不要用 `canExecute()` 预筛**。每条候选都真的 exec 一次，errno 留在
  `RootShell.Result.trail` 里；子进程的 `PATH` 要显式加上各家 su 的目录。
- **没有 root 也能重启作用域**：设置页写 `restart_request` + 包名，注入进程的存活线程每 2 s
  看一次，比自己 `bootAt` 新就 `killProcess(myPid())`。**`system_server` 绝不走这条**。
- **别用 `killall` / `pkill -f`**：toybox 的 `killall` 按 comm 匹配且截到 15 字符；
  `pkill -f com.miui.home` 会匹配到你自己那条命令行。用 `pidof` 拿 pid 再 `kill`。

---

## 七、设置与更新

- 设置存在模块自己的 `hypermotion` 分组里（`Prefs.GROUP`），注入进程通过框架的
  `getRemotePreferences` 读同一份。读写两边都用这个 group。
- **包可见性**：`targetSdk` 30+ 的应用默认看不到别的应用，`getPackageInfo("org.lsposed.manager")`
  会抛 `NameNotFoundException` —— 表现是「明明启用了模块，App 里却说没找到 LSPosed」。
  新增管理器包名时要同时改两处：`AndroidManifest.xml` 的 `<queries>` 与 `ui/Env.LSPOSED`。
  这一行也应优先看注入状态（`diag.*.boot`），管理器包名只是辅助信息。
- **包可见性**：`targetSdk` 30+ 的应用默认看不到别的应用，`getPackageInfo("org.lsposed.manager")`
  会抛 `NameNotFoundException` —— 表现是「明明启用了模块，App 里却说没找到 LSPosed」。
  新增管理器包名时要同时改两处：`AndroidManifest.xml` 的 `<queries>` 与 `ui/Env.LSPOSED`。
  这一行也应优先看注入状态（`diag.*.boot`），管理器包名只是辅助信息。
- **写设置用 `commit()`**，不要用 `apply()`：紧接着可能就请求重启进程，异步落盘来不及。
- `MotionRuntime.onFrame` 每 2 s 重读一次开关；速度与 response 每帧重读。改完设置仍然建议
  重启作用域，但能自动跟上的地方就别让用户多点一次。
- **检查更新**：`ui/UpdateChecker` 直连 `https://api.github.com/repos/MogroWang/HyperMotion/releases`。
  代理只加在 **APK 下载** 的 URL 前缀上（默认 `https://gh-proxy.com/`），API 不走代理 ——
  否则版本列表会被镜像缓存拖旧。
- **安装 APK 不能用 `file://`**（Android 7 起抛 `FileUriExposedException`），也不能引
  AndroidX 的 `FileProvider`（这个仓库不引第三方依赖）。`ui/ApkProvider` 是最小实现：
  只读、只暴露 `cache/update/` 下匹配 `[A-Za-z0-9._-]+\.apk` 的文件。
  改这里要同时顾到：路径校验、`OpenableColumns`、`grantUriPermissions`。
- **状态栏/导航栏**：Activity 里两条栏都设透明、`setDecorFitsSystemWindows(false)`，
  再由 `WindowInsets` 把内容让开（`SettingsActivity#setupWindow`、`DemoActivity` 的
  `setOnApplyWindowInsetsListener`）。不要写死状态栏高度。
- **返回**：Android 13+ 用 `OnBackInvokedDispatcher`，旧版仍走 `onBackPressed`（两者都留着，
  minSdk 34 但别假设只有一条路径）。返回先淡出再 `finish()`。
- **界面动效**：页签切换（`SettingsActivity#show`）、按钮按压（`M3#press`）、滑块读数
  （`M3#slider`）都用 `ViewPropertyAnimator`，150–200 ms。不引动画库；数值格式与动效参数
  都收在 `M3` 里，新增控件照这个来。
- **手感预览**与演示都用 `WindowMotion` 的 24 行模型、`GenieMesh` 和 `WindowPath`。位置、缩放和布局各读自己的 response，按速度倍率缩放；暂停冻结时钟，恢复不重启弹簧。预览不证明 SF 已加载。
- **「通过」用 `M3.success`（绿）**，不要用主题主色：主色是紫的，一眼看不出「这项没问题」。
- **APK 内置的着色器 / 模块脚本必须与 `ksu-hypermotion/` 同源。** `apk/src/assets/sf_genie.sksl`、
  `apk/src/assets/sf_module/*.sh` 是设置页一键安装用的副本；`tools/host_test.sh` 会逐个 `cmp`，
  改一边必须同步另一边。一键安装直接写 `/data/adb/modules/hypermotion_sf/`（不调用 ksud），
  安装前把每个目标的原厂文件备份到 `/data/adb/hypermotion_sf/stock/`（`targets.conf` 记录路径/SHA），模块用 `mount.list` 描述目标与校验值；卸载保留备份、只删模块并写 disable。
- **弹窗一律用 `ui/Sheet`，不要用 `AlertDialog` / `ProgressDialog`。** 原生弹窗和 M3E 是两套
  视觉（直角、系统按钮、灰底）。`Sheet` 提供 `confirm` / `choice` / `list` / `progress`，
  都是底部圆角卡 + 推入动画；整机重启这类重操作要**两次确认**。
- **主题跟随壁纸（Monet）**：`M3(ctx, dynamic)` 里的 `dynamic` 来自 `Prefs.K_DYNAMIC_COLOR`，
  改完要 `recreate()`（主题色只在 Activity 构造时读一次）。关掉退回固定紫调，
  角色关系不变 —— 新增颜色时不要绕开 `M3` 直接写十六进制。

---

## 八、测试与构建

```sh
./tools/host_test.sh          # Java 核心与模拟事务 + Python 46 项 + 版本号 6 组 + 作用域检查 + 内置脚本同步
python3 ksu-hypermotion/tools/sf_patch.py --selftest
./apk/build.sh --version      # 只打印「版本名 versionCode」，CI 与测试用它核对
python3 tools/version.py selftest
```

主机测试另外编译三件**不许引用 Android** 的文件：`rt/WritePoints.java`、`rt/Reentry.java`、
`ui/RootShell.java`。脚本里有 `import android` 的守卫 —— 它们各自对应一个「装上了但没效果」的
真实故障：漏一个重载、偏移被叠两遍、su 卡住时超时形同虚设。

`apk/build.sh` 只用 SDK 自带工具链。不要引入 Gradle / Kotlin / AndroidX：
模块的依赖只有 `android.jar`，多一层构建系统就多一处「在我机器上能编译」。

---

## 九、已经踩过的坑

- **心跳不是「进程活着」的信号。** 帧循环只在被 poke 之后续帧，空闲设备上本来就没有 `beat`。
- **`g` 由图标在窗口中的纵向位置决定，图标在正中时形变是零。** 演示里网格从 0.10h 起，
  否则会误以为「变形没接上」。
- **`WindowMotion` 的网格数组长度必须跟着行数走。** 写死成 `Genie.ROWS` 时，24 行的演示一
  `evaluate` 就 `ArrayIndexOutOfBoundsException`。新增按行数变化的缓冲时照这个规矩来。
- **`WindowMotion.start()` 只摆弹簧，不更新网格缓存。** 之后不立刻 `evaluate()`，第一帧会拿
  全 0 的 `ws/cs/ys` 去建形状（零宽的行）。
- **自定义 View 上 `setClickable(true)` 不等于有反应。** 它会吃掉触摸，`performClick()` 什么
  也不做。
- **演示页里「一碰就重置」是最容易犯的错。** `ACTION_DOWN` 里要 `enterManual()`（停脚本、
  保留窗口），不能 `reset()`。
- **`drawBitmapMesh` 在个别 GPU/软件画布上会抛。** 捕获后退回纯色矩形，别闪退。
- **apksigner 的 `--key` 只吃 DER 的 PKCS#8。** 调试私钥是 `apk/keys/debug-key.pk8`，`.pem`
  只是给人看的副本，`build.sh` 会核对两者是同一把钥匙。
- **su 的候选路径不要用 `canExecute()` 预筛。** KernelSU / APatch 的 su 常常「文件在、但当前域
  stat 不到可执行位」，预筛会让它一个都不试。
- **「先读输出再 `waitFor(timeout)`」的超时是假的。** 输出必须在独立线程里读。
- **CJK 紧跟在 `$VAR` 后面要写成 `${VAR}`。** macOS 的 bash 3.2 会把全角括号算进变量名，
  `set -u` 下直接报 unbound variable（`build.sh` 与 `host_test.sh` 都踩过）。

---

## 十、别做的事

- 不要为了让代码「看起来完整」而实现一个空壳功能然后声称它能用。
- 不要在没有真机证据的情况下把「实验性」改成「已验证」。
- 不要提交 `signing/` 下的密钥材料、`out/`、以及任何抓下来的固件 binary。
  **唯一的例外是 `apk/keys/`**：调试密钥对是故意跟着仓库走的，签名固定才能覆盖安装。
- 不要改 `apk/keys/` 却不改 `DEBUG_CERT_SHA256`；也不要在发布时用那把调试密钥。
- 不要在演示页里再写第二套坐标映射（见第五节）。
- 不要碰 `personal_files_safety` 那类目录（Desktop / Downloads 等）；只动仓库内路径。

---

## 十一、加功能时的检查清单

1. 纯逻辑放 `core/`，并在 `HostTest` 里加断言（主机上能跑，才算「能验证」）。
2. 涉及 Android 的放 `rt/` / `ui/`，所有入口都做「失败即降级」，异常不许冒到框架回调之外。
3. 新增设置项：`Prefs` 加键（发布后不改名）→ 设置页加控件（写 `commit()`）→
   注入侧读它（必要时 `applyPrefs` 每 2 s 同步）。
4. 新增 hook：走 `Hooks.hook`，给稳定的 id，异常退回 `proceed()`；在诊断里留一行。
5. 改了行为：更新 `CHANGELOG.md` 的同版本小节（CI 直接把它当发布说明）。
6. 跑主机与补丁自检、检查 `git status`；推送后按提交号核对 Actions 的测试、构建和发布。
