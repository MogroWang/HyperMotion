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

## 三道保险

`post-fs-data.sh` 每次开机先核对 SHA-256，任何一道不过就保持原厂：

1. `/data/adb/hypermotion_sf/disable` 存在（用户关掉了，或上次自动退回）。
2. `/data/adb/hypermotion_sf/pending` 还在 ⇒ 上一次打过补丁的开机**没走完**（SurfaceFlinger
   起来后没撑过 60 s），本次直接退回原厂。
3. 本机 surfaceflinger 的 SHA-256 与构建时记录的不一致（OTA 过）。

`service.sh` 在 `sys.boot_completed=1` 之后再等 60 s，确认 `pidof surfaceflinger` 存在，
才清掉 `pending`。

日志：`/data/adb/hypermotion_sf/log`。手动关掉：`touch /data/adb/hypermotion_sf/disable`，
下次开机生效；打开：删掉那个文件。

## 两个已知的坑（都踩过）

- `/data` 是 `nosuid`，init 从那里 exec surfaceflinger 会被 SELinux 拒（`execute_no_trans`），
  SF 根本起不来。所以挂载点要 `mount -o remount,suid /data`，并且要用 toybox 的 `mount` ——
  busybox 的 remount 在 post-fs-data 阶段会失败。
- 不要在开机后热重启 SurfaceFlinger：`ctl.restart surfaceflinger` 会连带重启 zygote，
  反复几次会让 Zygisk 自己停掉，模块的 hook 也就跟着没了。

## 实验性

这一半是**实验性**的，原因写在根目录 README 的「限制」一节：着色器里的 uniform 映射是按 AOSP
的字段语义推出来的假设，需要在目标固件上核对；另外这段文本能不能塞进原厂那个字符串槽，
取决于固件。塞不下时 `sf_patch.py` 会明确拒绝并给出差多少字节。

**不打这个模块也完全能用 HyperMotion.apk** —— 只是窗口以矩形飞行，没有「倒进图标」的形状。
