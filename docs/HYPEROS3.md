# HyperOS 3 适配笔记

写给下一个要改适配的人 —— 包括未来的我。这里记：哪些是<b>有证据的</b>、哪些是<b>候选</b>、
以及拿到一台新机器/新固件时该按什么顺序查。

## 一、前提

| 项 | 值 | 证据 |
|---|---|---|
| HyperOS 3 底层 | Android 16（部分中低端机型为 Android 15） | 多方公开资料一致 |
| 桌面包名 | `com.miui.home`（`MiuiHome.apk`） | 拆包可见 |
| SystemUI 包名 | `com.android.systemui` | 同上 |
| 模块最低 SDK | 34 | 自定（更老的版本未测） |

模块运行时用 `ro.mi.os.version.name` 判断是不是 HyperOS，读不到时只记一行警告，不阻断。

**框架要求**：libxposed **API 102**（`minApiVersion=102`）。入口在
`META-INF/xposed/java_init.list`，元数据在 `module.prop`，作用域在 `scope.list`。
只支持 legacy `de.robv` API 的旧 LSPosed 装不上这个模块 —— 要用 LSPosed 2 或 Vector。

**框架要求**：libxposed **API 102**（`minApiVersion=102`）。入口在
`META-INF/xposed/java_init.list`，元数据在 `module.prop`，作用域在 `scope.list`。
只支持 legacy `de.robv` API 的旧 LSPosed 装不上这个模块 —— 要用 LSPosed 2 或 Vector。

## 二、有实证的部分

来源：社区对小米 14 官方全量包 `OS3.0.307.0.WNCCNXM`（Android 16）的反编译 + 交叉验证。
**不是**小米的源码，是等价推断。

| 类 / 方法 | 用途 | 模块用它做什么 |
|---|---|---|
| `com.miui.home.recents.GestureStubView` | 边缘返回手势的那两个贴边窗口 | 只做存活探针：证明注入到了桌面进程 |
| `com.miui.home.recents.BaseRecentsImpl#initGestureStub()` | 创建左右各一个 GestureStubView | 探针：它跑过就说明 HyperOS 的手势区就绪 |

还有一条对设计有影响的结论：**边缘返回不在 SystemUI，而是桌面进程里一个贴边的普通窗口**
（type 2027 / `TYPE_MAGNIFICATION_OVERLAY`）。这解释了为什么 `systemGestureExclusionRects`
对它无效。对动画模块来说，这意味着「手势条跟随手指」这类效果要在桌面进程里做，不是在 SystemUI。

## 三、候选（未验证）

小米的过渡实现历来不叫同一个名字，所以 `xposed/Targets.java` 里给的是谱系：

```
com.miui.home.launcher.Launcher
com.miui.home.recents.RecentsActivity / BaseRecentsActivity
com.miui.home.launcher.anim.LaunchAnimator
com.miui.home.recents.anim.RecentsAnimHelper
com.miui.home.launcher.anim.AppLaunchAnimator
com.miui.home.common.utils.AnimUtils / com.miui.home.launcher.Utilities
```

这些**没有一个**被 1.0.0 依赖。硬挂上去的后果是「某个固件版本上静默失效」，比不挂更糟 ——
用户会以为模块坏了。所以默认路径是 ROM 无关的加法偏移。

## 四、为什么不依赖 ROM 类也能有效果

`SurfaceControl$Transaction` 的 `setMatrix` / `setPosition` / `setAlpha` 是任何启动器都要经过的
公共面（虽然标 `@hide`，但签名多年稳定）。从这条缝里能看到：

- 哪个图层在动（每帧写入最多的那个）
- 它现在的位置、缩放
- 它这几帧的速度（最小二乘 + 二次拟合）

松手时把「窗口在屏幕上的速度」与「系统新曲线起步的速度」之差做成一个衰减的偏移叠上去，
位置与速度就都连续了 —— 这正是 UIKit 从 iOS 8 起的 additive 动画。它的好处是<b>不需要知道
系统曲线是什么、终点在哪</b>。

代价写在 README 的「限制」里：一次只能修一段、用户中途再按住时要快速让出。

## 四·五、作用域怎么写

API 102 里，system_server 的正确写法是**虚拟包名 `system`**，不是 `android`
（`android` 只覆盖它那些 `android:process=":ui"` 的组件）。这一版不需要 system_server，
所以 `scope.list` 只有两个包：

```
com.miui.home
com.android.systemui
```

要加 system_server 时，往 `scope.list` 加一行 `system`，并在
`Module.onSystemServerStarting` 里做事 —— 那里出问题要重启整机，慎用。

## 四·五、作用域怎么写

API 102 里，system_server 的正确写法是**虚拟包名 `system`**，不是 `android`
（`android` 只覆盖它那些 `android:process=":ui"` 的组件）。这一版不需要 system_server，
所以 `scope.list` 只有两个包：

```
com.miui.home
com.android.systemui
```

要加 system_server 时，往 `scope.list` 加一行 `system`，并在
`Module.onSystemServerStarting` 里做事 —— 那里出问题要重启整机，慎用。

## 五、拿到新固件时的排查顺序

```sh
# 0) 先确认注入本身成立
adb logcat -s HyperMotion | head -50
#    应当看到：装入 com.miui.home（HyperOS Vx.y，Android 36，模式 auto）
#    以及：解析到「手势区（边缘返回）」→ com.miui.home.recents.GestureStubView

# 1) 桌面里的分辨率
adb shell su -c 'dumpsys window windows | grep -i "GestureStub\|NavigationBar"'

# 2) 过渡期间图层在动吗（在桌面上滑一次，同时跑）
adb shell su -c 'dumpsys SurfaceFlinger --list | head -40'

# 3) 帧时序：有没有掉帧、掉在哪
adb shell su -c 'atrace gfx view --async_start -b 8m'
#    ……操作几次……
adb shell su -c 'atrace --async_stop -b 8m -o /data/local/tmp/gfx.trace'
adb pull /data/local/tmp/gfx.trace

# 4) 哪个进程在写这个图层
#    把 LOG_VERBOSE 打开（设置页「详细日志」），松手时会打印：
#    松手：layer=… v=(…) px/s, vs=… /s, m0=(…) s=…
#    起跳：Δv=(…) px/s, Δs=… /s, response=… ms
```

如果第 4 步的 `Δv` 一直是 0 附近，说明系统的曲线本来就跟手 —— 那这台机器不需要修，
把「加法偏移」关掉即可。

### 「开了没效果」怎么定位

先看日志里有没有这三行，缺哪一行就往下查：

| 日志 | 说明 | 缺了意味着 |
|---|---|---|
| `装入 com.miui.home（HyperOS …）` | 框架把模块注入了主进程 | 作用域没勾对 / 没重启桌面 / 框架不支持 API 102 |
| `已挂 Transaction.setMatrix` | 真正干活的 hook 装上了 | 这个固件的窗口过渡不走 `setMatrix`，看 `setPosition` 那行 |
| `松手 layer=… v=(…) px/s` | 松手时找到了「正在动的图层」 | 见下 |

`松手` 那行出现之后，紧跟着应该是两种之一：

- `起跳 Δv=(…) px/s` —— 正常，偏移开始工作。
- `Δv 可以忽略` —— 系统的曲线本来就带着手指的速度，没有可修的东西。
- `松手：没有正在动的图层，不介入` —— 说明过渡不是由这份代码能看到的写入驱动的：
  可能窗口过渡跑在 system_server（那就得把 `system` 放进 scope 并在那边挂同样的 hook），
  也可能这个固件用的是 `setPosition` 之外的路径。

这三条判据取代了 1.0.0 里「看起来什么都没发生」的沉默 —— 那时候有三个 bug
（`lastWriteNanos` 从未赋值、两套时间基混用、矩阵复合顺序错）让整条链根本跑不到这里，
细节见 CHANGELOG 的 1.1.0。

### 「开了没效果」怎么定位

先看日志里有没有这三行，缺哪一行就往下查：

| 日志 | 说明 | 缺了意味着 |
|---|---|---|
| `装入 com.miui.home（HyperOS …）` | 框架把模块注入了主进程 | 作用域没勾对 / 没重启桌面 / 框架不支持 API 102 |
| `已挂 Transaction.setMatrix` | 真正干活的 hook 装上了 | 这个固件的窗口过渡不走 `setMatrix`，看 `setPosition` 那行 |
| `松手 layer=… v=(…) px/s` | 松手时找到了「正在动的图层」 | 见下 |

`松手` 那行出现之后，紧跟着应该是两种之一：

- `起跳 Δv=(…) px/s` —— 正常，偏移开始工作。
- `Δv 可以忽略` —— 系统的曲线本来就带着手指的速度，没有可修的东西。
- `松手：没有正在动的图层，不介入` —— 说明过渡不是由这份代码能看到的写入驱动的：
  可能窗口过渡跑在 system_server（那就得把 `system` 放进 scope 并在那边挂同样的 hook），
  也可能这个固件用的是 `setPosition` 之外的路径。

这三条判据取代了 1.0.0 里「看起来什么都没发生」的沉默 —— 那时候有三个 bug
（`lastWriteNanos` 从未赋值、两套时间基混用、矩阵复合顺序错）让整条链根本跑不到这里，
细节见 CHANGELOG 的 1.1.0。

## 六、要接结构化接管时

目标：某段飞行完全由 `WindowMotion` 驱动（含 9 行变形、并行、落地补偿）。

需要的三样东西，都得由固件适配层给出：

1. **起点的图层**：`SurfaceControl` 引用（`LayerWatch` 的 hot layer 就是）。
2. **终点矩形**：全屏 = 显示边界；回桌面 = 图标矩形。
3. **图标矩形**：桌面侧的图标位置，通常在桌面自己的图标模型里。

拿到之后，契约是：

```java
FlightRecord f = controller.beginFlight(FlightRecord.Kind.CLOSE);
f.icon.set(...);                       // 图标在未缩放桌面坐标里的矩形
double g = Genie.g(f.icon.centerY(), f.from);  // 慢行在哪一侧
f.motion.start(f.from, f.to, vx, vy, vw, tau, spec.windowParams(), g, false, spec);
```

然后每帧 `motion.evaluate(tau, spec)`，把 `motion.rect` 写进 `Transaction.setMatrix`，
把 `motion.genieShape()` + `motion.genieSign` 交给 `Sf.setGenie`。

**做完必须验证**：`motion.isSettled(spec)` 为真时，`rect` 与目标矩形的四边都在 1 px 内 ——
这是「旧表示可以移除」的前提。没有这条，图标会在交接那一帧闪一下。

## 七、待办

- [ ] 在真机上用 Perfetto FrameTimeline 对齐「动画自身的记录」与「合成器实际呈现」，把异常
      定位到帧和写入者（文章第十节，仓库里唯一缺的一环）。
- [ ] 结构化接管：先在一台机器上把 `LaunchAnimator` 一族的签名记下来，写进
      `Targets` 的候选表并升到 `VERIFIED`。
- [ ] genie 着色的 uniform 映射在目标固件上核对（`sf_patch.py --print-stock` 会打印原厂着色器）。
- [ ] 桌面缩放 / 背景模糊的通道（`Arbiter.ChannelId.LAUNCHER_SCALE` / `WALLPAPER_BLUR` 已就位，
      但还没有写入端）。
