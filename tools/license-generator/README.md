# 离线授权码生成器（ECDSA 签名版）

旧版授权码为 AES 对称加密，密钥曾硬编码在公开仓库中，视为已泄露、任何人可伪造。
新版改为 ECDSA P-256 非对称签名：私钥只在发码方本地，客户端只内嵌/配置公钥验签。

## 首次使用：生成密钥对

```bash
cd tools/license-generator
javac LicenseGenerator.java
java LicenseGenerator keygen
```

生成 `license-private.txt`（私钥，已被 .gitignore 排除）和 `license-public.txt`（公钥）。

**私钥保管**：不要提交仓库、不要发给用户、不要放进安装包；建议离线备份。
私钥泄露后须重新生成密钥对、更新客户端公钥，已发授权码随之失效需换发。

## 配置客户端公钥

把公钥内容填入 `application.yml` 的 `pdfutil.license.public-key`，
或环境变量 `PDFUTIL_LICENSE_PUBLIC_KEY`，再打包分发。未配置时新版授权码无法校验。

## 发码

```bash
java LicenseGenerator AA-BB-CC-DD-EE-FF 365   # 365 天
java LicenseGenerator AA-BB-CC-DD-EE-FF 0     # 永久
java LicenseGenerator                          # 交互输入
```

授权码格式 `V2.<载荷>.<签名>`，约 210 字符，整段复制给用户激活。

## 旧码过渡与关闭

客户端默认 `pdfutil.license.legacy-enabled=true`，存量旧 AES 码仍可激活，
日志会提示换发。存量用户换发新码后，把开关设为 `false`
（或环境变量 `PDFUTIL_LICENSE_LEGACY_ENABLED=false`）并重新打包，
旧码（含伪造码）即全部失效。
