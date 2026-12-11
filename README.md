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

## 现在能用的和还不能用的

先说实话，因为这决定你要不要装。

| 部分 | 状态 | 说明 |
|---|---|---|
| 运动引擎（`core/`） | **可用，已测** | 纯 Java、无 Android 依赖，主机上 53 项断言 + 46 项独立重算，全部通过 |
| 运动演示（app 内） | **可用** | 文章图 1 的复刻，8 个情境、慢放、逐行显示。不 root 也能跑 |
| 加法偏移（`rt/`） | **可用，默认发货** | 松手速度补进系统曲线，不依赖任何固件类名。需要在真机上感受与调参 |
| genie 变形（`ksu-*`） | **实验性** | 需要按你自己的固件构建 SurfaceFlinger 补丁；着色的 uniform 映射待核对 |
| 结构化接管（整段飞行由本模块驱动） | **未接入** | 需要固件里的过渡类。小米那类名逐版本改名，硬挂只会静默失效 |

不打 SurfaceFlinger 补丁完全能用：窗口以矩形飞行，没有「倒进图标」的形状。打了才有变形。

## 构建

```sh
./apk/build.sh                 # → out/HyperMotion.apk，只用 Android SDK，不需要 Gradle
./apk/build.sh --release       # 用自己的密钥（见 signing/README.md）
```

CI 在 [`.github/workflows/build.yml`](.github/workflows/build.yml)：先跑两套断言与补丁工具自检，
再用 SDK 自带工具链出包，打 `v*` tag 时自动挂到 Release 上。发布签名读
`KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` 三个 secrets，没有就退回调试签名。
版本号按 tag 注入（`v1.2.3` → `1.2.3` / `10203`），也接受 `HYPERMOTION_VERSION` 环境变量。

## 安装

需要：HyperOS 3（Android 16）机器 + root（KernelSU / Magisk）+ LSPosed 或 Vector。

```sh
# 1) 构建（只需要 Android SDK，不需要 Gradle）
./apk/build.sh
#    → out/HyperMotion.apk

# 2) 安装
adb install -r out/HyperMotion.apk

# 3) 在 LSPosed / Vector 里启用模块，勾选范围
#    com.miui.home（桌面）、com.android.systemui、系统框架

# 4) 重启，然后在模块的设置页里调参数
```

建议先打开 app 里的**「打开运动演示」**：它跑的是同一套引擎，可以在不重启、不注入的情况下
先确认加速度曲线、落地时机、掉头时有没有停顿是不是你要的。

变形（可选）：

```sh
cd ksu-hypermotion
adb pull /system/bin/surfaceflinger .
./build.sh ./surfaceflinger        # → out/hypermotion_sf.zip
adb push ../out/hypermotion_sf.zip /data/local/tmp/
adb shell su -c 'ksud module install /data/local/tmp/hypermotion_sf.zip'
adb reboot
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
│   ├── Genie             变形几何：g、e(ν)、f(ν)、9 行拟合到 2 行
│   ├── WindowMotion      每行一个完整窗口；可打断、可反转、同时落地
│   ├── FlightRecord      每段飞行各自的记录 + 代号（丢弃迟到的通知）
│   └── MotionController  把上面串成每帧一条流水线
├── rt/       运行时：观察触摸与图层写入、帧驱动、加法偏移、合成器事务
├── xposed/   注入入口、hook 引擎（失败即降级）、目标解析（按实证等级分层）
└── ui/       设置页 + 运动演示

apk/stubs/    编译期 Xposed 桩（绝不进 APK，构建脚本里有防御检查）
ksu-hypermotion/  SurfaceFlinger 补丁模块 + genie 着色器 + 按内容打补丁的工具
tools/        主机测试：HostTest.java（53 项）、verify_motion.py（46 项）
docs/         架构对照（文章每节 → 哪段代码）、HyperOS 3 适配笔记
```

完整的方法调用图与「文章每一节落到哪段代码」见 **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**；
适配相关的证据、候选与排查顺序见 **[docs/HYPEROS3.md](docs/HYPEROS3.md)**。

## 设计上的几个关键取舍

**为什么松手速度要补一个「偏移」，而不是接管整段动画。**
接管需要知道终点在哪、图标在哪、系统正处在哪个阶段 —— 这些都在小米混淆过的类里，逐版本变化。
偏移不需要：屏幕上的值 = 系统这一帧写的值 + 我们的偏移，偏移从 0 出发、带着速度差衰减到 0。
位置连续、速度等于手指松开时窗口在屏幕上的速度。这是 UIKit 从 iOS 8 起的 additive 动画；
文章把它列为这个问题的早期公开解法。

代价是：一次只能修一段飞行，且用户中途再按住时偏移要在约 80 ms 内让出。

**为什么 9 行网格里「每一行都是一个完整的窗口」。**
如果让每一行追随窗口对应的那一行，行只能滞后于窗口，不能领先。它拟合得出打开，但对关闭给出
的最优解是「不变形」，与观察不符 —— 关闭时图标一侧的行在宽度上先收窄。让每行都是完整窗口，
response 乘以 `f(ν)`，因子小于 1 的行领先、大于 1 的滞后，两个方向都表达得出来。

**为什么关闭时远端行的因子要钳到 1。**
不钳的话它们在窗口落地后还要再走约 300 ms，图标在此期间是歪的。拟合残差两种做法相同，
所以按「与窗口同时落地」来。

**为什么运动时钟要限步长。**
闭式求值按真实时间算，主线程停顿后下一帧会一次性补齐停顿期间的全部位移 —— 那是一次跳跃。
每帧至多前进 2.5 个帧间隔，超出的扣下不补，停顿就表现为「全部属性同时暂停、同时继续」，
它们之间的相对关系不变。

## 测试

都不碰手机：

```sh
./tools/host_test.sh
```

- `HostTest.java`（53 项）：跑真正要发货的那份 Java —— 闭式解、重定目标连续性、幅值单调、
  滞回对噪声、二次拟合消偏差、有界时钟、1.26% 屏幕宽的拟合残差、打断时位置与速度连续、
  仲裁优先级、一条完整上滑跑 120 帧。
- `verify_motion.py`（46 项）：用 Python 独立重算文章里的每一个数 —— λ = 13.8629、
  T95 = 216.1 ms、ω = 1.58λ、到达 90/95/99% 为 177/216/302 ms、A² 单调不增、
  39.2 ms 滞后被扣下。

补丁工具自身的机械部分：

```sh
python3 ksu-hypermotion/tools/sf_patch.py --selftest
```

它用一段人造文本验证「找到唯一一处、边界正确、超长拒绝、重复候选拒绝」。**不是**真机固件样本。

## 限制

- **变形那一半是实验性的**，且只对构建时那份 SurfaceFlinger 有效。OTA 之后必须重打；
  `post-fs-data.sh` 会在 SHA 失配时自动退回原厂。
- 加法偏移一次只处理一段活跃的修正。真正的并行需要结构化接管，那还没接入。
- 用户拖动到中途重新按住时，偏移在约 80 ms 内收掉，位置可能有一点点滑动。
- 未在真机上验证。所有「可用」的判断来自引擎层面的测试与代码走查，不是设备实测。
  这句话在有人跑通真机并留下证据之前都会留在这里。

## 致谢与来源

- 设计、公式、测量值全部来自小翁同学丶的
  [《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》](https://blog.kev1nweng.space/zh/posts/gesture-motion/)（2026-12-08）。
  文章本身是研究与工程结合的产物，这个仓库只是把它落到一个具体的系统上。
- 文章引用的参考实现（Nothing OS 的另一套做法）与逐帧测量方法：
  [kev1nweng/NothingKit](https://github.com/kev1nweng/NothingKit)。
  本仓库没有复制它的代码，但 `M_OPEN` / `M_CLOSE` 的取值与「两行拟合、按残差择优」的做法
  与它一致 —— 那些是从同一批测量里得出来的。
- HyperOS 3 手势层的类名证据来自社区逆向（`OS3.0.307.0.WNCCNXM`，Android 16），
  见 [docs/HYPEROS3.md](docs/HYPEROS3.md)。

## 许可

代码：MIT（见 [LICENSE](LICENSE)）。
文章的文字与图形不属于本仓库，转载请找原作者。
