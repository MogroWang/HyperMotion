# 签名

`debug.jks` 由 `apk/build.sh` 首次运行时自动生成，用于自用调试。它的口令是 `android`，
公开写在脚本里 —— **不要用它发布任何东西**。

发布版：把自己签名的 `release.jks` 放到这个目录，口令写进 `password`（或设环境变量
`KEYSTORE_PASSWORD`），别名默认 `hypermotion`，然后：

```sh
./apk/build.sh --release
```

`*.jks`、`password` 都在 `.gitignore` 里 —— 别让它们进仓库。
