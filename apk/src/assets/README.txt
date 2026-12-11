这个目录刻意是空的。

libxposed API 102 的入口不在这里：见同级的 src/resources/META-INF/xposed/
java_init.list / scope.list / module.prop。不要放 assets/xposed_init ——
那是 legacy API 的入口，留着会让同时支持两套 API 的框架重复加载模块。
