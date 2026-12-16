这个目录不是空的：放的是 APK 设置页「一键安装变形着色器补丁」要用的内置资源。

- sf_genie.sksl：与 ksu-hypermotion/sksl/sf_genie.sksl 完全同一份着色器（host_test.sh 会 cmp）；
- sf_module/customize.sh、post-fs-data.sh、service.sh、uninstall.sh：
  与 ksu-hypermotion/ 根目录的模块脚本完全同一份（host_test.sh 会逐个 cmp）。

APK 在手机上读本机原厂 /system/bin/surfaceflinger、用 core/ShaderPatch 打着色器，
再把这些脚本写成 /data/adb/modules/hypermotion_sf/ 模块目录，并写入 proto（着色器协议版本 2）
与 shader.sha256。系统属性 persist.hypermotion.sf 的值 = 已通过开机映射校验的协议号；
运行时只在该值与本次开机的 sys.hypermotion.sf 同为 2 时才发变形参数。改脚本或着色器时，两边必须同步。

libxposed API 102 的入口不在这里：见同级的 src/resources/META-INF/xposed/
java_init.list / scope.list / module.prop。不要放 assets/xposed_init ——
那是 legacy API 的入口，留着会让同时支持两套 API 的框架重复加载模块。
