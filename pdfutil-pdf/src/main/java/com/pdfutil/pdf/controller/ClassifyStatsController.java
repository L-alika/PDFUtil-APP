package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.classify.ClassifyModels;
import com.pdfutil.pdf.classify.ClassifyService;
import com.pdfutil.pdf.stats.ConvertStatsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 智能分类 + 转换统计接口。仅本机跨域，另由 LocalAccessInterceptor 控制。 */
@RestController
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE})
public class ClassifyStatsController extends BaseController {

    @Autowired private ClassifyService classifyService;
    @Autowired private ConvertStatsService statsService;

    @GetMapping("/api/pdf/classify/rules")
    public AjaxResult rules() {
        return success(classifyService.listRules());
    }

    @PostMapping("/api/pdf/classify/rules")
    public AjaxResult saveRule(@RequestBody ClassifyModels.Rule rule) {
        try {
            return success(classifyService.saveRule(rule));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @DeleteMapping("/api/pdf/classify/rules/{id}")
    public AjaxResult deleteRule(@PathVariable String id) {
        try {
            classifyService.deleteRule(id);
            return success();
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @PostMapping("/api/pdf/classify/dry-run")
    public AjaxResult dryRun(@RequestBody(required = false) ClassifyModels.RunRequest req) {
        try {
            return success(classifyService.dryRun(req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @PostMapping("/api/pdf/classify/execute")
    public AjaxResult execute(@RequestBody(required = false) ClassifyModels.RunRequest req) {
        try {
            return success(classifyService.execute(req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/api/pdf/classify/runs")
    public AjaxResult runs(@RequestParam(defaultValue = "20") int limit) {
        return success(classifyService.listRuns(limit));
    }

    @PostMapping("/api/pdf/classify/runs/{id}/rollback")
    public AjaxResult rollback(@PathVariable String id) {
        try {
            return success(classifyService.rollback(id));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/api/pdf/stats/overview")
    public AjaxResult overview(@RequestParam(defaultValue = "day") String granularity) {
        try {
            return success(statsService.stats(granularity));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @GetMapping("/api/pdf/stats/export.csv")
    public void exportCsv(@RequestParam(defaultValue = "day") String granularity,
                          HttpServletResponse response) throws IOException {
        String csv;
        try {
            csv = statsService.exportCsv(granularity);
        } catch (IllegalArgumentException e) {
            response.setStatus(400);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write(e.getMessage());
            return;
        }
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"convert-stats.csv\"");
        response.getOutputStream().write(csv.getBytes(StandardCharsets.UTF_8));
    }
}
