package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.table.TableOcrService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** 表格识别转 Excel 接口。仅本机跨域，另由 LocalAccessInterceptor 控制。 */
@RestController
@RequestMapping("/api/pdf/table")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.POST})
public class TableOcrController extends BaseController {

    @Autowired
    private TableOcrService tableOcrService;

    @PostMapping("/recognize")
    public AjaxResult recognize(@RequestBody TableOcrService.RecognizeRequest req) {
        try {
            return success(tableOcrService.recognize(req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }

    @PostMapping("/export")
    public AjaxResult export(@RequestBody TableOcrService.ExportRequest req) {
        try {
            return success(tableOcrService.export(req));
        } catch (Exception e) {
            return error(e.getMessage());
        }
    }
}
