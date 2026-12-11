# 签名

## 调试签名（跟着仓库走，固定不变）

`apk/keys/` 下是**故意提交进仓库**的调试密钥对：

| 文件 | 用途 |
| --- | --- |
| `debug-key.pk8` | apksigner 实际读取的私钥，DER 编码的 PKCS#8（无口令） |
| `debug-key.pem` | 同一把钥匙的 PEM 版本，留给人看 / 重新导出 |
| `debug-cert.pem` | 对应的证书，SHA-256 指纹 `1e3a6df5…fa671` |

`./apk/build.sh` 默认就用它签名，并在签完后核对指纹 —— 指纹和 `build.sh` 里钉的
`DEBUG_CERT_SHA256` 对不上就直接失败。

**为什么调试密钥要进仓库：** 1.3.0 之前，脚本每次找不到 keystore 就现生成一把，
于是每出一个新包证书都不同，装机时只能先卸载再装（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），
设置和模块状态全丢。现在换机器、换时间、换 CI 打出来的包逐字节相同，可以直接
`adb install -r` 覆盖。

**为什么是 `.pk8` 不是 `.pem`：** apksigner 的 `--key` 只认 DER 编码的 PKCS#8，
喂 PEM 会报 `Not an RSA, EC, or DSA private key`（它按 DER 解头几个字节，
`-----BEGIN` 那行让它取不到算法 OID）。改动其中一把钥匙时两个文件都要重新导出：

```sh
openssl req -x509 -newkey rsa:2048 -days 10000 -nodes \
  -subj "/CN=HyperMotion Debug/OU=dev/O=hypermotion/L=NA/ST=NA/C=CN" \
  -keyout apk/keys/debug-key.pem -out apk/keys/debug-cert.pem
openssl pkcs8 -topk8 -nocrypt -in apk/keys/debug-key.pem \
  -outform DER -out apk/keys/debug-key.pk8
openssl x509 -in apk/keys/debug-cert.pem -noout -fingerprint -sha256
# 把上面这行输出的小写无冒号结果填进 apk/build.sh 的 DEBUG_CERT_SHA256
```

**这只是调试密钥，别用它发布任何东西。** 私钥公开，等于谁都能签出同名模块。

## 发布签名（不进仓库）

把自己签名的 `release.jks` 放到这个目录，口令写进 `password`
（或设环境变量 `KEYSTORE_PASSWORD`），别名默认 `hypermotion`，然后：

```sh
./apk/build.sh --release
```

`*.jks`、`password` 都在 `.gitignore` 里 —— 别让它们进仓库。
