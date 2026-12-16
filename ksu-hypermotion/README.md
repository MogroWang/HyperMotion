# ksu-hypermotion · 变形着色器

配套 HyperMotion.apk 的 root 模块。它只做一件事：把 SurfaceFlinger 里那个**逐图层的过滚动
拉伸着色器**换成能画 genie 变形的那一段。窗口的位置、缩放、松手速度全在 apk 侧，这里只管形状。

- 需要 **KernelSU**（或 Magisk）。KernelSU 3.x 还需要一个 metamodule 才能挂载模块文件。
- 只对**你构建时用的那份 surfaceflinger 二进制**有效。换固件/OTA 之后必须重打。

## 为什么是改二进制而不是注入

文章里的结论是「变形只能由合成器画」：桌面应用对窗口图层能做的只有仿射变换与裁剪，逐行不同的
宽度不在其中。把窗口画面取回来自己画到网格上要多一次拷贝、晚一帧，而且内容与形状不再由同一次
提交决定。SurfaceFlinger 里恰好已经有一个逐图层着色器（列表过滚动用的拉伸），它的参数由
`SurfaceControl.Transaction#setStretchEffect` 设置，与图层的矩阵、裁剪在**同一个事务**里生效。
换掉它的源码，就白得了一个「和矩阵同帧生效」的逐图层着色器。

## 构建

```sh
# 原厂 binary（必须不是已挂载的补丁版；先 touch /data/adb/hypermotion_sf/disable 再重启）
adb pull /system/bin/surfaceflinger ./surfaceflinger

./build.sh ./surfaceflinger
# 如果 3.0 的拉伸着色器在图形库里，把库也拉下来一起传（设置页一键安装会自动找出实际目标）：
# ./build.sh ./surfaceflinger ./librenderengine.so
```

`tools/sf_patch.py` 按**内容**找目标：靠 `uMaxStretchIntensity` / `uOverscrollX` /
`uDistanceStretchedX` 这几个 uniform 名定位那段 SkSL，取 NUL 之间的整段文本，原地替换。
找不到、找到不止一处、或新着色器比原字符串长 —— 任何一种情况都直接中止，一个字节不写。

先看一眼原厂那段长什么样，核对 uniform 映射：

```sh
python3 tools/sf_patch.py --stock ./surfaceflinger --dry-run --print-stock
```

工具自身的机械部分（找串、NUL 边界、唯一性、长度上限）有一个自检：

```sh
python3 tools/sf_patch.py --selftest
```

它用一段人造文本跑，**不是**任何真机固件的样本 —— 真机上能不能成只能拿真包试。

## 安装

```sh
adb push ../out/hypermotion_sf.zip /data/local/tmp/
adb shell su -c 'ksud module install /data/local/tmp/hypermotion_sf.zip'
adb reboot
```

## 着色器协议与激活

模块目录里有两个协议文件，由安装器（设置页一键安装或 `build.sh`）写入：

- `proto`：着色器协议版本，现在是 **2**（`core/GeniePacket` 的行打包编码）。
- `shader.sha256`：装进去的那份着色器（去注释后）的 SHA-256，设置页用它判断补丁是不是旧版。

`persist.hypermotion.sf` 和本次开机才有效的 `sys.hypermotion.sf` 必须同时为 2，避免沿用上次启动的结果：

| 属性值 | 含义 | 新版 APK 的行为 |
|---|---|---|
| `2` | 新版协议补丁已被 `service.sh` 实测确认：运行中的 SurfaceFlinger 映射了它 | 发变形参数 |
| `1` | 旧版脚本写的「已挂载」——只证明挂载在，没验证映射 | 拒绝，安全降级（位置 / 缩放 / 接管照常，只是没有变形） |
| 其它 / `0` | 未确认、已卸载、挂载失败 | 不发 |

旧版 APK 只认 `1`，所以它看到新版补丁写的 `2` 也不会发变形参数。两个方向都拒绝错配。

## 三道保险 + 一次验证

`post-fs-data.sh` 每次开机先核对 SHA-256 与协议，任何一道不过就保持原厂：

1. `/data/adb/hypermotion_sf/disable` 存在（用户关掉了，或上次自动退回）。
2. `/data/adb/hypermotion_sf/pending` 还在 ⇒ 上一次打过补丁的开机**没走完**，本次直接退回原厂。
3. 本机 surfaceflinger 的 SHA-256 与构建时记录的不一致（OTA 过）；`proto` 不是脚本里的
   `PROTO`（旧协议补丁）；`mount.list` 里同一目标出现多次。

`post-fs-data.sh` 挂载后**不激活**属性（保持 0），只写 `pending` 与 `staged`。`service.sh` 在
`sys.boot_completed=1` 之后等 SurfaceFlinger 起来（最多 60 s）再等 60 s，然后逐项确认：

- `staged` 等于当前协议（这次开机确实通过了挂载校验）；`disable` 没有被写；`mount.list` 至少一项；
- 目标路径的字节仍是补丁版；
- `/proc/<pid>/maps` 里有一行路径是目标路径**或**模块里的源路径（bind 挂载下两种都可能），
  **设备号 + inode** 等于目标路径挂载后的 inode —— 这才证明运行中的 SurfaceFlinger 映射的是
  那份补丁版，而不是原厂或别的模块盖住的文件。

全部通过才写入并回读两个属性 并清掉 `pending` / `staged`。任何一项不过就
写 `disable`、清 `staged`、属性回 0（退回原厂，下次开机不再挂载）。

`/data` 的 `nosuid` 不整盘 remount：只对 `/system/bin/surfaceflinger` 那一条 bind 挂载单独
去掉 `nosuid`，并在 `/proc/self/mounts` 里确认生效，做不到就撤销挂载、保持原厂。

日志：`/data/adb/hypermotion_sf/log`。手动关掉：`touch /data/adb/hypermotion_sf/disable`，
下次开机生效；打开：删掉那个文件。

## 两个已知的坑（都踩过）

- 禁止把整个 `/data` 重新挂为 `suid`。单个文件的挂载验证失败就保留原厂。
- 不要在开机后热重启 SurfaceFlinger：`ctl.restart surfaceflinger` 会连带重启 zygote，
  反复几次会让 Zygisk 自己停掉，模块的 hook 也就跟着没了。

## 实验性

这一半是**实验性**的，原因写在根目录 README 的「限制」一节：着色器里的 uniform 映射是按 AOSP
的字段语义推出来的假设，需要在目标固件上核对；另外这段文本能不能塞进原厂那个字符串槽，
取决于固件。塞不下时 `sf_patch.py` 会明确拒绝并给出差多少字节。

**不装补丁也能用应用内演示** —— 只是窗口以矩形飞行，没有「倒进图标」的形状。
