package com.pdfutil.pdf.toolbox;

import java.util.List;

/** PDF 工具箱请求/响应模型。密码字段只在请求内传递，不落盘不记日志。 */
public class ToolboxModels {

    public static class BookmarkItem {
        public String title;
        /** 1 起始页码 */
        public int page;
    }

    public static class Request {
        /** compress/encrypt/decrypt/watermark/pagenumber/bookmarks/rotate/delete-pages/extract-pages/reorder */
        public String operation;
        /** 输入文件路径列表（批量套同一操作） */
        public List<String> files;
        /** 或输入目录（递归收集 PDF） */
        public String inputDir;
        /** 输出目录，空则源文件同目录 */
        public String outputDir;
        /** 打开加密 PDF 的密码（decrypt 时为原密码） */
        public String password;

        // 压缩
        public Integer targetDpi;
        public Float jpegQuality;

        // 加密
        public String userPassword;
        public String ownerPassword;
        public Boolean allowPrint;
        public Boolean allowCopy;
        public Boolean allowModify;

        // 水印
        public String watermarkText;
        public Float watermarkFontSize;
        public String watermarkColor;
        public Float watermarkOpacity;
        public Float watermarkAngle;
        public Boolean watermarkTile;

        // 页码
        public String pageNumberPosition;
        public Integer pageNumberStart;
        public String pageNumberFormat;

        // 书签
        public List<BookmarkItem> bookmarks;
        public Boolean bookmarksFromFilename;
        public Boolean clearBookmarks;
        public Boolean keepExistingBookmarks;

        // 页面操作：页码表达式如 "1,3,5-8"；reorder 为新顺序如 "3,1,2,4-"
        public String pages;
        public Integer rotateDegrees;
    }

    public static class FileResult {
        public String inputPath;
        public String fileName;
        public boolean success;
        public String outputPath;
        public long inputSize;
        public long outputSize;
        public int pageCount;
        public String message;
    }

    public static class Response {
        public String operation;
        public int total;
        public int succeeded;
        public int failed;
        public List<FileResult> results;
    }
}
