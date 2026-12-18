# 转换前质检报告

转换前对图片/PDF 做质检，找出需重扫的文件。入口：Electron「转换前质检」页签、Vue 文档管理「转换前质检」页。

## 检测项与默认阈值

| 检测项 | 警告 | 不合格 | 说明 |
|---|---|---|---|
| 完整性/格式一致性 | — | 零字节、文件头无法识别、格式与扩展名不符、图片无法解码、PDF 无法打开 | 单文件失败不中断整批 |
| 分辨率 | < 200 DPI | < 150 DPI | 与项目 DPI 配置（extractDpi/imageForceDpi=200）对齐。图片优先读 DPI 元数据，无元数据按 A4 长边估算并标注；PDF 按内嵌图片的实际放置尺寸算有效 DPI（像素数/(放置尺寸pt/72)，取横/纵及全部已绘制图片的最低值；小尺寸放置的高清图如 logo 不会被低估），无已绘制内嵌图（原生电子 PDF）给警告 |
| 空白页 | 非白占比 < 1% | 非白占比 < 0.1% | 逐页检测（PDF 渲染 100 DPI 灰度采样） |
| 模糊 | 拉普拉斯方差 < 500 | < 100 | 空白页不判模糊，避免误报 |
| 倾斜（实验性，默认关） | ≥ 1° | ≥ 3° | 投影法估算，开启：`QC_SKEW_ENABLED=true` |
| PDF 页数/加密 | 页数 > 1000、加密但可打开 | 0 页、加密无口令 | 逐页检测上限默认前 100 页，超出警告 |

## 配置

`application.yml` 的 `pdfutil.qc.*`（均可环境变量覆盖，见文件内注释）：
`dpiWarn/dpiFail`、`blankNonWhiteRatio/nearBlankNonWhiteRatio`、`blurWarnVariance/blurFailVariance`、
`skewEnabled/skewWarnDegrees/skewFailDegrees`、`maxPagesPerPdf`、`pdfPageWarn`、`syncThreshold`、`maxFiles`。

## API（本机令牌/回环保护，CORS 仅本机）

- `POST /api/pdf/qc/jobs`：`{path, paths[], recursive}`，文件数 ≤ syncThreshold（默认 20）同步返回，否则异步。
- `GET /api/pdf/qc/jobs/{id}`：查询进度/报告；`GET /api/pdf/qc/jobs`：历史报告列表。
- `GET /api/pdf/qc/jobs/{id}/export`：导出 CSV（UTF-8 BOM，Excel 可直接打开）。

报告持久化到数据目录 `qc-reports.json`（保留最近 50 份）；应用重启时未完成的质检标记为失败，需重新提交。
