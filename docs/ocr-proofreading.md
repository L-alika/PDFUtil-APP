# OCR 校对台

双层 PDF 生成后逐行校对 OCR 文本，修正后按原坐标重建文本层。

## 数据

转换时（`HocrTextLayerAdder.createDualLayerPdfFromOcr`）在输出 PDF 同目录写
sidecar `<pdf>.ocr.json`：

```json
{
  "version": 1,
  "sourceDpi": 200,
  "confidenceSource": "rapidocr 识别模型逐行 score；缺失为 null",
  "updatedAt": "...",
  "pages": [{
    "pageIndex": 0, "imageWidth": 1654, "imageHeight": 2339,
    "lines": [{
      "id": "p0-l0", "text": "...", "originalText": "...",
      "confidence": 0.97, "bbox": [minX, minY, maxX, maxY], "checked": false
    }]
  }]
}
```

- 置信度是 rapidocr 识别模型逐行真实 score；引擎未给出数值时为 `null`
  （前端标「未知」），不填充假值。
- 老文档无 sidecar 时，校对台可整档或单页重新 OCR 生成（会覆盖已有修正）。

## 坐标系

- `bbox`：OCR 渲染图片像素坐标，原点左上，四点坐标取 min/max。
- PDF 页面：`pdfW = imageW / dpi * 72`（point，原点左下）；
  行框 `pdfX = minX * 72/dpi`，`pdfYBottom = pdfH - maxY * 72/dpi`。
  与初次转换 `HocrTextLayerAdder` 公式一致，见 `ProofCoordinates`。
- 前端叠加框用百分比定位（`left = minX / imageW * 100%` 等），
  与图片显示缩放无关。

## 接口（均在 LocalAccessInterceptor 保护下，CORS 仅本机）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/server/doc/proofreading/{docId}` | 校对数据（无则 `hasData=false`） |
| PUT | `/api/server/doc/proofreading/{docId}` | 保存行 text/checked，`baseUpdatedAt` 乐观冲突检测 |
| POST | `/api/server/doc/proofreading/{docId}/re-ocr?pageIndex=-1` | 重新 OCR（-1 整档，否则单页） |
| GET | `/api/server/doc/proofreading/{docId}/page-image/{page}?dpi=` | 页面渲染图 PNG |
| POST | `/api/server/doc/proofreading/{docId}/rebuild` | `{"mode":"new"\|"overwrite"}` 重建双层 PDF |

重建做法：按 `sourceDpi` 渲染现有 PDF 各页为图片层，用修正文本走
`HocrTextLayerAdder` 重新生成。注意图片层为重渲染结果，画质以渲染 DPI 为准；
`overwrite` 先备份 `<name>.bak-<时间戳>.pdf` 再覆盖，文件被占用时报错且备份保留；
`new` 生成 `<name>-proofread.pdf` 并复制 sidecar。

存储同步：本地文件只是文档存储镜像。`overwrite` 把备份与重建结果上传回原
文档的桶/对象名，`new` 按上传模式（raw + preview 双对象）存入文档存储并
新建文档记录（响应带新 `docId`），产物可在文档列表预览/下载/继续校对；
同步失败报错不报假成功。sidecar 保存/重 OCR/重建时同步为
`<pdf对象名>.ocr.json`，本地缺失时自动从文档存储恢复。单页重新 OCR 用
sidecar 存的 `sourceDpi` 渲染，保证坐标与 `sourceDpi` 一致；整档或无
sidecar 时用配置 DPI 并写回。

## 配置

```yaml
pdfutil:
  pdf:
    proofreading:
      dpi: ${PROOFREADING_DPI:200}
      lowConfidenceThreshold: ${PROOFREADING_LOW_CONFIDENCE:0.85}
```

前端低置信标色阈值 0.85（<0.7 红、0.7–0.85 黄、未知灰）。
