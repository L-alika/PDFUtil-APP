# 性能瓶颈修复（perf/overnight）

基线 main `95b93b6`。只修收益明确、低风险项，不做存储层大重构；
未改导航/路由、表格识别、文件夹监控扫描相关文件，未改 `.github/workflows`。

## 瓶颈清单与修复

### 1. 本地 JSON 逐条全量重写（最严重，O(N^2) 写盘）

`DocInfoDao` / `DocPageDao` / `DocTaskDao` / `DocFolderDao` / `JsonRecordStorage`
此前每条 insert/update 都把整个 JSON 文件（多为 pretty-print）全量重写：
先构建全量 `String` 再转 `byte[]`（峰值内存为文件大小 2~3 倍），再整文件写盘。
批量处理 N 条累计写入约 `平均条目大小 x N^2 / 2`：

| 场景（构造数据） | 旧累计写入 | 新累计写入（每 200 次合并写） |
| --- | --- | --- |
| 转换记录 10 万条 x 500B | 2500 GB | 12.5 GB |
| 分页正文 1 万篇 x 20KB | 1000 GB | 5.1 GB |
| 文档信息 10 万条 x 400B | 2000 GB | 10.0 GB |

修复：新增 `CoalescingJsonPersister`（与 `BatchTaskService` 已有 checkpoint
节流同思路）——变更只计数，累计 200 次或距首个未落盘变更 30 秒后异步合并写一次，
两次写盘至少间隔 5 秒；删除/清空/`@PreDestroy` 正常关闭强制落盘。
写入改为紧凑 JSON 流式写临时文件 + 原子替换（峰值内存 O(缓冲区)；
紧凑格式比 pretty 少写约 24% 字节，解析等价，旧文件可直接读）。

**取舍（需确认）**：进程崩溃/强杀最多丢失最近 30 秒内未落盘的本地 JSON 变更；
正常关闭不丢，数据库双轨不受影响，重启后任务恢复会重跑未完成任务。
若不能接受该窗口，可把 `MAX_DELAY_MS` 调小（代价是慢速 OCR 流水线下合并效果变差）。
长期正解是 append-only 日志或 SQLite，属大重构，未在本 PR 做。

### 2. JsonRecordStorage 内存结构 O(N) 操作

- `CopyOnWriteArrayList.add(0, ...)` 头插每次全数组拷贝 O(N)
  -> `ArrayDeque` 头插 O(1) + 读写锁；
- `findById` 先 `loadAll()` 全量拷贝再线性扫描 -> id 索引 O(1)；
- `count()` 全量拷贝 -> O(1)；
- `findByPage` 全量拷贝再 `subList` -> 只拷贝目标页；
- `deleteByIds` 用 `List.contains` 判存 O(N*M)（10 万 x 1 万 = 10 亿次比较）
  -> `HashSet` O(N+M)；
- 同对象 `update` O(1)（异对象更新仍原位重建 O(N)，保持列表顺序）。

### 3. DocPageDao.batchInsert 逐页 removeIf 全表扫描

单文档 P 页时合并旧页 O(P^2)（5000 页 = 1250 万次比较）
-> 按 pageNum 哈希索引合并 O(P)；`pageNum=null` 不去重语义保持不变。
`searchLocalPages` 此前对每页正文 `toLowerCase()` 整串拷贝
-> `TextMatch.containsIgnoreCase` 零拷贝 `regionMatches`，并先快照页引用避免持锁扫全文。

### 4. DocInfoDao 本地列表查询全量排序 + 逐条 toLowerCase

本地降级 `findList` 对全部命中结果排序 O(M log M) 再分页
-> 只保留 `offset+pageSize` 条的最小堆，扫描 O(N log K)；
关键词匹配零拷贝（此前每条记录对文件名和关键词各 `toLowerCase()` 一次）。
`count` 同步改为单趟计数。注：本地降级仍未过滤 deptId（与数据库路径不一致，
属既有行为，本 PR 未改）。

### 5. DocFolderDao 后代收集 O(F^2) 递归全表扫描

-> 先建 parentId 索引再迭代遍历 O(F)，深目录树不再递归爆栈。

### 6. PreflightQcService 每文件全量 recount

每检完一个文件就重扫全部 results 重算 summary，单批 N 个文件 O(N^2)
（1 万文件 = 5000 万次）-> 增量计数 O(N)，结果等价。

### 7. MetadataService 逐条编译正则/日期格式 + pretty 全量写

- `extract` 在批量套用时对每篇文档重新编译两条正则 -> 模式缓存（超 128 条清空）；
- `parseDate` 逐条 `DateTimeFormatter.ofPattern` -> 静态复用（线程安全）；
- `doc-metadata.json` / `metadata-templates.json` 改紧凑格式；
- `BatchTaskService` 的 `tasks.json` 同步改紧凑格式（节流逻辑未动）。

## 未做（收益/风险不划算或属大重构）

- 本地 JSON 存储改 append-only/SQLite：根治 O(N^2)，但迁移与双轨一致性风险大；
- `DocInfoDao.findAll()` / 全文索引重建逐文档查页：重建场景本身需全量，
  数据库路径下是 N+1 查询，可后续加批量查页接口；
- 列表接口返回全部（如质检报告列表深拷贝全部结果）：改分页会变对外语义；
- 图片重复解码/OCR 流水线：需真实大文件 profiling 后再动。

## 验证

- 构造数据脚本核算写入字节与比较次数（上表），非实机性能；
- CI 后端编译（JDK 11）+ 前端构建；
- 未验证：真实 10 万文档库的落盘耗时与崩溃窗口、Windows 实机关闭刷盘、
  数据库双轨模式下合并落盘与 DB 写入的时序。合并前建议实机跑一轮大批量导入
  并强杀进程确认可接受的丢失窗口。
