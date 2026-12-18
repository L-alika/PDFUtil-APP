package com.pdfutil.pdf.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.service.OcrProofreadingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;

/**
 * OCR 校对台接口。
 *
 * 路径在 /api/server/doc/** 下，已被 LocalAccessInterceptor 覆盖
 * （token/回环校验），CORS 仅本机来源，与 DocManagementController 一致。
 * docId 只用于查文档记录，文件路径由服务端存储记录决定，不接受客户端路径，
 * 无路径穿越面。
 */
@RestController
@RequestMapping("/api/server/doc/proofreading")
@CrossOrigin(originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT})
public class OcrProofreadingController extends BaseController {

    private static final Logger log = LoggerFactory.getLogger(OcrProofreadingController.class);

    @Autowired
    private OcrProofreadingService proofreadingService;

    /** 获取校对数据；无 sidecar 时 data.hasData=false，前端引导重新 OCR。 */
    @GetMapping("/{docId}")
    public AjaxResult getProofData(@PathVariable("docId") String docId) {
        try {
            ObjectNode data = proofreadingService.loadProofData(docId);
            Map<String, Object> result = new HashMap<>();
            result.put("hasData", data != null);
            result.put("proof", data);
            return AjaxResult.success(result);
        } catch (Exception e) {
            log.error("读取 OCR 校对数据失败 docId={}", docId, e);
            return AjaxResult.error(e.getMessage());
        }
    }

    /** 保存修正（行 text/checked），带 baseUpdatedAt 乐观冲突检测。 */
    @PutMapping("/{docId}")
    public AjaxResult saveCorrections(@PathVariable("docId") String docId,
                                      @RequestBody JsonNode body) {
        try {
            return AjaxResult.success(proofreadingService.saveCorrections(docId, body));
        } catch (Exception e) {
            log.error("保存 OCR 校对修正失败 docId={}", docId, e);
            return AjaxResult.error(e.getMessage());
        }
    }

    /** 重新 OCR：pageIndex 缺省整档，指定则只重跑该页（0 基）。 */
    @PostMapping("/{docId}/re-ocr")
    public AjaxResult reOcr(@PathVariable("docId") String docId,
                            @RequestParam(value = "pageIndex", required = false, defaultValue = "-1") int pageIndex) {
        try {
            return AjaxResult.success(proofreadingService.reOcr(docId, pageIndex));
        } catch (Exception e) {
            log.error("OCR 校对重新识别失败 docId={} page={}", docId, pageIndex, e);
            return AjaxResult.error(e.getMessage());
        }
    }

    /** 页面渲染图（PNG），dpi 缺省用校对 DPI。 */
    @GetMapping("/{docId}/page-image/{pageIndex}")
    public void pageImage(@PathVariable("docId") String docId,
                          @PathVariable("pageIndex") int pageIndex,
                          @RequestParam(value = "dpi", required = false, defaultValue = "0") int dpi,
                          HttpServletResponse response) {
        try {
            byte[] png = proofreadingService.renderPageImage(docId, pageIndex, dpi);
            response.setContentType("image/png");
            response.setContentLength(png.length);
            response.getOutputStream().write(png);
            response.flushBuffer();
        } catch (IllegalArgumentException e) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        } catch (Exception e) {
            log.error("渲染校对页面图失败 docId={} page={}", docId, pageIndex, e);
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }

    /** 用修正文本重建双层 PDF：mode=new（默认）/overwrite（备份后覆盖）。 */
    @PostMapping("/{docId}/rebuild")
    public AjaxResult rebuild(@PathVariable("docId") String docId,
                              @RequestBody(required = false) JsonNode body) {
        try {
            String mode = body != null ? body.path("mode").asText("new") : "new";
            if (!"new".equals(mode) && !"overwrite".equals(mode)) {
                return AjaxResult.error("mode 只支持 new/overwrite");
            }
            OcrProofreadingService.RebuildResult rebuilt =
                    proofreadingService.rebuildPdf(docId, mode);
            Map<String, Object> result = new HashMap<>();
            result.put("fileName", rebuilt.fileName);
            // new 为新建文档 id（已存入文档存储，可在文档列表预览/下载），overwrite 为原 id
            result.put("docId", rebuilt.docId);
            result.put("mode", mode);
            return AjaxResult.success(result);
        } catch (Exception e) {
            log.error("OCR 校对重建 PDF 失败 docId={}", docId, e);
            return AjaxResult.error(e.getMessage());
        }
    }
}
