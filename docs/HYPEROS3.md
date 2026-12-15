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

这些**没有一个**被模块依赖。硬挂上去的后果是「某个固件版本上静默失效」，比不挂更糟 ——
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
（`android` 只覆盖它那些 `android:process=":ui"` 的组件）。

**现在 `scope.list` 是两个包（1.0.0-beta.8 起）：**

```
com.miui.home
system
```

`system` 是必需的：窗口过渡的矩阵是窗口管理器在 system_server 里写的，1.2.x 只勾前两个，
那段写入模块永远看不到 —— 「开了没效果」最常见的原因就是它。入口是
`Module.onSystemServerStarting`（API 102），装的是 `SystemServerHooks`：**只挂 `TransactionHooks`
认领的事务写入点（`WritePoints` 分类表），不碰触摸、不引用任何 ROM 私有类**，
和桌面那份共用 `xposed/TransactionHooks`。那边出问题只能重启整机，所以设置页的高级设置里
留了「注入 system_server」的单独开关。

**SystemUI 已移出作用域。** 它进程里原先只挂了 `View.dispatchTouchEvent` 收触摸、返回 0 个写入点；
每个进程各有一份静态状态，SystemUI 收到的触摸服务不了桌面或 system_server，只多一条热路径
hook 和与 SystemUI 美化模块（HyperCeiler / HyperLight / 控制中心主题等）的接触面。升级后
请在模块管理器里确认只勾上面两个。

**接管的两条护栏（`core/TakeoverPolicy`）**：三个系统动画倍率（窗口 / 过渡 / 动画程序）不是
1×（含无障碍「移除动画」置 0）时，`MotionRuntime` 自动停用接管、只留加法偏移；带裁剪通道的
图层裁剪没有覆盖视口 85% 以上（疑似小窗 / 分屏 / PiP）时不接管。诊断里会打印当前倍率与
「接管可用 / 已停用接管」。

子进程（如 `com.miui.home:recents`）照常注入：每个进程各有一份静态状态，互不影响；
`staticScope=true`，用户不要手动加范围外的包。

## 五、拿到新固件时的排查顺序

```sh
# 0) 先确认注入本身成立
adb logcat -s HyperMotion | head -50
#    应当看到：装入 com.miui.home（HyperOS Vx.y，Android 36，总开关 开，…）
#    以及：解析到「手势区（边缘返回）」→ com.miui.home.recents.GestureStubView
#    重启手机之后还应当看到：system_server 已注入：Android 36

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

**先分清「没注入」和「注入了但没动过」。** 旧版这两件事在设置页上长得一模一样：
心跳写在 `onFrame` 里，而帧循环只在触摸之后的 1.2 s 内跑 —— 空闲设备上本来就没有心跳。
现在诊断页把它们拆开：

| 看到 | 含义 | 下一步 |
|---|---|---|
| 「未装入」 | 这个进程里根本没有模块 | 查作用域 / 重启进程 / 框架版本（API 102） |
| 「装入 X 前 · 存活 Y 秒前」 | 模块在，且还活着 | 继续看下一行 |
| 「最后一帧：还没跑过」或很旧 | **正常**（还没动过，或早已静止） | 滑一下桌面再看；帧循环只在有活动时跑 |
| 「已降级：…」 | 某条路径连续出错三次，已退回旁路 | 按括号里的原因查，日志里有完整栈 |

再看日志里有没有这几行，缺哪一行就往下查（每个进程各打各的，system_server 那几行要在
重启手机之后才有）：

| 日志 | 说明 | 缺了意味着 |
|---|---|---|
| `装入 com.miui.home（HyperOS …，总开关 开，…）` | 框架把模块注入了主进程 | 作用域没勾对 / 没重启桌面 / 框架不支持 API 102 |
| `system_server 已注入：Android 36` + `装入 system（…）` | system_server 那份装上了 | 作用域里没勾 `system`，或勾了没重启手机 |
| `事务写入点：认出 N 个：…；挂上 M 个` | 按重载逐个挂，`setMatrix` 的三个重载 + `setScale` + position/alpha/geometry/crop | M < N 说明有写入点没挂上；N = 0 说明这个固件的 `Transaction` 上没有这些方法 |
| `检测到打开过渡，开始接管` | 接管真的开始了（点图标也会走到这里） | 判据没满足：缩放要 < 0.75、连续两帧放大、写过 ≥ 3 次、速度为正；或系统动画倍率不是 1×（日志里有 `已停用接管`）；或裁剪小于视口（verbose 日志：`跳过接管：裁剪 … 小于视口`） |
| `触摸观察：InputEventReceiver.dispatchInputEvent 已挂` | 松手时刻能精确到帧 | 没这行且回退也失败 → 看「触摸观察没挂上」；`松手 0` 同时检查桌面/system_server 是否都注入（system_server 需要重启手机） |
| `松手 layer=… v=(…) px/s` | 松手时找到了「正在动的图层」 | 见下 |

`松手` 那行出现之后，紧跟着应该是两种之一：

- `起跳 Δv=(…) px/s` —— 正常，偏移开始工作。
- `Δv 可以忽略` —— 系统的曲线本来就带着手指的速度，没有可修的东西。
- `松手：没有正在动的图层，不介入` —— 说明过渡不是由这份代码能看到的写入驱动的：
  旧版这多半意味着「写在 system_server 里」，现在那边也挂了同样的 hook；
  `setMatrix` 的三个重载、`setScale`、`setCrop` 都认领了；如果两个作用域仍然都看不到，
  就是这个固件用了别的路径，得重新摸。

## 五·五、重启作用域

别用 `killall` / `pkill -f`：

- toybox 的 `killall` 按进程名（comm）匹配，comm 被截到 15 个字符，
  `com.android.systemui` 有 20 个 —— 必然「找不到进程」；
- `pkill -f com.miui.home` 会匹配到**我们自己那条 su 命令行**（参数里就带着这个包名），
  把自己的 shell 杀掉，整条命令以非零码收场，于是被报成「root 不可用」。

设置页的按钮走 `ui/RootShell.restartProcess`：先 `pidof` 拿 pid 再 `kill`，让系统自己把桌面与
SystemUI 拉回来（被 `am force-stop` 的桌面不会自动重启）；杀不动时退到 `am force-stop`
（走 system_server 的 IPC，不依赖应用域的信号权限）；结果用 `HM_` 标记回传，避开 su 的横幅；
输出在独立线程里读，所以超时是真的 —— 旧实现先读输出再 `waitFor`，su 在等用户点「允许」时
线程永远卡在读上。

又补了三处，因为「报 su 无法运行」的最后一环其实不在命令上：

| 现象 | 真因 |
|---|---|
| 提示「没有可用的 su」 | 候选路径被 `File.canExecute()` 预筛掉了。KernelSU / APatch 的 su 常在 `/data/adb/ksu/bin/su`、`/data/adb/ap/bin/su`，或当前域 stat 不到可执行位 —— 一个都没进循环。现在每条都真的 exec 一次 |
| 报 `error=2` / `error=13` | 子进程拿的是应用自己的 `PATH`。现在显式加上 `/debug_ramdisk`、`/data/adb/ksu/bin` 等（前缀，不覆盖），`pidof` / `kill` / `am` 也跟着能找到 |
| 只说「失败」，不知道卡在哪 | 现在每次尝试的「路径 + 写法 → errno / 输出」都在 `Result.trail` 里，`classification()` 会翻成「没装 root / 没授权 / 这个域不能执行 su / 管理器没响应」 |

**没有 root 也不至于无解。** 第二条路是让注入进程自己退出：设置页把 `restart_request` 与包名
写进远程设置，注入进程的存活线程（本来就有，每 2 s 一次）看到比自己 `bootAt` 新的请求就
`Process.killProcess(myPid())`。系统会把这个进程拉回来，模块跟着重新装入。`system_server`
不在其中 —— 那个只能重启手机，界面上就是这么说的。

这三条判据取代了最早那版里「看起来什么都没发生」的沉默 —— 那时候有三个 bug
（`lastWriteNanos` 从未赋值、两套时间基混用、矩阵复合顺序错）让整条链根本跑不到这里，
细节见 CHANGELOG。旧版的「开了没效果」则是三件事叠在一起：作用域缺 `system`、
总开关从没被读过、偏移被写到了每一层 —— 见 CHANGELOG。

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
      现在写变形的那一段已经接上（`Takeover.writeGenie` → 同一事务的 `setStretchEffect`），
      但没有真机证据，所以仍标实验性，并且由 `persist.hypermotion.sf` 挡着不往原厂合成器写。
- [ ] 桌面缩放 / 背景模糊的通道（`Arbiter.ChannelId.LAUNCHER_SCALE` / `WALLPAPER_BLUR` 已就位，
      但还没有写入端）。
