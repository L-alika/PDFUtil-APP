package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.qc.PreflightQcService;
import com.pdfutil.pdf.qc.QcModels;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 转换前质检接口。仅本机来源跨域，另由 LocalAccessInterceptor 做 token/回环控制。
 */
@RestController
@RequestMapping("/api/pdf/qc")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST})
public class PreflightQcController extends BaseController {

    @Autowired
    private PreflightQcService qcService;

    /** 提交质检：小批量同步完成，大批量异步（轮询 GET /jobs/{id}）。 */
    @PostMapping("/jobs")
    public AjaxResult create(@RequestBody QcModels.CreateRequest req) {
        try {
            List<File> files = qcService.collect(req);
            return success(qcService.submit(files));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/jobs")
    public AjaxResult list() {
        return success(qcService.list());
    }

    @GetMapping("/jobs/{id}")
    public AjaxResult get(@PathVariable String id) {
        QcModels.Job job = qcService.get(id);
        if (job == null) return error("质检报告不存在: " + id);
        return success(job);
    }

    @GetMapping("/jobs/{id}/export")
    public void export(@PathVariable String id, HttpServletResponse response) throws IOException {
        QcModels.Job job = qcService.get(id);
        if (job == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("质检报告不存在: " + id);
            return;
        }
        byte[] bytes = qcService.toCsv(job).getBytes(StandardCharsets.UTF_8);
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition",
                "attachment; filename=\"preflight-qc-" + id + ".csv\"");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}
