# 更新日志

本项目遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [1.0.0] — 2026-12-11

首个版本。把《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》里的设计
实现成 HyperOS 3（Android 16）上的一个 root 模块。

### 新增

**运动引擎（`apk/src/java/.../core`，纯 Java，无 Android 依赖）**

- 临界阻尼弹簧的闭式求值：`Spring`，含欠阻尼 / 过阻尼分支，支持在任意时刻重定目标且位置与
  速度精确连续。
- 与设计稿的对齐：`SpringAlign` 用牛顿法解 `ln(1+(ω−u)T95) − ω·T95 + ln20 = 0`，把 easeOutExpo
  换成带上松手速率的弹簧（静止松手 ω ≈ 1.58λ）。
- 单一写入者：`Channel`，只允许 `retarget` / `follow` / `jump` 三种操作，`jump` 必须写原因。
- 事实与仲裁：`Facts` + `Arbiter`，模块只报告事实，目标由一张优先级表给出。
- 有界运动时钟：`MotionClock`，每帧至多前进 2.5 个帧间隔，滞后被扣下而不是一帧补齐。
- 停住判定：`Hysteresis`（施密特触发器），替代会被噪声反复翻转的逐帧阈值。
- 速度估计：`VelocityFit`，最小二乘直线 + 二次拟合（消掉减速对象的末端速度偏差）。
- 变形：`Genie`（g / e(ν) / f(ν) / 9 行拟合到 2 行的闭式最小二乘）+ `WindowMotion`
  （每行一个完整窗口，可打断、可反转、与窗口同时落地）。
- 飞行记录：`FlightRecord`，每段飞行各自开始结束，带代号以丢弃迟到的结束通知。

**注入层（`apk/src/java/.../xposed`、`.../rt`）**

- 加法偏移（`Additive` + `LayerWatch`）：只补一个衰减的误差项，不替换系统的曲线 ——
  不依赖任何固件类名，装上去就有效果。
- 观察 `SurfaceControl$Transaction` 的 setMatrix / setPosition / setAlpha，改写时换副本，
  不动调用方的对象。
- 触摸时间戳取自 `ViewRootImpl#dispatchInputEvent`，精确到帧。
- 目标解析（`Targets`）：候选表按实证等级分层，解析结果进诊断报告；解析失败只是退回加法偏移。
- 出错降级：连续三次异常自动退回旁路，效果等同未修改的系统。

**界面**

- 设置页：总开关、四个弹簧参数、停顿阈值与滞回带、详细日志。
- 运动演示（`DemoActivity`）：文章图 1 的本地复刻，8 个情境、慢放 ×4、逐行显示。
  它跑的是同一套引擎，所以可以在不 root、不打补丁的情况下先确认观感。

**配套 root 模块（`ksu-hypermotion`）**

- genie 变形着色器 `sksl/sf_genie.sksl`（SkSL，替换 SurfaceFlinger 的逐图层拉伸着色器）。
- `tools/sf_patch.py`：按内容定位并原地替换，找不到 / 找到多处 / 塞不下都直接中止；
  自带机械部分的自检。
- 三道保险：disable 标志、pending 未清则退回、SHA-256 失配则退回。

**持续集成**

- `.github/workflows/build.yml`：`test`（两套断言 + 补丁工具自检）→ `apk`（SDK 工具链出包、
  校验签名与「桩未打包」）→ `release`（`v*` tag 时自动发布）。
- 版本号按 tag 注入；发布签名读 secrets，缺失时退回调试签名。

**测试**

- `tools/HostTest.java`：53 项断言，在主机 JVM 上跑真正要发货的那份 Java。
- `tools/verify_motion.py`：46 项检查，用 Python 独立重算文章里的每一个数
  （λ、T95、1.58λ、177/216/302 ms、幅值单调、2% 拟合残差、39.2 ms 滞后）。

### 已知限制

- genie 变形需要配套的 SurfaceFlinger 补丁，且**只对构建时那份固件有效**；着色器里的
  uniform 映射是按 AOSP 字段语义推出的假设，需在目标固件上核对。不打补丁时窗口以矩形飞行。
- 结构化接管（用 `WindowMotion` 完整驱动某段飞行）需要固件里的过渡类，1.0.0 未接入：
  小米的 `LaunchAnimator` 一族逐版本改名，硬挂上去只会「某个版本静默失效」。
  加法偏移这条路不依赖它，是默认发货路径。
- 加法偏移一次只处理一段活跃的修正（并行飞行需要结构化接管）。
- 用户中途重新按住屏幕时，偏移会在约 80 ms 内收掉，位置可能有一点点滑动。

### 来源

文章《[如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统](https://blog.kev1nweng.space/zh/posts/gesture-motion/)》
（小翁同学丶，2026-12-08）。本文档中的公式、测量值与结论均出自该文；实现上的取舍在
`docs/ARCHITECTURE.md` 里逐节标注。
