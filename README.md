# HyperMotion

[![build](https://github.com/MogroWang/HyperMotion/actions/workflows/build.yml/badge.svg)](https://github.com/MogroWang/HyperMotion/actions/workflows/build.yml)

把手势动画换成**会带手指速度的临界阻尼弹簧**，让「连贯、可打断、可并行」同时成立。
做成 HyperOS 3（Android 16）上的一个 root 模块。

想法、公式与测量值全部来自 **小翁同学丶** 的文章
[《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》](https://blog.kev1nweng.space/zh/posts/gesture-motion/)（2026-12-08）。
本仓库把那篇文章的设计约束落到 Android 上；先读文章，再看代码，会顺很多。

---

## 它做什么

- **运动不再由时长描述。** 松手、打断、掉头，都是同一根弹簧在任意一帧重定目标：位置与速度连续，
  不掉速、不等待当前动画结束。
- **每个属性只有一个写入者。** 桌面的缩放、模糊、图标透明度各走一条通道，目标由一张优先级表仲裁，
  不会出现两个模块在同一帧抢着写。
- **先看演示，再决定装不装。** App 里的「运动演示」跑的是同一套引擎：24 行网格、真实变形、
  8 个情境、可自己上手拖。不 root 也能确认手感是不是你想要的。

## 需要

- HyperOS 3（Android 16），部分 Android 15 机型也可
- root：KernelSU / Magisk / APatch
- LSPosed 或 Vector（支持 **libxposed API 102**）

## 安装

1. 从 [Releases](https://github.com/MogroWang/HyperMotion/releases) 下载 `HyperMotion.apk`，直接覆盖安装。
   **签名固定**，升级不用卸载。
2. 在模块管理器里启用，勾选三个作用域：

   | 作用域 | 显示名 | 说明 |
   |---|---|---|
   | `com.miui.home` | 系统桌面 | 手势、图标、桌面缩放 |
   | `com.android.systemui` | 系统界面 | 触摸时间戳 |
   | `system` | 系统框架 | 窗口过渡的矩阵在这里写，必需 |

3. 打开 HyperMotion，点「重启作用域」。桌面与系统界面会重启一次，屏幕黑一两秒。
   `system` 那部分要重启手机才生效。
4. 回到设置页看「运行环境」：root、模块管理器、安装权限三项都应是绿点。

> 没有 root 就没有注入；App 会把原因写出来，并给出去授权的入口。

## 检查更新

「关于」页可以检查 GitHub Release、看完整版本列表、下载并拉起系统安装器。
国内直连 GitHub 常常超时，默认走 **gh-proxy**（只作用于下载，版本列表仍然直连）。

版本号规则：

- `x.y.z` → 正式版（Release）
- `x.y.z-beta.N` → 预发布（Pre-Release）

`versionCode` 的末位就是 beta 号：`1.0.0-beta.5 → 10005`，正式版固定占末位 9（`1.0.0 → 10009`）。
同一版本的 beta 永远小于正式版，可以直接覆盖安装。

## 设置

- **手感**：顶部一块循环播放的预览（可暂停）、启用、风格预设（标准 / 跟手 / 柔和 / 轻快）、
  动画速度、跟手强度、窗口变形。
- **高级**：加法偏移、接管打开动画、注入 system_server、四根 response。
- **诊断**：用 root 读模块自己的日志（tag `HyperMotion`）——装入了哪个进程（pid 还活着吗）、
  认领到哪些图层写入点、**实时的写入 / 松手 / 接管计数**、有没有降级、进程里跑的是哪一版。远程设置是只读的，所以诊断不走设置；
  升级 App 不会换掉已经在跑的进程，日志里的版本和当前不一致就点「重启作用域」。
- **重启手机**（诊断页）：system_server 里的旧代码只有重启整机才会换掉。
- **重启手机**（诊断页）：system_server 里的旧代码只有重启整机才会换掉。
- **外观**：跟随壁纸取色（Monet），可关掉退回固定紫调。
- **外观**：跟随壁纸取色（Monet），可关掉退回固定紫调。
- **关于**：版本、更新、来源与许可。

设置改完要「重启作用域」；App 里会留一条提示，不需要自己记。

## 演示

「运动演示」是文章图 1 的本地复刻：

- 窗口沿纵向分 24 行，每行一个完整窗口、一根自己的弹簧；
- 内容烘焙成一张位图，每帧只算 `drawBitmapMesh` 的顶点，形状与合成器里的着色器逐项对应；
- 收进图标时内容淡出、图标交叉淡入，圆角从全屏圆角一路收到图标圆角；
- 8 个情境：慢慢回家、快速上甩、拖到一半放回、飞行途中掉头、刚点开就上滑、一个落地一个打开、超高速连点、只打开；
- 也能自己上手：点图标打开，按住窗口往家的方向拖，飞行途中再按住就是打断。

## 构建

不需要 Gradle，只要 JDK 17+ 与 Android SDK（platform 36 / build-tools 36）。

```sh
./tools/host_test.sh     # 纯 Java 断言 + Python 参考实现 + 版本号一致性
./apk/build.sh           # 出 out/HyperMotion.apk（调试签名，可覆盖安装）
```

版本号只有一个来源：`apk/version.properties`。CI 按它决定发预发布还是正式版。

## 边界

- **窗口变形（genie）是实验性的**：要按你自己的固件构建 `ksu-hypermotion` 里的
  SurfaceFlinger 补丁；没打补丁时模块一次 `setStretchEffect` 都不会写，窗口以矩形飞行。
- **接管打开动画**默认开，它直接改写图层矩阵 —— 认错图层会让窗口飞错方向，遇到就关掉。
- **没有在真机上验证。** 所有「可用」的判断来自引擎层测试、代码走查与社区反馈，
  不是设备实测。有人跑通并留下证据之前，这句话都会留在这里。

## 致谢

- 设计、公式、测量值：[小翁同学丶 · 如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统](https://blog.kev1nweng.space/zh/posts/gesture-motion/)
- 参考实现：[kev1nweng/NothingKit](https://github.com/kev1nweng/NothingKit)
- 代码以 MIT 发布；文章的文字与图形不属于本仓库。
