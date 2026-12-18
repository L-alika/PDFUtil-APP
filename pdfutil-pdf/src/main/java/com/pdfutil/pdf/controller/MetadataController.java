package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.metadata.MetadataModels;
import com.pdfutil.pdf.metadata.MetadataService;
import com.pdfutil.pdf.search.LocalFulltextIndexService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 档案元数据模板与批量著录接口。仅本机跨域，另由 LocalAccessInterceptor 控制。 */
@RestController
@RequestMapping("/api/pdf/metadata")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
public class MetadataController extends BaseController {

    @Autowired
    private MetadataService metadataService;

    @Autowired(required = false)
    private LocalFulltextIndexService localFulltextIndexService;

    private void reindexAfterMetadata(List<String> docIds) {
        if (localFulltextIndexService == null) return;
        if (docIds == null || docIds.isEmpty() || docIds.size() > 200) {
            localFulltextIndexService.rebuildAll();
        } else {
            for (String id : docIds) localFulltextIndexService.indexDocument(id);
        }
    }

    @GetMapping("/templates")
    public AjaxResult templates() {
        return success(metadataService.listTemplates());
    }

    @PostMapping("/templates")
    public AjaxResult saveTemplate(@RequestBody MetadataModels.Template template) {
        try {
            return success(metadataService.saveTemplate(template));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @DeleteMapping("/templates/{id}")
    public AjaxResult deleteTemplate(@PathVariable String id) {
        try {
            metadataService.deleteTemplate(id);
            return success("模板已删除");
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @PostMapping("/apply")
    public AjaxResult apply(@RequestBody MetadataModels.ApplyRequest req) {
        try {
            Object r = metadataService.apply(req);
            reindexAfterMetadata(req.docIds);
            return success(r);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/records")
    public AjaxResult records(@RequestParam(required = false) String templateId) {
        return success(metadataService.listRecords(templateId));
    }

    @GetMapping("/records/{docId}")
    public AjaxResult record(@PathVariable String docId) {
        MetadataModels.DocMetadata r = metadataService.getRecord(docId);
        return r == null ? error("该文档尚未著录") : success(r);
    }

    @PutMapping("/records/{docId}")
    public AjaxResult saveRecord(@PathVariable String docId,
                                 @RequestBody MetadataModels.SaveRecordRequest req) {
        try {
            Object r = metadataService.saveRecord(docId, req);
            reindexAfterMetadata(java.util.Collections.singletonList(docId));
            return success(r);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @PostMapping("/validate")
    public AjaxResult validate(@RequestBody Map<String, Object> body) {
        try {
            String templateId = body.get("templateId") == null ? null : String.valueOf(body.get("templateId"));
            @SuppressWarnings("unchecked")
            List<String> docIds = (List<String>) body.get("docIds");
            return success(metadataService.validate(templateId, docIds));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/export")
    public void export(@RequestParam String templateId,
                       @RequestParam(defaultValue = "xlsx") String format,
                       HttpServletResponse response) throws IOException {
        boolean csv = "csv".equalsIgnoreCase(format);
        byte[] data = csv ? metadataService.exportCsv(templateId) : metadataService.exportXlsx(templateId);
        String name = URLEncoder.encode("档案目录." + (csv ? "csv" : "xlsx"), StandardCharsets.UTF_8.name())
                .replace("+", "%20");
        response.setContentType(csv ? "text/csv;charset=UTF-8"
                : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + name);
        response.getOutputStream().write(data);
    }

    @PostMapping("/import")
    public AjaxResult importCatalog(@RequestParam String templateId,
                                    @RequestParam("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) return error("导入文件为空");
            Object r = metadataService.importCatalog(templateId, file.getOriginalFilename(), file.getInputStream());
            reindexAfterMetadata(null);
            return success(r);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (IOException e) {
            return error("导入文件读取失败: " + e.getMessage());
        }
    }
}
