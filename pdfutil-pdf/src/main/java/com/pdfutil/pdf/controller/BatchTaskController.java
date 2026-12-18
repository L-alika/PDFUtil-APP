package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.domain.BatchTask;
import com.pdfutil.pdf.service.BatchTaskService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 批量任务中心 API：创建/列表/详情/暂停/继续/取消/失败重试/删除。
 *
 * 路径 /api/pdf/tasks/** 已纳入 LocalAccessInterceptor 保护
 * （见 LocalAccessConfig），CORS 仅允许本机来源，与 DesktopApiController 一致。
 */
@RestController
@RequestMapping("/api/pdf/tasks")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "Authorization", "X-PDFUtil-Token"},
        methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE})
public class BatchTaskController extends BaseController {

    @Autowired
    private BatchTaskService batchTaskService;

    @PostMapping
    public AjaxResult create(
            @RequestParam("inputDir") String inputDir,
            @RequestParam(value = "outputDir", required = false) String outputDir,
            @RequestParam(value = "outputMode", required = false, defaultValue = "double") String outputMode,
            @RequestParam(value = "filenamePrefix", required = false) String filenamePrefix,
            @RequestParam(value = "filenameSuffix", required = false) String filenameSuffix,
            @RequestParam(value = "sortRule", required = false, defaultValue = "3") int sortRule,
            @RequestParam(value = "folderCreateRule", required = false, defaultValue = "4") int folderCreateRule,
            @RequestParam(value = "pdfNameSource", required = false, defaultValue = "1") int pdfNameSource,
            @RequestParam(value = "splitType", required = false) String splitType,
            @RequestParam(value = "splitStartPage", required = false) Integer splitStartPage,
            @RequestParam(value = "splitEndPage", required = false) Integer splitEndPage) {
        try {
            BatchTask task = batchTaskService.createTask(inputDir, outputDir, outputMode,
                    filenamePrefix, filenameSuffix, sortRule, folderCreateRule, pdfNameSource,
                    splitType, splitStartPage, splitEndPage);
            return AjaxResult.success(batchTaskService.toView(task, false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @GetMapping
    public AjaxResult list() {
        List<Map<String, Object>> views = new ArrayList<>();
        for (BatchTask task : batchTaskService.listTasks()) {
            views.add(batchTaskService.toView(task, false));
        }
        return AjaxResult.success(views);
    }

    @GetMapping("/{id}")
    public AjaxResult detail(@PathVariable String id) {
        try {
            return AjaxResult.success(batchTaskService.toView(batchTaskService.getTask(id), true));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/{id}/pause")
    public AjaxResult pause(@PathVariable String id) {
        try {
            return AjaxResult.success(batchTaskService.toView(batchTaskService.pauseTask(id), false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/{id}/resume")
    public AjaxResult resume(@PathVariable String id) {
        try {
            return AjaxResult.success(batchTaskService.toView(batchTaskService.resumeTask(id), false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/{id}/cancel")
    public AjaxResult cancel(@PathVariable String id) {
        try {
            return AjaxResult.success(batchTaskService.toView(batchTaskService.cancelTask(id), false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @PostMapping("/{id}/retry-failed")
    public AjaxResult retryFailed(@PathVariable String id) {
        try {
            return AjaxResult.success(batchTaskService.toView(batchTaskService.retryFailed(id), false));
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public AjaxResult delete(@PathVariable String id) {
        try {
            batchTaskService.deleteTask(id);
            return AjaxResult.success("任务记录已删除");
        } catch (IllegalArgumentException e) {
            return AjaxResult.error(e.getMessage());
        }
    }
}
