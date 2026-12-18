# 全文检索

## 后端选择

- 默认 `pdfutil.search.backend=local`（环境变量 `PDFUTIL_SEARCH_BACKEND`）：本地 Lucene 索引，桌面单机开箱可用，不依赖 Elasticsearch。
- `backend=es`：优先走已有 Elasticsearch 代码（需自备 ES），ES 无结果/异常时降级本地正文扫描。ES 代码保留未删。
- 本地索引损坏或不可用时自动降级正文扫描，并可重建恢复。

## 本地索引

- 位置：数据目录 `fulltext-index/`；索引单位为页，命中可定位页码。
- 中文分词：CJKAnalyzer 二元分词（bigram），零词典依赖、对子串检索友好；代价是索引体积大于词典分词。未采用 SmartChineseAnalyzer：需额外词典包且对档号类生僻词切分不稳定。
- 索引字段：文件名、题名、档号、文件夹、保管期限、密级、成文日期、全部元数据值、正文逐页文本。
- 增量同步：文档处理完成、删除、元数据著录/批量套用/导入、OCR 校对保存时自动更新；批量元数据超过 200 个文档时触发全量重建。
- 存量文档：搜索页点「重建全文索引」一键全量重建（异步，进度可查，单文档失败跳过）。

## 查询语法与过滤

- 空格分词 AND，`OR` 或，`"引号"` 短语。
- 过滤：档号包含、保管期限、密级、成文日期范围、文件夹。
- 结果按文档聚合，含命中页码列表与高亮片段（片段先 HTML 转义再包 `<em>`，防正文 XSS）；点击结果跳预览并定位命中页。

## 接口

- `POST /api/server/doc/search`：keyword/archiveCode/folderId/retention/securityLevel/docDateFrom/docDateTo/pageNum/pageSize。
- `POST /api/server/doc/search/rebuild-index`：触发重建。
- `GET /api/server/doc/search/index-status`：索引可用性与重建进度。
- 均在 LocalAccessInterceptor 保护范围内。
