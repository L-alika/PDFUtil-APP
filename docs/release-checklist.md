# 发布清单（维护者）

以 v1.2.0 为例：已升版、未打 tag。打 tag 前逐项确认，完成后推送同名 tag
（如 `v1.2.0`）或在 GitHub Actions 手动运行 Release 工作流，CI 在 Windows
构建 `PDFUtil-Setup-<version>.exe` 并发布到 Releases（附 `SHA256SUMS.txt`）。

## 1. 版本号同步

- [ ] `electron-app/package.json` 的 `version` 为目标版本（发布唯一来源，
      tag 与之不一致时 Release 工作流会失败）。
- [ ] `pdfutil-pdf-ui/package.json`、`application.yml` 的 `pdfutil.version`、
      根 `package.json`、README 页脚与之相同。
- [ ] 两个 `package-lock.json` 根 version 已同步（在对应目录跑
      `npm install --package-lock-only` 后确认 diff 只有版本字段）。
- [ ] `CHANGELOG.md` 有本版条目，且升版后合并的 PR 已补进条目
      （v1.2.0 升版在 #27，#28–#30 需包含在内）。
- [ ] Maven 模块版本（4.8.2）与产品版本是两套编号，不随产品升版改动，
      除非有意调整构件命名。

## 2. 授权（ECDSA）

- [ ] 发码方已在本地生成 ECDSA 密钥对，私钥离线保管、未进入仓库/打包产物。
- [ ] 公钥已注入配置/打包（环境变量或打包配置），新装机器激活 V2 码可用。
- [ ] 存量用户换发计划明确；换发完成后关闭 legacy 双验
      （`PDFUTIL_LICENSE_LEGACY_ENABLED=false`），关闭前确认无存量旧码在用。
- [ ] 旧版 AES 密钥按已泄露处理，不在任何文档/提交中重复其值。

## 3. 实机验证（Windows，未验证项不要带病发版）

- [ ] NSIS 安装/卸载全流程：依赖检测补齐、`install-deps.log`、卸载保留/删除
      用户数据两种选择、快捷方式与「已安装的应用」登记。
- [ ] PP-OCRv6 rapid 引擎真实识别（完整模型）；模型缺失时回退 v5→v4。
- [ ] 本版新功能冒烟：任务中心断点续跑、质检报告、OCR 校对重建、
      元数据导入导出、工具箱六类操作、全文检索重建、文件夹监控
      （先保留处置，再移动处置）、OFD 用主流阅读器打开、表格识别导出
      Excel 打开核对。
- [ ] Release 包不含 `embedded` 离线依赖：干净机器（未装 Java/Python/
      Ghostscript/LibreOffice）安装后功能可用性，或在 Release 说明中
      明确写清该限制。

## 4. 发布与发布后

- [ ] PR 的 CI（后端 JDK 11 编译 + 前端构建）全绿，Codex/人工评审意见已处理。
- [ ] 推送 tag 后确认 Release 产物齐全：安装包 + `SHA256SUMS.txt`，
      本地下载校验哈希一致。
- [ ] Release 说明引用 `CHANGELOG.md` 本版条目，写清升级注意
      （授权换发、已知限制）。
- [ ] 发布后把 `CHANGELOG.md` 本版标题改为实际发布日期。
