package com.pdfutil.pdf.qc;

import java.util.ArrayList;
import java.util.List;

/** 转换前质检数据模型。状态：PASS 通过 / WARN 警告 / FAIL 不合格。 */
public class QcModels {

    public static class CheckItem {
        private String name;
        private String status;
        private String measured;
        private String message;
        public CheckItem() {}
        public CheckItem(String name, String status, String measured, String message) {
            this.name = name; this.status = status; this.measured = measured; this.message = message;
        }
        public String getName() { return name; }
        public void setName(String v) { this.name = v; }
        public String getStatus() { return status; }
        public void setStatus(String v) { this.status = v; }
        public String getMeasured() { return measured; }
        public void setMeasured(String v) { this.measured = v; }
        public String getMessage() { return message; }
        public void setMessage(String v) { this.message = v; }
    }

    public static class FileResult {
        private String path;
        private String fileName;
        private String status;
        private long sizeBytes;
        private Integer pageCount;
        private List<CheckItem> checks = new ArrayList<>();
        public String getPath() { return path; }
        public void setPath(String v) { this.path = v; }
        public String getFileName() { return fileName; }
        public void setFileName(String v) { this.fileName = v; }
        public String getStatus() { return status; }
        public void setStatus(String v) { this.status = v; }
        public long getSizeBytes() { return sizeBytes; }
        public void setSizeBytes(long v) { this.sizeBytes = v; }
        public Integer getPageCount() { return pageCount; }
        public void setPageCount(Integer v) { this.pageCount = v; }
        public List<CheckItem> getChecks() { return checks; }
        public void setChecks(List<CheckItem> v) { this.checks = v; }
    }

    public static class Summary {
        private int total;
        private int pass;
        private int warn;
        private int fail;
        public int getTotal() { return total; }
        public void setTotal(int v) { this.total = v; }
        public int getPass() { return pass; }
        public void setPass(int v) { this.pass = v; }
        public int getWarn() { return warn; }
        public void setWarn(int v) { this.warn = v; }
        public int getFail() { return fail; }
        public void setFail(int v) { this.fail = v; }
    }

    public static class Job {
        private String id;
        /** RUNNING / COMPLETED / FAILED */
        private String status;
        private String createdAt;
        private String finishedAt;
        private String error;
        private Summary summary = new Summary();
        private List<FileResult> results = new ArrayList<>();
        public String getId() { return id; }
        public void setId(String v) { this.id = v; }
        public String getStatus() { return status; }
        public void setStatus(String v) { this.status = v; }
        public String getCreatedAt() { return createdAt; }
        public void setCreatedAt(String v) { this.createdAt = v; }
        public String getFinishedAt() { return finishedAt; }
        public void setFinishedAt(String v) { this.finishedAt = v; }
        public String getError() { return error; }
        public void setError(String v) { this.error = v; }
        public Summary getSummary() { return summary; }
        public void setSummary(Summary v) { this.summary = v; }
        public List<FileResult> getResults() { return results; }
        public void setResults(List<FileResult> v) { this.results = v; }
    }

    public static class CreateRequest {
        /** 目录路径（与 paths 二选一或同时） */
        private String path;
        private List<String> paths;
        private Boolean recursive;
        public String getPath() { return path; }
        public void setPath(String v) { this.path = v; }
        public List<String> getPaths() { return paths; }
        public void setPaths(List<String> v) { this.paths = v; }
        public Boolean getRecursive() { return recursive; }
        public void setRecursive(Boolean v) { this.recursive = v; }
    }
}
