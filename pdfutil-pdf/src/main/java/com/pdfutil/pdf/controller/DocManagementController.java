package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.common.storage.MinioStorageService;
import com.pdfutil.pdf.dao.DocFolderDao;
import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.dao.DocPageDao;
import com.pdfutil.pdf.dao.DocTaskDao;
import com.pdfutil.pdf.domain.DocFolder;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.domain.DocPage;
import com.pdfutil.pdf.domain.DocTask;
import com.pdfutil.pdf.service.DocManagementService;
import com.pdfutil.pdf.service.EsSearchService;
import com.pdfutil.pdf.metadata.MetadataService;
import com.pdfutil.pdf.search.LocalFulltextIndexService;
import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletResponse;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 服务器文档管理与全文检索 REST 接口控制器
 *
 * 提供目录文件夹管理、文档上传、状态查询、MinIO 安全预览/下载链接获取，以及 Elasticsearch 全文高亮检索。
 *
 * @author Alika
 */
@RestController
@RequestMapping("/api/server/doc")
// 仅允许本机来源跨域（Vue 开发代理/Electron）；同源部署不需要 CORS。
// 接口本身另由 LocalAccessInterceptor 做 token/回环访问控制。
@CrossOrigin(originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
public class DocManagementController extends BaseController {

    private static final Logger log = LoggerFactory.getLogger(DocManagementController.class);

    @Autowired
    private DocManagementService docManagementService;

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
    private MetadataService metadataService;

    @Autowired(required = false)
    private LocalFulltextIndexService localFulltextIndexService;

    // ==========================================
    // 目录文件夹管理接口
    // ==========================================

    /**
     * 获取所有文件夹目录列表
     */
    @GetMapping("/folders")
    public AjaxResult listFolders() {
        return AjaxResult.success(docFolderDao.listAll());
    }

    /**
     * 新建文件夹目录
     */
    @PostMapping("/folders")
    public AjaxResult createFolder(@RequestBody DocFolder folder) {
        if (folder == null || folder.getName() == null || folder.getName().trim().isEmpty()) {
            return AjaxResult.error("文件夹名称不能为空");
        }
        if (folder.getParentId() == null || folder.getParentId().trim().isEmpty()) {
            folder.setParentId("0");
        }
        // 不接受客户端自带 id：与已有目录同 id 会覆盖缓存中的原目录，
        // 自带 id=parentId 还能造出父子环使前端递归统计栈溢出
        folder.setId(null);
        if (!"0".equals(folder.getParentId()) && docFolderDao.findById(folder.getParentId()) == null) {
            return AjaxResult.error("父文件夹不存在");
        }
        docFolderDao.insert(folder);
        return AjaxResult.success("目录创建成功", folder);
    }

    /**
     * 重命名/更新文件夹
     */
    @PutMapping("/folders/{folderId}")
    public AjaxResult updateFolder(@PathVariable("folderId") String folderId, @RequestBody DocFolder folder) {
        DocFolder existing = docFolderDao.findById(folderId);
        if (existing == null) {
            return AjaxResult.error("文件夹不存在");
        }
        if (folder != null && folder.getName() != null && !folder.getName().trim().isEmpty()) {
            existing.setName(folder.getName().trim());
        }
        docFolderDao.update(existing);
        return AjaxResult.success("重命名成功", existing);
    }

    /**
     * 删除文件夹
     */
    @DeleteMapping("/folders/{folderId}")
    public AjaxResult deleteFolder(@PathVariable("folderId") String folderId) {
        docFolderDao.delete(folderId);
        return AjaxResult.success("目录删除成功");
    }

    // ==========================================
    // 文档管理接口
    // ==========================================

    /**
     * 上传文档至指定文件夹，并创建后台异步解析与 OCR 索引任务
     */
    @PostMapping("/upload")
    public AjaxResult uploadDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "archiveCode", required = false) String archiveCode,
            @RequestParam(value = "deptId", required = false, defaultValue = "0") String deptId,
            @RequestParam(value = "folderId", required = false, defaultValue = "0") String folderId,
            @RequestParam(value = "operator", required = false, defaultValue = "anonymous") String operator) {
        if (file == null || file.isEmpty()) {
            return AjaxResult.error("上传文件不能为空");
        }
        // operator/deptId 仅为记录字段（无登录体系，不能作为权限依据），
        // 这里做格式校验防止伪造超长/控制字符污染记录；访问控制见 LocalAccessInterceptor。
        String safeOperator = sanitizeOperator(operator);
        String safeDeptId = sanitizeDeptId(deptId);
        if (safeDeptId == null) {
            return AjaxResult.error("deptId 格式不合法");
        }
        try {
            DocInfo doc = docManagementService.uploadDocument(file, archiveCode, safeDeptId, folderId, safeOperator);
            return AjaxResult.success("文档上传成功，已提交后台进行全文解析与索引", doc);
        } catch (Exception e) {
            log.error("文档上传处理失败", e);
            return AjaxResult.error("文档上传失败: " + e.getMessage());
        }
    }

    /**
     * 查询文档列表 (支持按目录、关键词、档号过滤及分页)
     */
    @GetMapping("/list")
    public AjaxResult listDocuments(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "archiveCode", required = false) String archiveCode,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "deptId", required = false) String deptId,
            @RequestParam(value = "folderId", required = false, defaultValue = "ALL") String folderId,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "12") int pageSize) {
        if (deptId != null && sanitizeDeptId(deptId) == null) {
            return AjaxResult.error("deptId 格式不合法");
        }
        List<DocInfo> list = docInfoDao.findList(keyword, archiveCode, status, deptId, folderId, pageNum, pageSize);
        if (metadataService != null) {
            java.util.Map<String, java.util.Map<String, String>> meta = metadataService.valuesByDocIds(
                    list.stream().map(DocInfo::getId).collect(java.util.stream.Collectors.toList()));
            for (DocInfo d : list) d.setMetadata(meta.get(d.getId()));
        }
        int total = docInfoDao.count(keyword, archiveCode, status, deptId, folderId);

        Map<String, Object> data = new HashMap<>();
        data.put("rows", list);
        data.put("total", total);
        return AjaxResult.success(data);
    }

    /**
     * 删除文档
     */
    @DeleteMapping("/{docId}")
    public AjaxResult deleteDocument(@PathVariable("docId") String docId) {
        docInfoDao.deleteById(docId);
        docPageDao.deleteByDocId(docId);
        if (metadataService != null) metadataService.deleteRecord(docId);
        if (localFulltextIndexService != null) localFulltextIndexService.deleteDocument(docId);
        return AjaxResult.success("文档删除成功");
    }

    /**
     * 查询文档详情及分页文本信息
     */
    @GetMapping("/detail/{docId}")
    public AjaxResult getDocumentDetail(@PathVariable("docId") String docId) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            return AjaxResult.error("文档不存在");
        }
        List<DocPage> pages = docPageDao.findByDocId(docId);

        if (metadataService != null) {
            java.util.Map<String, String> meta = metadataService.valuesByDocIds(
                    java.util.Collections.singletonList(doc.getId())).get(doc.getId());
            doc.setMetadata(meta);
        }
        Map<String, Object> data = new HashMap<>();
        data.put("doc", doc);
        data.put("pages", pages);
        return AjaxResult.success(data);
    }

    /**
     * 获取 PDF.js 在线安全流式预览 URL
     */
    @PostMapping("/prepare-preview/{docId}")
    public AjaxResult preparePreview(@PathVariable("docId") String docId) {
        try {
            docManagementService.preparePreview(docId);
            return AjaxResult.success("预览任务已提交");
        } catch (Exception ex) {
            return AjaxResult.error(ex.getMessage());
        }
    }

    @GetMapping("/preview-url/{docId}")
    public AjaxResult getPreviewUrl(@PathVariable("docId") String docId) {
        String previewUrl = docManagementService.getPreviewUrl(docId);
        if (previewUrl == null) {
            return AjaxResult.error("未找到可供预览的文档文件");
        }
        Map<String, Object> data = new HashMap<>();
        data.put("previewUrl", previewUrl);
        return AjaxResult.success(data);
    }

    /**
     * 获取原件直接下载 URL
     */
    @GetMapping("/download-url/{docId}")
    public AjaxResult getDownloadUrl(@PathVariable("docId") String docId) {
        String downloadUrl = docManagementService.getDownloadUrl(docId);
        if (downloadUrl == null) {
            return AjaxResult.error("未找到原始文档文件");
        }
        Map<String, Object> data = new HashMap<>();
        data.put("downloadUrl", downloadUrl);
        return AjaxResult.success(data);
    }

    /**
     * 流式输出双层预览 PDF (供 PDF.js 直连渲染)
     */
    @GetMapping("/stream-preview/{docId}")
    public void streamPreviewPdf(@PathVariable("docId") String docId, HttpServletResponse response) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        InputStream is = minioStorageService.getObjectStream(
                minioStorageService.getMinioProperties().getBucketPreview(),
                doc.getPreviewPdfPath()
        );
        if (is == null && "pdf".equalsIgnoreCase(doc.getFileExt())) {
            is = minioStorageService.getObjectStream(
                    minioStorageService.getMinioProperties().getBucketRaw(),
                    doc.getRawStoragePath()
            );
        }
        if (is == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        try {
            response.setContentType("application/pdf");
            response.setHeader("Content-Disposition", "inline; filename=\""
                    + URLEncoder.encode(doc.getFileName() != null ? doc.getFileName() : "preview.pdf",
                            StandardCharsets.UTF_8.name()) + "\"");
            IOUtils.copy(is, response.getOutputStream());
            response.flushBuffer();
        } catch (Exception e) {
            log.error("流式输出预览文件异常: {}", e.getMessage());
        } finally {
            try { is.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 流式下载原始文件
     */
    @GetMapping("/stream-raw/{docId}")
    public void streamRawFile(@PathVariable("docId") String docId, HttpServletResponse response) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        InputStream is = minioStorageService.getObjectStream(
                minioStorageService.getMinioProperties().getBucketRaw(),
                doc.getRawStoragePath()
        );
        if (is == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        try {
            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition", "attachment; filename=\""
                    + URLEncoder.encode(doc.getFileName() != null ? doc.getFileName() : "download",
                            StandardCharsets.UTF_8.name()) + "\"");
            IOUtils.copy(is, response.getOutputStream());
            response.flushBuffer();
        } catch (Exception e) {
            log.error("流式下载原始文件异常: {}", e.getMessage());
        } finally {
            try { is.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 查询后台任务进度与状态
     */
    @GetMapping("/task/{taskId}")
    public AjaxResult getTaskStatus(@PathVariable("taskId") String taskId) {
        DocTask task = docTaskDao.findById(taskId);
        if (task == null) {
            return AjaxResult.error("任务不存在");
        }
        return AjaxResult.success(task);
    }

    /**
     * 全文检索接口 (优先走 Elasticsearch，支持本地全文高亮降级)
     */
    @PostMapping("/search")
    public AjaxResult searchFulltext(@RequestBody(required = false) Map<String, Object> params) {
        if (params == null) {
            params = java.util.Collections.emptyMap();
        }
        // 参数类型不符（数字等）不应 ClassCastException 冒泡成 500
        String keyword = params.get("keyword") != null ? String.valueOf(params.get("keyword")) : null;
        String archiveCode = params.get("archiveCode") != null ? String.valueOf(params.get("archiveCode")) : null;
        String folderId = params.get("folderId") != null ? String.valueOf(params.get("folderId")) : null;
        int pageNum = parseIntParam(params.get("pageNum"), 1);
        int pageSize = parseIntParam(params.get("pageSize"), 10);
        Map<String, String> filters = new java.util.HashMap<>();
        for (String key : new String[]{"retention", "securityLevel", "docDateFrom", "docDateTo"}) {
            Object v = params.get(key);
            if (v != null && !String.valueOf(v).trim().isEmpty()) filters.put(key, String.valueOf(v).trim());
        }

        Map<String, Object> searchResult = docManagementService.searchFulltext(keyword, archiveCode, folderId, filters, pageNum, pageSize);
        return AjaxResult.success(searchResult);
    }

    private int parseIntParam(Object v, int def) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v).trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    /** 全量重建本地全文索引（存量文档一键建索引，异步，进度可查） */
    @PostMapping("/search/rebuild-index")
    public AjaxResult rebuildIndex() {
        if (localFulltextIndexService == null) return AjaxResult.error("本地全文索引未启用");
        return AjaxResult.success(localFulltextIndexService.rebuildAll());
    }

    @GetMapping("/search/index-status")
    public AjaxResult indexStatus() {
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("available", localFulltextIndexService != null && localFulltextIndexService.isAvailable());
        data.put("rebuilding", localFulltextIndexService != null && localFulltextIndexService.isRebuilding());
        data.put("progress", localFulltextIndexService != null ? localFulltextIndexService.rebuildProgress() : null);
        return AjaxResult.success(data);
    }

    /**
     * 操作人仅为记录字段：去空白、去控制字符、限长，空时记为 anonymous，
     * 不再默认伪装成 admin。
     */
    private String sanitizeOperator(String operator) {
        if (operator == null) {
            return "anonymous";
        }
        String cleaned = operator.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) {
            return "anonymous";
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    /**
     * deptId 仅允许字母、数字、下划线、连字符（最长 64），不合法返回 null。
     * 注意这只是格式校验，不构成部门权限隔离。
     */
    private String sanitizeDeptId(String deptId) {
        if (deptId == null || deptId.trim().isEmpty()) {
            return "0";
        }
        String value = deptId.trim();
        return value.matches("[A-Za-z0-9_-]{1,64}") ? value : null;
    }
}
