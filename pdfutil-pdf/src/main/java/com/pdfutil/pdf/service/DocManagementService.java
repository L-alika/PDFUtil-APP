package com.pdfutil.pdf.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.pdfutil.common.core.utils.LocalOcrClient;
import com.pdfutil.common.storage.MinioStorageService;
import com.pdfutil.common.utils.file.FileUploadUtils;
import com.pdfutil.pdf.dao.DocFolderDao;
import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.dao.DocPageDao;
import com.pdfutil.pdf.dao.DocTaskDao;
import com.pdfutil.pdf.domain.DocFolder;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.domain.DocPage;
import com.pdfutil.pdf.domain.DocTask;
import com.pdfutil.pdf.search.LocalFulltextIndexService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.PostConstruct;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

/**
 * 服务器文档管理与全文检索核心业务处理服务
 *
 * 整合 MinIO、PostgreSQL、Elasticsearch 与 RapidOCR 识别管道，
 * 提供文档上传、异步解析抽取、索引同步与预览链接生成。
 *
 * @author Alika
 */
@Service
public class DocManagementService {

    private static final Logger log = LoggerFactory.getLogger(DocManagementService.class);

    @Autowired
    private DocFolderDao docFolderDao;

    @Autowired
    private DocInfoDao docInfoDao;

    @Autowired
    private DocPageDao docPageDao;

    @Autowired
    private DocTaskDao docTaskDao;

    @Autowired
    private MinioStorageService minioStorageService;

    @Autowired
    private EsSearchService esSearchService;

    @Autowired(required = false)
    private LocalFulltextIndexService localFulltextIndexService;

    @Autowired(required = false)
    private com.pdfutil.pdf.metadata.MetadataService metadataService;

    @Autowired(required = false)
    private com.pdfutil.pdf.classify.ClassifyService classifyService;

    /** 全文检索后端：local=Lucene 本地索引（默认），es=Elasticsearch（可选） */
    @org.springframework.beans.factory.annotation.Value("${pdfutil.search.backend:local}")
    private String searchBackend;

    @Autowired
    private OfficePreviewService officePreviewService;

    /** 异步任务调度线程池（隔离控制，默认最大并发数4，防止算力雪崩） */
    private final ExecutorService workerPool = new ThreadPoolExecutor(
            2, 4, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(200),
            new ThreadFactory() {
                private int count = 0;
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "DocWorker-" + (++count));
                    t.setDaemon(true);
                    return t;
                }
            }
    );

    @PostConstruct
    public void init() {
        // 服务启动时自愈：扫描并恢复异常中断的 PROCESSING 任务
        workerPool.submit(this::recoverOrphanTasks);
    }

    /**
     * 服务重启自愈机制：恢复因服务重启而中断的任务
     */
    private void recoverOrphanTasks() {
        try {
            Thread.sleep(3000); // 等待数据库与依赖中间件初始化就绪
            List<DocTask> recoverableTasks = docTaskDao.findRecoverableTasks();
            if (recoverableTasks != null && !recoverableTasks.isEmpty()) {
                log.info("发现 {} 个服务重启前未完成的异常中断任务，正在自动重新入队执行...", recoverableTasks.size());
                for (DocTask task : recoverableTasks) {
                    task.setStatus("WAITING");
                    task.setRetryCount(task.getRetryCount() + 1);
                    task.setErrorMsg("服务重启自动恢复执行");
                    docTaskDao.update(task);
                    submitTask(task.getTaskId());
                }
            }
        } catch (Exception e) {
            log.warn("自愈扫描孤儿任务异常: {}", e.getMessage());
        }
    }

    /**
     * 接收用户上传文件，持久化至存储系统与元数据，并创建后台异步提取任务
     */
    public DocInfo uploadDocument(MultipartFile file, String archiveCode, String deptId, String folderId, String operator) throws IOException {
        String fileExt = FileUploadUtils.getExtension(file);
        // 原始文件名来自客户端，必须清洗为纯文件名（basename），
        // 防止 ../ 等路径穿越片段拼入存储路径
        String originalFileName = sanitizeFileName(file.getOriginalFilename(), fileExt);
        String docId = UUID.randomUUID().toString().replace("-", "");
        String dateDir = new SimpleDateFormat("yyyy/MM/dd").format(new Date());

        String rawObjectName = "raw/" + dateDir + "/" + docId + "_" + originalFileName;

        // 1. 本地创建临时文件上传至 MinIO / 本地持久存储
        File tempFile = File.createTempFile("upload_" + docId + "_", "." + fileExt);
        try {
            file.transferTo(tempFile);
            minioStorageService.uploadFile(
                    minioStorageService.getMinioProperties().getBucketRaw(),
                    rawObjectName, tempFile, file.getContentType()
            );
        } finally {
            if (tempFile.exists() && !tempFile.delete()) {
                log.debug("临时文件清理: {}", tempFile.getAbsolutePath());
            }
        }

        // 2. 插入 doc_info 记录
        DocInfo docInfo = new DocInfo();
        docInfo.setId(docId);
        docInfo.setFileName(originalFileName);
        docInfo.setArchiveCode(archiveCode);
        docInfo.setFileExt(fileExt);
        docInfo.setFileSize(file.getSize());
        docInfo.setRawStoragePath(rawObjectName);
        docInfo.setPreviewPdfPath("preview/" + docId + ".pdf");
        docInfo.setDeptId(deptId != null && !deptId.isEmpty() ? deptId : "0");
        docInfo.setFolderId(folderId != null && !folderId.isEmpty() ? folderId : "0");
        docInfo.setCreateBy(operator != null && !operator.isEmpty() ? operator : "anonymous");
        docInfo.setStatus("WAITING");
        docInfo.setOcrStatus("PENDING");

        docInfoDao.insert(docInfo);

        // 3. 插入 doc_task 记录
        String taskId = UUID.randomUUID().toString().replace("-", "");
        DocTask task = new DocTask();
        task.setTaskId(taskId);
        task.setDocId(docId);
        task.setTaskType("CONVERT_AND_INDEX");
        task.setStatus("WAITING");
        task.setProgress(0);

        docTaskDao.insert(task);

        // 4. 提交后台 Worker 执行
        submitTask(taskId);

        return docInfo;
    }

    /**
     * 把客户端提供的原始文件名清洗为安全的纯文件名：
     * 只保留最后一个路径段，去除控制字符与路径分隔符，
     * 空名或 "." / ".." 时回退为 unnamed.<ext>。
     */
    static String sanitizeFileName(String originalFileName, String fileExt) {
        String name = originalFileName == null ? "" : originalFileName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            name = "unnamed" + (fileExt != null && !fileExt.isEmpty() ? "." + fileExt : "");
        }
        // 限长，避免超长文件名导致文件系统报错（保留扩展名）
        if (name.length() > 200) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 ? name.substring(dot) : "";
            name = name.substring(0, 200 - ext.length()) + ext;
        }
        return name;
    }

    /**
     * 提交任务到后台 Worker 队列
     */
    public synchronized void preparePreview(String docId) throws IOException {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) throw new IOException("文档不存在");
        if (!OfficePreviewService.supports(doc.getFileExt()) && !"pdf".equalsIgnoreCase(doc.getFileExt()))
            throw new IOException("此格式暂不支持 PDF 预览");
        if ("WAITING".equals(doc.getStatus()) || "PROCESSING".equals(doc.getStatus())) return;
        DocTask task = new DocTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setDocId(docId);
        task.setTaskType("CONVERT_AND_INDEX");
        task.setStatus("WAITING");
        task.setProgress(0);
        doc.setStatus("WAITING");
        docInfoDao.update(doc);
        docTaskDao.insert(task);
        try {
            submitTask(task.getTaskId());
        } catch (RejectedExecutionException ex) {
            doc.setStatus("FAILED");
            docInfoDao.update(doc);
            task.setStatus("FAILED");
            task.setErrorMsg("预览任务队列已满，请稍后重试");
            docTaskDao.update(task);
            throw new IOException("预览任务队列已满，请稍后重试", ex);
        }
    }

    public void submitTask(String taskId) {
        workerPool.submit(() -> processTask(taskId));
    }

    /**
     * 异步处理任务：提取分页正文、OCR 补全、存入数据库与 ES
     */
    private void processTask(String taskId) {
        DocTask task = docTaskDao.findById(taskId);
        if (task == null) {
            return;
        }

        DocInfo doc = docInfoDao.findById(task.getDocId());
        if (doc == null) {
            task.setStatus("FAILED");
            task.setErrorMsg("关联文档不存在");
            docTaskDao.update(task);
            return;
        }

        task.setStatus("PROCESSING");
        task.setStartTime(new Date());
        task.setProgress(10);
        docTaskDao.update(task);

        doc.setStatus("PROCESSING");
        docInfoDao.update(doc);

        File downloadedRaw = null;
        File convertedPreview = null;
        try {
            // 下载原始文件流到临时目录进行处理
            downloadedRaw = File.createTempFile("process_" + doc.getId() + "_", "." + doc.getFileExt());
            InputStream stream = minioStorageService.getObjectStream(
                    minioStorageService.getMinioProperties().getBucketRaw(),
                    doc.getRawStoragePath()
            );
            if (stream != null) {
                org.apache.commons.io.FileUtils.copyInputStreamToFile(stream, downloadedRaw);
            }

            if (downloadedRaw.length() == 0) throw new IOException("原始文件不存在或为空");
            File previewSource = null;
            if ("pdf".equalsIgnoreCase(doc.getFileExt())) {
                previewSource = downloadedRaw;
            } else if (OfficePreviewService.supports(doc.getFileExt())) {
                convertedPreview = officePreviewService.convert(downloadedRaw, doc.getFileExt());
                previewSource = convertedPreview;
            }

            List<DocPage> docPages = new ArrayList<>();
            int totalPages = 0;

            // 智能分流解析：如果是 PDF
            if (previewSource != null) {
                try (PDDocument pdDocument = PDDocument.load(previewSource)) {
                    totalPages = pdDocument.getNumberOfPages();
                    PDFTextStripper stripper = new PDFTextStripper();
                    PDFRenderer renderer = new PDFRenderer(pdDocument);
                    LocalOcrClient ocrClient = new LocalOcrClient();

                    for (int page = 1; page <= totalPages; page++) {
                        stripper.setStartPage(page);
                        stripper.setEndPage(page);
                        String nativeText = stripper.getText(pdDocument);

                        DocPage pageRecord = new DocPage();
                        pageRecord.setDocId(doc.getId());
                        pageRecord.setPageNum(page);

                        // 混合判定策略：有效字符 > 20 为原生文字页，否则进行 RapidOCR 图像识别
                        if (nativeText != null && nativeText.trim().length() > 20) {
                            pageRecord.setTextContent(nativeText.trim());
                            pageRecord.setIsOcr(false);
                            pageRecord.setCharCount(nativeText.trim().length());
                        } else {
                            // 扫描件页进行 OCR
                            try {
                                BufferedImage pageImg = renderer.renderImageWithDPI(page - 1, 150);
                                File imgTemp = File.createTempFile("ocr_page_" + page + "_", ".png");
                                try {
                                    ImageIO.write(pageImg, "PNG", imgTemp);
                                    JsonNode ocrResult = ocrClient.recognizeImage(imgTemp.getAbsolutePath());
                                    String ocrText = extractTextFromJsonNode(ocrResult);
                                    pageRecord.setTextContent(ocrText);
                                    pageRecord.setBboxJson(ocrResult != null ? ocrResult.toString() : null);
                                    pageRecord.setIsOcr(true);
                                    pageRecord.setCharCount(ocrText != null ? ocrText.length() : 0);
                                } finally {
                                    if (imgTemp.exists() && !imgTemp.delete()) {
                                        log.debug("清理单页OCR临时图: {}", imgTemp.getName());
                                    }
                                }
                            } catch (Exception ocrEx) {
                                log.warn("单页 OCR 处理异常: page={}, doc={}, err={}", page, doc.getId(), ocrEx.getMessage());
                                pageRecord.setTextContent("");
                                pageRecord.setIsOcr(false);
                                pageRecord.setCharCount(0);
                            }
                        }
                        docPages.add(pageRecord);

                        // 更新任务进度 (20% - 80%)
                        int progress = 20 + (int) ((double) page / totalPages * 60);
                        task.setProgress(progress);
                        docTaskDao.update(task);
                    }
                }
            } else if (("md".equalsIgnoreCase(doc.getFileExt()) || "txt".equalsIgnoreCase(doc.getFileExt())) && downloadedRaw != null && downloadedRaw.exists()) {
                String text = org.apache.commons.io.FileUtils.readFileToString(downloadedRaw, java.nio.charset.StandardCharsets.UTF_8);
                totalPages = 1;
                DocPage pageRecord = new DocPage();
                pageRecord.setDocId(doc.getId());
                pageRecord.setPageNum(1);
                pageRecord.setTextContent(text);
                pageRecord.setIsOcr(false);
                pageRecord.setCharCount(text.length());
                docPages.add(pageRecord);
            }

            // 保存到分页表 / 本地缓存
            docPageDao.deleteByDocId(doc.getId());
            docPageDao.batchInsert(docPages);

            // 同步全文索引：本地 Lucene 默认；ES 仅 backend=es 时写
            if (localFulltextIndexService != null) {
                localFulltextIndexService.indexDocument(doc.getId());
            }
            if ("es".equalsIgnoreCase(searchBackend)) {
                try {
                    esSearchService.bulkIndexDocPages(doc.getId(), doc.getFileName(), doc.getArchiveCode(), doc.getDeptId(), docPages);
                } catch (Exception esEx) {
                    log.warn("同步至 ES 索引告警 (已保存在本地数据库): {}", esEx.getMessage());
                }
            }

            // 如果原本是 PDF，直接复用原件为预览件；若是其他类型，则上传转换好的双层件
            if (previewSource != null) {
                if (!minioStorageService.uploadFile(
                        minioStorageService.getMinioProperties().getBucketPreview(),
                        doc.getPreviewPdfPath(), previewSource, "application/pdf"
                )) throw new IOException("预览 PDF 保存失败");
            }

            // 更新文档与任务状态为成功
            doc.setPageCount(totalPages);
            doc.setStatus("SUCCESS");
            doc.setOcrStatus("DONE");
            docInfoDao.update(doc);

            // 智能分类：规则开启 autoClassify 时新文档入库自动归类（失败不影响入库）
            if (classifyService != null) classifyService.autoClassifyDoc(doc.getId());

            task.setStatus("SUCCESS");
            task.setProgress(100);
            task.setEndTime(new Date());
            docTaskDao.update(task);
            log.info("文档处理与全文索引完成: {}, 共 {} 页", doc.getFileName(), totalPages);

        } catch (Exception e) {
            log.error("文档异步处理失败: docId={}, error={}", doc.getId(), e.getMessage(), e);
            task.setStatus("FAILED");
            task.setErrorMsg(e.getMessage());
            task.setEndTime(new Date());
            docTaskDao.update(task);

            doc.setStatus("FAILED");
            docInfoDao.update(doc);
        } finally {
            if (convertedPreview != null) convertedPreview.delete();
            if (downloadedRaw != null && downloadedRaw.exists() && !downloadedRaw.delete()) {
                log.debug("清理下载临时文件: {}", downloadedRaw.getName());
            }
        }
    }

    /**
     * 全文关键词检索（优先走 Elasticsearch 毫秒级分词引擎，自动降级支持本地正文精准检索）
     */
    public Map<String, Object> searchFulltext(String keyword, String archiveCode, String folderId, int pageNum, int pageSize) {
        return searchFulltext(keyword, archiveCode, folderId, null, pageNum, pageSize);
    }

    public Map<String, Object> searchFulltext(String keyword, String archiveCode, String folderId,
                                              Map<String, String> filters, int pageNum, int pageSize) {
        pageNum = Math.min(Math.max(pageNum, 1), 100000);
        pageSize = Math.min(Math.max(pageSize, 1), 200);
        Map<String, String> f = new HashMap<>();
        if (filters != null) f.putAll(filters);
        if (archiveCode != null) f.put("archiveCode", archiveCode);
        if (folderId != null && !"ALL".equalsIgnoreCase(folderId)) f.put("folderId", folderId);

        // 1. 默认本地 Lucene 索引；backend=es 时优先 ES
        if ("es".equalsIgnoreCase(searchBackend)) {
            try {
                Map<String, Object> esResult = esSearchService.search(keyword, archiveCode, null, pageNum, pageSize);
                if (esResult != null && esResult.containsKey("total") && ((Number) esResult.get("total")).intValue() > 0) {
                    esResult.put("backend", "es");
                    // ES 查询未含元数据过滤，返回前按著录过滤，避免不符合条件的结果露出
                    if (metadataService != null && esResult.get("items") instanceof List) {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> items = (List<Map<String, Object>>) esResult.get("items");
                        items.removeIf(item -> {
                            Map<String, String> mv = metadataService.valuesByDocIds(
                                    Collections.singletonList(String.valueOf(item.get("docId"))))
                                    .get(String.valueOf(item.get("docId")));
                            if (mv == null) mv = Collections.emptyMap();
                            if (!matchFilter(mv.get("retention"), f.get("retention"))) return true;
                            if (!matchFilter(mv.get("securityLevel"), f.get("securityLevel"))) return true;
                            String dd = mv.get("docDate");
                            if (f.get("docDateFrom") != null && (dd == null || dd.compareTo(f.get("docDateFrom")) < 0)) return true;
                            return f.get("docDateTo") != null && (dd == null || dd.compareTo(f.get("docDateTo")) > 0);
                        });
                        esResult.put("total", items.size());
                    }
                    return esResult;
                }
            } catch (Exception e) {
                log.debug("ES 检索异常，使用本地检索降级: {}", e.getMessage());
            }
        }
        // ES 未配置/异常/无结果时同样走本地索引（配置错误不静默降级为不完整扫描）
        if (localFulltextIndexService != null && localFulltextIndexService.isAvailable()) {
            try {
                Map<String, Object> local = localFulltextIndexService.search(keyword, f, pageNum, pageSize);
                // 索引有内容时结果权威（含合法 0 命中、纯过滤查询）；
                // 索引为空（存量未建）才降级正文扫描
                Object indexed = local.get("indexedPages");
                if (((Number) local.get("total")).intValue() > 0
                        || (indexed instanceof Number && ((Number) indexed).intValue() > 0)) {
                    return local;
                }
            } catch (Exception e) {
                log.warn("本地全文索引检索异常，降级正文扫描（可重建索引）: {}", e.getMessage());
            }
        }

        // 2. 本地降级检索
        Map<String, Object> fallbackResult = new HashMap<>();
        List<Map<String, Object>> hitList = new ArrayList<>();
        fallbackResult.put("total", 0);
        fallbackResult.put("items", hitList);

        boolean hasFilter = f.values().stream().anyMatch(v -> v != null && !v.trim().isEmpty());
        if ((keyword == null || keyword.trim().isEmpty())
                && (archiveCode == null || archiveCode.trim().isEmpty()) && !hasFilter) {
            return fallbackResult;
        }

        List<DocPage> matchedPages = docPageDao.searchLocalPages(keyword, 100);
        String kw = keyword != null ? keyword.trim() : "";

        for (DocPage p : matchedPages) {
            DocInfo doc = docInfoDao.findById(p.getDocId());
            if (doc == null) continue;

            if (folderId != null && !folderId.trim().isEmpty() && !"ALL".equalsIgnoreCase(folderId.trim())) {
                if (doc.getFolderId() == null || !doc.getFolderId().equals(folderId.trim())) {
                    continue;
                }
            }
            if (archiveCode != null && !archiveCode.trim().isEmpty()) {
                if (doc.getArchiveCode() == null || !doc.getArchiveCode().contains(archiveCode.trim())) {
                    continue;
                }
            }

            // 元数据过滤（降级路径同样生效，避免索引为空时过滤失效）
            if (metadataService != null) {
                Map<String, String> mv = metadataService.valuesByDocIds(
                        Collections.singletonList(doc.getId())).get(doc.getId());
                if (mv == null) mv = Collections.emptyMap();
                if (!matchFilter(mv.get("retention"), f.get("retention"))) continue;
                if (!matchFilter(mv.get("securityLevel"), f.get("securityLevel"))) continue;
                String dd = mv.get("docDate");
                if (f.get("docDateFrom") != null && (dd == null || dd.isEmpty() || dd.compareTo(f.get("docDateFrom")) < 0)) continue;
                if (f.get("docDateTo") != null && (dd == null || dd.isEmpty() || dd.compareTo(f.get("docDateTo")) > 0)) continue;
            }

            DocFolder folder = doc.getFolderId() != null ? docFolderDao.findById(doc.getFolderId()) : null;

            Map<String, Object> item = new HashMap<>();
            item.put("docId", doc.getId());
            item.put("pageNum", p.getPageNum());
            item.put("fileName", doc.getFileName());
            item.put("archiveCode", doc.getArchiveCode());
            item.put("folderId", doc.getFolderId());
            item.put("folderName", folder != null ? folder.getName() : "全部文件");

            // 构建高亮片段
            String raw = p.getTextContent();
            if (raw != null && !kw.isEmpty()) {
                int idx = raw.toLowerCase().indexOf(kw.toLowerCase());
                if (idx != -1) {
                    int start = Math.max(0, idx - 40);
                    int end = Math.min(raw.length(), idx + kw.length() + 60);
                    String before = raw.substring(start, idx);
                    String match = raw.substring(idx, idx + kw.length());
                    String after = raw.substring(idx + kw.length(), end);
                    item.put("snippet", (start > 0 ? "..." : "") + LocalFulltextIndexService.escapeHtml(before)
                            + "<em>" + LocalFulltextIndexService.escapeHtml(match) + "</em>"
                            + LocalFulltextIndexService.escapeHtml(after) + (end < raw.length() ? "..." : ""));
                } else {
                    item.put("snippet", LocalFulltextIndexService.escapeHtml(raw.length() > 100 ? raw.substring(0, 100) + "..." : raw));
                }
            } else {
                item.put("snippet", raw != null ? LocalFulltextIndexService.escapeHtml(raw.length() > 100 ? raw.substring(0, 100) + "..." : raw) : "");
            }
            hitList.add(item);
        }

        int total = hitList.size();
        fallbackResult.put("total", total);

        int fromIndex = (int) Math.min((long) (pageNum - 1) * pageSize, Integer.MAX_VALUE);
        if (fromIndex >= total) {
            fallbackResult.put("items", Collections.emptyList());
        } else {
            int toIndex = Math.min(fromIndex + pageSize, total);
            fallbackResult.put("items", hitList.subList(fromIndex, toIndex));
        }

        return fallbackResult;
    }

    private boolean matchFilter(String value, String filter) {
        if (filter == null || filter.trim().isEmpty() || "ALL".equalsIgnoreCase(filter.trim())) return true;
        return filter.trim().equals(value);
    }

    /**
     * 从 RapidOCR 返回的 JsonNode 中抽取识别出的纯文本
     */
    private String extractTextFromJsonNode(JsonNode node) {
        if (node == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (node.has("data") && node.get("data").isArray()) {
            for (JsonNode item : node.get("data")) {
                if (item.has("text")) {
                    sb.append(item.get("text").asText()).append(" ");
                }
            }
        } else if (node.has("ocr_result") && node.get("ocr_result").isArray()) {
            for (JsonNode item : node.get("ocr_result")) {
                if (item.has("transcription")) {
                    sb.append(item.get("transcription").asText()).append(" ");
                }
            }
        }
        return sb.toString().trim();
    }

    /**
     * 获取供 PDF.js 前端安全流式访问的双层预览 PDF URL
     */
    public String getPreviewUrl(String docId) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            return null;
        }
        String presigned = minioStorageService.getPresignedUrl(
                minioStorageService.getMinioProperties().getBucketPreview(),
                doc.getPreviewPdfPath(), 2
        );
        if (presigned != null && presigned.startsWith("http")) {
            return presigned;
        }
        // 离线/本地模式，走后端直连预览接口
        return "/api/server/doc/stream-preview/" + docId;
    }

    /**
     * 获取原始文档下载 URL
     */
    public String getDownloadUrl(String docId) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            return null;
        }
        String presigned = minioStorageService.getPresignedUrl(
                minioStorageService.getMinioProperties().getBucketRaw(),
                doc.getRawStoragePath(), 1
        );
        if (presigned != null && presigned.startsWith("http")) {
            return presigned;
        }
        return "/api/server/doc/stream-raw/" + docId;
    }

    /**
     * 过滤并提取 Word 97-2003 (.doc) 二进制 OLE 复合流中的有效正文文本
     * 彻底剔除 OLE/WPS 结构元数据、字体表、样式表与乱码字符
     */
    private List<String> extractCleanDocLines(byte[] bytes) {
        List<String> cleanList = new ArrayList<>();
        if (bytes == null || bytes.length == 0) return cleanList;

        String raw = new String(bytes, java.nio.charset.StandardCharsets.UTF_16LE);
        String[] rawLines = raw.split("[\r\n]+");

        java.util.regex.Pattern oleNoisePattern = java.util.regex.Pattern.compile(
                "WordDocument|SummaryInformation|DocumentSummaryInformation|Root Entry|WpsCustomData|Normal\\.dot|userNormal|KSOProduct|TemplateDocer|commondata|eyJo|Table Paragraph|Times New Roman|宋体|仿宋|黑体|Cambria",
                java.util.regex.Pattern.CASE_INSENSITIVE
        );
        java.util.regex.Pattern chinesePattern = java.util.regex.Pattern.compile("[\u4e00-\u9fa5]");

        for (String rawLine : rawLines) {
            String line = rawLine.replaceAll("[\u0000-\u001f\u007f-\u009f]", "").trim();
            if (line.length() < 2) continue;
            if (oleNoisePattern.matcher(line).find()) continue;

            int readableCount = 0;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if ((ch >= 0x4e00 && ch <= 0x9fa5) ||
                    (ch >= '0' && ch <= '9') ||
                    (ch >= 'a' && ch <= 'z') ||
                    (ch >= 'A' && ch <= 'Z') ||
                    "，。、：；！？（）《》【】“”‘’—…、□■／/·%-+=\\s".indexOf(ch) >= 0 ||
                    Character.isWhitespace(ch)) {
                    readableCount++;
                }
            }
            double ratio = (double) readableCount / line.length();
            if (ratio >= 0.70 && chinesePattern.matcher(line).find()) {
                cleanList.add(line);
            }
        }
        return cleanList;
    }
}
