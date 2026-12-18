# 依赖审查（2026-12-18，基线 main 95b93b6）

本文是人工清单审查：核对各 `pom.xml` / `package.json`（含锁文件实际解析版本）
的版本新旧与已知风险类别，**未运行** Dependabot、OWASP dependency-check、
`npm audit` 等扫描工具，因此不逐条断言 CVE 编号；标注「待核查」的条目需用
扫描工具或官方公告确认后再排期。桌面应用默认仅监听本机回环、文档接口有
本机令牌保护，这降低了服务端依赖的暴露面，但不消除本地文件解析类风险
（恶意 PDF/Office/图片文件仍会被解析）。

## 版本号一致性（产品版本 1.2.0）

| 位置 | 审查时 | 处理 |
|------|--------|------|
| `electron-app/package.json` `version` | 1.2.0 | 发布版本唯一来源，tag 必须与之相同 |
| `pdfutil-pdf-ui/package.json` `version` | 1.0.0 | 已同步为 1.2.0 |
| `pdfutil-admin/.../application.yml` `pdfutil.version` | 1.0.0 | 已同步为 1.2.0（copyrightYear 同步 2026） |
| 根目录 `package.json` | 无 name/version | 已补 name/version/private（仅 iconv-lite 依赖） |
| `README.md` 页脚 | v1.0 | 已更新为 v1.2.0 |
| `electron-app/package-lock.json`、`pdfutil-pdf-ui/package-lock.json` 根 version | 1.0.0 | 未手改锁文件；下次在对应目录跑 `npm install --package-lock-only` 时自动同步，属遗留项 |
| 根 `pom.xml` 及各模块 `version`/`pdfutil.version` | 4.8.2 | 内部 Maven 模块版本（源自脚手架），与产品版本是两套编号；改动会影响构件名/打包脚本引用，本次不改，建议在发布清单中注明区别即可 |
| `操作手册.md` 页脚 | v1.0 / 适用 v1.0.0+ | 手册正文仍是 v1.0 基线，未只改页脚冒充更新；新功能章节补齐后再同步，遗留项 |

## Java / Maven（根 pom properties + 各模块 pom）

| 依赖 | 当前 | 风险与建议 | 优先级 |
|------|------|-----------|--------|
| Spring Boot / Framework | Boot 2.7.18 / Framework 5.3.39 | 2.7 与 5.3 均已结束开源维护，后续安全修复不再面向社区版。升级 Boot 3 需 Java 17、`javax.*`→`jakarta.*`、Shiro/Springfox 等一并迁移，是大版本工程，需单独排期与全量回归，不要在发版前盲目升 | 高（规划） |
| Java | 11 | 与 Boot 3 升级绑定；单独升 JDK 17/21 需验证反射/模块访问与打包脚本 | 中（随 Boot 3） |
| Apache Shiro | 1.13.0 | 1.x 旧线（已有 2.x）；桌面配置 `shiro.enabled: false` 降低暴露，但代码仍在。待核查 1.13.0 之后的安全公告；随 Boot 3 迁移时一并处理 | 高 |
| fastjson | 1.2.83 | 1.x 末版，历史上反序列化漏洞频发且已停更。建议迁移 fastjson2 或直接用已引入的 Jackson；先盘点调用点再排期 | 高 |
| Apache POI | 4.1.2 | 2020 年版本，明显过时（表格导出、Excel 解析都在用）。升 5.x 有 API 变化，需回归导入导出与表格识别导出 | 高 |
| springfox（Swagger） | 3.0.0 | 项目已停更且不兼容 Boot 3；`application.yml` 中 `swagger.enabled: true`，桌面版建议默认关闭或随迁移换 springdoc | 中 |
| PDFBox | 2.0.29（pdf/common 两处写死） | 2.0 线已有更新补丁版，解析不可信 PDF 属高风险面；先升 2.0 最新补丁版（低风险），3.x 另行评估。两处版本号建议收敛到根 pom property | 中 |
| iText | 5.5.13.3 | 旧版且 AGPL 许可需留意分发合规；与 OpenPDF 1.3.30 并存，建议盘点实际用途后二选一收敛 | 中 |
| PostgreSQL JDBC | 42.6.0 | 驱动已有多个后续补丁版（待核查具体安全公告）；桌面默认无数据库，风险低，升补丁版成本低 | 中 |
| Elasticsearch client | 8.10.2 | 仅可选 ES 后端使用；与自备 ES 版本绑定，升级前先确认目标 ES 版本 | 低 |
| MinIO SDK | 8.5.7 | 默认关闭；待核查后续补丁版 | 低 |
| Lucene | 9.11.1 | 本地全文索引核心；9.x 补丁版或 10.x 升级需重建索引兼容性验证 | 低 |
| Tomcat / Logback（override） | 9.0.112 / 1.2.13 | Tomcat 已通过 override 提到较新补丁版，做法正确，继续跟随 9.0 线补丁；Logback 1.2 线已旧，随 Boot 升级处理 | 低 |
| commons-io / OSHI / YAUAA | 2.21.0 / 6.9.1 / 7.32.0 | 相对新，常规跟随补丁版即可 | 低 |
| Tess4J / OFDRW / TwelveMonkeys | 5.7.0 / 2.0.7 / 3.12.0 | 相对新；OFDRW 产物兼容性靠实机阅读器验证，不靠升版 | 低 |
| ehcache、bcprov 等传递依赖 | 由 Boot 2.7 BOM 决定 | 未逐项核对实际解析版本，待用 `mvn dependency:tree` + 扫描工具核查 | 待核查 |

## 前端（pdfutil-pdf-ui，锁文件实际解析版本）

`package.json` 的 `^` 范围下限偏旧，但锁文件已解析到较新版本，实际构建以
锁文件为准；建议把下限抬到锁文件版本附近，避免删锁重装时回退到旧版。

| 依赖 | 锁文件 | 风险与建议 | 优先级 |
|------|--------|-----------|--------|
| Vue / Vue Router / Pinia | 3.5.27 / 4.6.4 / 2.3.1 | 新，常规跟随 | 低 |
| Element Plus | 2.13.1 | 新，常规跟随 | 低 |
| axios | 1.13.4 | 新；请求层注意保持本机令牌注入逻辑 | 低 |
| DOMPurify / marked | 3.5.1 / 18.1.1 | XSS 防护关键件（Markdown 渲染）：保持 DOMPurify 跟随最新补丁版，待核查是否有更新补丁 | 中 |
| Vite / esbuild | 5.4.21 / 0.21.5 | 仅开发/构建期；Vite 已有大版本更新，esbuild 旧版有开发服务器相关公告（待核查）。CI 只跑 build 不起 dev server，风险有限，仍建议排期升 Vite 大版本 | 中 |
| ESLint | 8.57.1 | 8.x 已结束维护，升 9 需改 flat config；仅 lint 用，不影响产物 | 低 |
| Tailwind / PostCSS / sass | 4.3.3 / 8.5.31 / 1.97.3 | 新 | 低 |

## Electron（electron-app，锁文件实际解析版本）

| 依赖 | 锁文件 | 风险与建议 | 优先级 |
|------|--------|-----------|--------|
| Electron | 28.3.3 | 明显过时：内嵌 Chromium/Node 已停止安全更新，桌面壳是主要攻击面。建议逐大版本升级并在 Windows 实机回归 NSIS 安装、后端拉起、页签功能；不要与功能发版同批 | 高 |
| electron-builder | 24.13.3 | 随 Electron 升级一并升，验证 NSIS 产物与卸载流程 | 中 |
| iconv-lite | 0.7.2 | 唯一运行时依赖，相对新 | 低 |
| request / phantomjs-prebuilt 等传递依赖 | 旧 | 仅构建期 dev 依赖链（electron-icon-builder 等），不进安装包运行时；待核查 `npm audit` 结果后决定是否替换图标工具链 | 待核查 |

## Python 离线包（electron-app/deploy-package 的 wheel）

- `paddleocr 3.3.0` 不支持 PP-OCRv6，paddle 引擎在该环境回退 v5，rapid
  引擎不受影响（README 已注明）；如要 paddle 用 v6，需升 paddleocr>=3.7
  并重新打包离线 wheel，属单独事项。
- 同一包存在多个版本 wheel 并存（如 numpy、onnx、protobuf 各两版），
  离线安装实际装哪版取决于安装脚本顺序，待核查脚本后只保留目标版本，
  避免不可复现的安装结果。
- wheel 数量多（111 个）且已跟踪入库；新增/替换 wheel 时注意
  `.gitignore` 已忽略 `*.whl`，需 `git add -f` 并在提交说明中写清版本变更。

## 建议的升级顺序

1. 低风险补丁版一批：PDFBox 2.0 线最新补丁、PostgreSQL 驱动补丁、
   DOMPurify 补丁（均先核查公告再升，升后跑 CI + 相关功能冒烟）。
2. fastjson 迁移（盘点调用点 → fastjson2 或 Jackson）。
3. POI 5.x（回归 Excel 导入导出、表格识别导出）。
4. Electron 逐大版本升级 + electron-builder（Windows 实机回归安装/卸载）。
5. 大工程：Java 17 + Spring Boot 3 + Shiro 2 + springdoc 替代 springfox，
   单独分支与全量回归，不与功能发版同批。

## 本次未做

- 未实际升级任何依赖（避免发版前引入回归）；上表「高」优先级均为排期建议。
- 未运行漏洞扫描工具，CVE 级别结论待核查；建议维护者在本地或 CI 中
  启用 Dependabot alerts 或等价扫描后回填本文。
