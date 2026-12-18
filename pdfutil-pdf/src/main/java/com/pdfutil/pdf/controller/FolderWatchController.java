package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.domain.WatchRule;
import com.pdfutil.pdf.service.FolderWatchService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文件夹监控 API：规则 CRUD/启停/立即扫描/失败重试/历史与失败清单。
 * 路径 /api/pdf/watch/** 已纳入 LocalAccessInterceptor，CORS 仅本机。
 */
@RestController
@RequestMapping("/api/pdf/watch")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "Authorization", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
public class FolderWatchController extends BaseController {

    @Autowired
    private FolderWatchService folderWatchService;

    @GetMapping("/rules")
    public AjaxResult list() {
        return AjaxResult.success(folderWatchService.listRules());
    }

    @PostMapping("/rules")
    public AjaxResult create(@RequestBody WatchRule rule,
                             @RequestParam(value = "confirmDelete", required = false,
                                     defaultValue = "false") boolean confirmDelete) {
        try {
            return AjaxResult.success(folderWatchService.createRule(rule, confirmDelete));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PutMapping("/rules/{id}")
    public AjaxResult update(@PathVariable String id, @RequestBody WatchRule rule,
                             @RequestParam(value = "confirmDelete", required = false,
                                     defaultValue = "false") boolean confirmDelete) {
        try {
            return AjaxResult.success(folderWatchService.updateRule(id, rule, confirmDelete));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @DeleteMapping("/rules/{id}")
    public AjaxResult delete(@PathVariable String id) {
        try {
            folderWatchService.deleteRule(id);
            return AjaxResult.success("监控规则已删除（已处理记录一并清除，源文件不受影响）");
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/rules/{id}/enable")
    public AjaxResult enable(@PathVariable String id) {
        try {
            return AjaxResult.success(folderWatchService.setEnabled(id, true));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/rules/{id}/disable")
    public AjaxResult disable(@PathVariable String id) {
        try {
            return AjaxResult.success(folderWatchService.setEnabled(id, false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/rules/{id}/scan")
    public AjaxResult scan(@PathVariable String id) {
        try {
            return AjaxResult.success(folderWatchService.scanNow(id));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/rules/{id}/retry-failed")
    public AjaxResult retryFailed(@PathVariable String id) {
        try {
            int reset = folderWatchService.retryFailed(id);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reset", reset);
            return AjaxResult.success(data);
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @GetMapping("/history")
    public AjaxResult history(@RequestParam(value = "ruleId", required = false) String ruleId,
                              @RequestParam(value = "limit", required = false,
                                      defaultValue = "100") int limit) {
        return AjaxResult.success(folderWatchService.listHistory(ruleId, limit));
    }

    @GetMapping("/failed")
    public AjaxResult failed(@RequestParam(value = "ruleId", required = false) String ruleId) {
        return AjaxResult.success(folderWatchService.listFailed(ruleId));
    }
}
