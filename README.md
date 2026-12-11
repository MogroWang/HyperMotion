# HyperMotion

[![build](https://github.com/MogroWang/HyperMotion/actions/workflows/build.yml/badge.svg)](../../actions/workflows/build.yml)

把[《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》](https://blog.kev1nweng.space/zh/posts/gesture-motion/)
里那套设计，做成 HyperOS 3（Android 16）上的一个 root 模块。

一句话：**把设计稿的「500 ms easeOutExpo」换成一根会带上手指速度的临界阻尼弹簧**，
并用一组结构约束让「连贯 / 可打断 / 可并行」同时成立 —— 每个属性只有一个写入者，目标由
一张优先级表仲裁，所有属性共用一个步长有界的时钟，交接时传递速度。

```
手势开始时            拖动               松手                  飞行 / 打断
主线程不干别的   窗口 1:1 跟着手指   把速度交给弹簧      任意一帧重定目标，位置与速度连续
```

---

## 状态：哪些能用，哪些还是实验

先说实话，因为这决定你要不要装。

| 部分 | 状态 | 说明 |
|---|---|---|
| 运动引擎（`core/`） | **可用，已测** | 纯 Java、无 Android 依赖，主机上 138 项断言 + 46 项独立重算，全部通过 |
| 运动演示（app 内） | **可用，1.5.0 起按文章复刻** | 24 行物理网格 → 两行着色器模型 → 48 行顶点加密画出来的真变形（内容整体跟着弯，不再是每行一个矩形）；8 个预设情境（脚本的手指）、慢放、逐行显示、底部手势条；也能自己上手：点图标打开、按住拖动关闭、飞行途中再按住就是打断（从抓住的那一点接续，不跳）、多开几个看并行 |
| 加法偏移（默认开） | **可用** | 松手速度补进系统曲线，不依赖任何固件类名；Δv 可忽略时明确记一行 |
| 接管打开动画（默认开） | **实验性** | 过渡检测触发（点图标也会），终点取全屏，用弹簧直接驱动图层矩阵 |
| system_server 注入（默认开） | **可用，1.3.0 新增** | 窗口过渡的矩阵是窗口管理器在 system_server 里写的 —— 1.3.0 之前作用域里没有它，模块根本看不到那段写入 |
| 诊断 | **可用，1.5.0 重做** | 拆成两件事看：**装入/存活**（独立线程每 2 s 一次，与帧无关）与**最后一帧**（只在真的有东西在动时前进）。降级原因会自己写出来 |
| genie 变形 | **实验性** | 1.3.0 起真正接上了（`setStretchEffect`，写进同一次事务）；需按你自己的固件构建 SurfaceFlinger 补丁，**没打补丁时由 `persist.hypermotion.sf` 挡住，绝不往原厂合成器写** |
| 结构化接管（整段飞行由本模块驱动） | **未接入** | 需要固件里的过渡类。小米那类名逐版本改名 |

不打 SurfaceFlinger 补丁完全能用：窗口以矩形飞行，没有「倒进图标」的形状。

## 安装

需要：HyperOS 3（Android 16）机器 + root（KernelSU / Magisk）+
**LSPosed 2 / Vector**（支持 libxposed **API 102**；只支持 legacy API 的旧 LSPosed 装不上）。

APK 从 [Actions](../../actions/workflows/build.yml) 拿：推上去（或打 `v*` tag）就会构建并挂到
Release。本地想自己出包也可以，`./apk/build.sh`（只需 Android SDK，不需要 Gradle）。

**签名是固定的**：调试密钥对跟着仓库走（`apk/keys/`），构建完还会核对证书指纹。
1.3.0 之前每次缺 keystore 就现生成一把，于是每次升级都得先卸载 —— 现在直接覆盖安装。

```sh
adb install -r HyperMotion.apk
```

然后在模块管理器里启用，勾选作用域：

| 作用域 | 显示名 | 要不要勾 |
|---|---|---|
| `com.miui.home` | 系统桌面 | **必需** —— 手势、窗口过渡、图层写入都在这里 |
| `com.android.systemui` | 系统界面 | **必需** —— 触摸时间戳，后续导航条通道 |
| `system` | 系统框架 / system_server | **必需（1.3.0 起）** —— 窗口过渡的矩阵在这里写。少勾这一项就是「开了没效果」最常见的原因；万一某个固件上它出问题，可在设置页的高级设置里单独关掉注入 |

子进程（如 `com.miui.home:recents`）不会被注入。勾完重启对应进程：

```sh
adb shell su -c 'kill -9 $(pidof com.miui.home)'
adb shell su -c 'kill -9 $(pidof com.android.systemui)'
# system_server 没法单独重启 —— 这部分要重启手机
```

别用 `killall`：toybox 的 `killall` 按进程名（comm）匹配，而 comm 被截到 15 个字符，
`com.android.systemui` 有 20 个，必然「找不到进程」；`pkill -f com.miui.home` 更糟 ——
它会匹配到你自己那条命令行，把 shell 一起杀掉。

设置页的**「重启作用域」**按钮做的是同一件事，但有两条路：

1. **有 root**：先 `pidof` 拿 pid 再 `kill`，让系统自己把桌面与 SystemUI 拉回来；杀不动时退到
   `am force-stop`。候选 `su` 路径（含 KernelSU / Magisk / APatch 的位置）× 3 种调用写法
   **每条都真的试一次**，子进程拿到一个包含这些目录的 `PATH`，超时是真的（输出在独立线程里读）。
2. **没有 root**：把「请重启」写进远程设置，模块在注入进程里自己 `killProcess(myPid())` ——
   系统会把它拉回来，模块跟着重新装入。**这条路不需要任何权限**，代价是慢两秒。

按钮会先弹一次确认（会重启哪两个进程、屏幕会黑一两秒、`system_server` 那部分为什么不算），
执行结果留在诊断卡片里，root 失败时连每次尝试的 errno 一起列出来。

建议先开 app 里的**「运动演示」**：它跑的是同一套引擎，不重启、不注入就能确认加速度曲线、
落地时机、掉头时有没有停顿是不是你要的。

装好之后先看设置页的**「诊断」卡片**，它决定接下来该做什么：

| 看到什么 | 含义 |
|---|---|
| 「未装入」 | 模块没启用 / 框架不是 API 102 / 进程没重启。先点「重启作用域」 |
| 「装入」有、「存活」停在几秒前 | 进程被冻结或已经结束；省电策略、或者刚被杀掉 |
| 装入与存活都在，但「最后一帧」很旧 | **正常**：帧循环只在有东西动的时候跑（触摸后有 1.2 s 的活动窗口）。先滑一下桌面再看 |
| 「已降级：…」 | 某条路径连续出错三次，模块已退回旁路。这一行会写明是哪一条 |
| 最后一帧在走，写入 0 | 过渡不在我们认领的那七个写入点里（1.4.0 起含 `setMatrix` 的三个重载与 `setScale`）—— 这条固件把过渡写在别处 |
| 写入很多，修正 0 且 Δv 很小 | 系统的曲线本来就带着手指速度，没有可修的东西 |
| 修正 > 0 但仍然「看不出」 | 看 Δv 的大小：几十 px/s 的交接确实几乎看不见 |

变形（可选）：

```sh
cd ksu-hypermotion
adb pull /system/bin/surfaceflinger .
./build.sh ./surfaceflinger        # → out/hypermotion_sf.zip
adb push ../out/hypermotion_sf.zip /data/local/tmp/
adb shell su -c 'ksud module install /data/local/tmp/hypermotion_sf.zip'
```

## 这个仓库里有什么

```
apk/src/java/io/github/mogrowang/hypermotion/
├── core/     运动引擎。零 Android 依赖，可在主机 JVM 上直接测
│   ├── Spring            临界阻尼弹簧的闭式解（唯一允许的求值方式）
│   ├── SpringAlign       把 easeOutExpo 翻译成 ω（T95 相等准则，牛顿法）
│   ├── Channel           单一写入者：retarget / follow / jump
│   ├── Arbiter           事实 → 优先级规则表 → 目标
│   ├── MotionClock       有界步长的统一时钟（c = 2.5）
│   ├── Hysteresis        施密特触发器，消除停住判定的抖动
│   ├── VelocityFit       最小二乘直线 + 二次拟合
│   ├── Genie             变形几何：g、e(ν)、f(ν)、N 行拟合到 2 行
│   ├── GenieMesh         两行模型 → drawBitmapMesh 的顶点（与着色器逐项对应，主机可测）
│   ├── WindowMotion      每行一个完整窗口；可打断、可反转、同时落地（行数可配：9 或 24）
│   ├── FlightRecord      每段飞行各自的记录 + 代号（丢弃迟到的通知）
│   └── MotionController  把上面串成每帧一条流水线
│   └── GestureProgress   实操手势：手指位置 → 进度、松手回不回家（分母带符号）
├── rt/       运行时：观察触摸与图层写入、帧驱动、加法偏移、接管、合成器事务
│   ├── WritePoints       事务写入点的分类表：setMatrix 的三个重载 + setScale + position/alpha/geometry
│   └── Reentry           三参 setMatrix 转发出来的调用不算第二次（否则偏移被叠两遍）
├── xposed/   API 102 入口（Module）、失败即降级的 hook 包装、按实证等级分层的目标解析
│   ├── TransactionHooks  按 WritePoints 认领全部重载 —— 三个作用域共用
│   ├── LauncherHooks     桌面与系统界面：委托给 TransactionHooks
│   └── SystemServerHooks system_server：只挂事务，不碰触摸、不引用任何 ROM 私有类
└── ui/       M3 Expressive 设置页 + 可实操的运动演示
    ├── SettingsActivity  基础（预设 / 速度 / 跟手强度 / 变形 / 重启作用域）+ 折叠的高级设置
    ├── RootShell         pidof + kill 重启进程；7 条 su 路径 × 3 种写法，超时是真的
    └── DemoActivity      预设情境（脚本的手）+ 自己上手（真手指），任何异常都画在屏幕上

apk/libs/     libxposed API 102（compileOnly，绝不进 APK；构建与 CI 都有检查）
apk/keys/     固定的调试密钥对（故意进仓库：签名固定才能覆盖安装，见 signing/README.md）
apk/src/resources/META-INF/xposed/   module.prop / java_init.list / scope.list
ksu-hypermotion/  SurfaceFlinger 补丁模块 + genie 着色器 + 按内容打补丁的工具
tools/        主机测试：HostTest.java（138 项）、verify_motion.py（46 项）、fakes/（假的事务类型）
docs/         架构对照（文章每节 → 哪段代码）、HyperOS 3 适配笔记
```

方法的调用图与「文章每一节落到哪段代码」见 **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**；
适配的证据、候选与排查顺序见 **[docs/HYPEROS3.md](docs/HYPEROS3.md)**。

## 两条路，为什么默认走加法偏移

**加法偏移（默认）**：屏幕上的值 = 系统这一帧写的值 + 我们的偏移，偏移从 0 出发、带着速度差
衰减到 0。位置连续、速度等于手指松开时窗口在屏幕上的速度。这是 UIKit 从 iOS 8 起的 additive
动画。好处是**不需要知道系统的曲线是什么、终点在哪**，所以不依赖任何固件类名 —— 装上去就有效果。

**接管（默认开）**：用弹簧直接驱动图层的缩放与平移，目标取全屏。只有「打开应用」这一类终点
已知；关闭的终点是某个图标、位置不可知，所以关闭不接管。它更容易误伤（认错图层窗口会飞错
方向），所以在设置页的高级设置里留了开关。

**变形（1.3.0 起真正接上）**：接管飞行时，用 9 行 `WindowMotion` 算出每行的宽度与中心，
经 `Genie.fitLayerSpace` 反变换回图层视口并拟合成两行，同一次事务里写 `setStretchEffect`；
飞行结束后在同一路径上显式清掉，免得把变形留在别人的图层上。只有打过 SurfaceFlinger 补丁
（`persist.hypermotion.sf=1`）才会写 —— 原厂合成器上这条路径整个不启用。

`Δv` 可忽略时（系统曲线本来就带着手指的速度），加法偏移什么都不做，日志里会写一行
「系统的曲线本来就跟手，不介入」—— 这不是失效，是这段时间确实没什么可修的。**这也是为什么
接管默认开着**：在那些 ROM 上，只有接管才会让画面真的变。

## 如果看起来还是没效果

先看诊断卡片，再看 logcat（`adb logcat -s HyperMotion`）里的几行：

```
装入 com.miui.home（HyperOS …）          ← 框架注入成功
system_server 已注入：Android 36          ← 重启手机后才有；没有它就看不到窗口过渡
事务写入点：挂上 N / 认出 M               ← 1.4.0 起按重载逐个挂，N 应该等于 M
检测到打开过渡，开始接管                  ← 接管真的开始了（点图标也会走到这里）
```

缺哪一行，对应的问题在 `docs/HYPEROS3.md` 的「开了没效果怎么定位」表里。
如果第三行后面跟着「这段时间只有 setGeometry 写入」，说明这个固件把过渡写在目标帧上，
本版不改写那条路径 —— 这是一句诚实的说明，不是失败。

## 设计上的几个关键取舍

**为什么每一行都是一个完整的窗口。**
如果让每一行追随窗口对应的那一行，行只能滞后，不能领先。拟合得出打开，但对关闭给出的最优解
是「不变形」，与观察不符 —— 关闭时图标一侧的行在宽度上先收窄。让每行都是完整窗口、response
乘以 `f(ν)`，因子小于 1 的行领先、大于 1 的滞后，两个方向都表达得出来。

**为什么关闭时远端行的因子要钳到 1。**
不钳的话它们在窗口落地后还要再走约 300 ms，图标在此期间是歪的。拟合残差两种做法相同。

**为什么运动时钟要限步长。**
闭式求值按真实时间算，主线程停顿后下一帧会一次性补齐全部位移 —— 那是一次跳跃。每帧至多前进
2.5 个帧间隔，超出的扣下不补，停顿就表现为「全部属性同时暂停、同时继续」。

**为什么速度拟合要用二次。**
对正在减速的对象，直线拟合给出的是窗口内的平均速度，高于末端的瞬时速度；松手后窗口会比手指
实际的速度更快。二次拟合的线性项消掉了这个偏差（测试里：真值 −2848，直线给 −3424，二次给 −2848）。

## 测试

都不碰手机：

```sh
./tools/host_test.sh
```

- `HostTest.java`（107 项）：跑真正要发货的那份 Java —— 闭式解、重定目标连续性、幅值单调、
  滞回对噪声、二次拟合消偏差、有界时钟、1.26% 屏幕宽的拟合残差、打断时位置与速度连续、
  仲裁优先级、一条完整上滑跑 120 帧；1.3.0 补的两组回归（24 行网格不越界、图层空间的变形拟合）；
  1.4.0 补的四组：事务写入点的分类表（漏一个重载就是「没效果」）、重入守卫、
  root 命令（假的 su 脚本：`-c` / stdin / 卡住超时 / 失败原因 / 重启进程的三种回传）、
  实操手势的进度与回家判据。
- `verify_motion.py`（46 项）：用 Python 独立重算文章里的每一个数 —— λ = 13.8629、
  T95 = 216.1 ms、ω = 1.58λ、到达 90/95/99% 为 177/216/302 ms、A² 单调不增、
  39.2 ms 滞后被扣下。

补丁工具自身的机械部分：

```sh
python3 ksu-hypermotion/tools/sf_patch.py --selftest
```

**不是**真机固件样本，只验证「找到唯一一处、边界正确、超长拒绝、重复候选拒绝」。

## 限制

- **变形那一半是实验性的**，只对构建时那份 SurfaceFlinger 有效；OTA 之后必须重打，
  `post-fs-data.sh` 会在 SHA 失配时自动退回原厂。没打补丁时 `persist.hypermotion.sf` 保持 0，
  模块一次 `setStretchEffect` 都不会写 —— 窗口以矩形飞行。
- 加法偏移一次只处理一段活跃的修正；真正的并行需要结构化接管，那还没接入。
- 接管默认开，意味着接受「认错图层」的风险；不放心就在设置里关掉。
- 用户拖动到中途重新按住时，偏移在约 80 ms 内收掉，位置可能有一点点滑动。
- **未在真机上验证。** 所有「可用」的判断来自引擎层面的测试与代码走查，不是设备实测。
  这句话在有人跑通真机并留下证据之前都会留在这里。

## 致谢与来源

- 设计、公式、测量值全部来自小翁同学丶的
  [《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》](https://blog.kev1nweng.space/zh/posts/gesture-motion/)（2026-12-08）。
- 文章引用的参考实现与逐帧测量方法：[kev1nweng/NothingKit](https://github.com/kev1nweng/NothingKit)。
  本仓库没有复制它的代码，但 `M_OPEN` / `M_CLOSE` 与「两行拟合、按残差择优」的做法与它一致 ——
  那些是从同一批测量里得出来的。
- HyperOS 3 手势层的类名证据来自社区逆向（`OS3.0.307.0.WNCCNXM`，Android 16），
  见 [docs/HYPEROS3.md](docs/HYPEROS3.md)。

## 许可

代码：MIT（见 [LICENSE](LICENSE)）。文章的文字与图形不属于本仓库。
