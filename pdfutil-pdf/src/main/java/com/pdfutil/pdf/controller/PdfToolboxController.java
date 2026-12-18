package com.pdfutil.pdf.controller;

import com.pdfutil.common.core.controller.BaseController;
import com.pdfutil.common.core.domain.AjaxResult;
import com.pdfutil.pdf.toolbox.PdfToolboxService;
import com.pdfutil.pdf.toolbox.ToolboxModels;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** PDF 工具箱接口。仅本机来源跨域，另由 LocalAccessInterceptor 做 token/回环控制。 */
@RestController
@RequestMapping("/api/pdf/toolbox")
@CrossOrigin(origins = {"null"},
        originPatterns = {"http://localhost:*", "http://127.0.0.1:*", "https://localhost:*", "https://127.0.0.1:*"},
        allowedHeaders = {"Content-Type", "X-PDFUtil-Token"},
        methods = {RequestMethod.POST})
public class PdfToolboxController extends BaseController {

    @Autowired
    private PdfToolboxService toolboxService;

    /** 批量套同一操作，逐文件结果报告，单文件失败不中断。 */
    @PostMapping("/execute")
    public AjaxResult execute(@RequestBody ToolboxModels.Request req) {
        try {
            return success(toolboxService.execute(req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }
}
