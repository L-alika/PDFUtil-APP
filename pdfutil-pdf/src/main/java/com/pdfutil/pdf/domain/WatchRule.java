package com.pdfutil.pdf.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * 文件夹监控规则：源目录出现新文件后自动建批量任务转换归档。
 * 规则与处理记录持久化到数据目录 watch.json，重启恢复。
 * disposition: KEEP 保留 / MOVE 移到已处理目录 / DELETE 删除（需显式确认）。
 */
public class WatchRule {
    private String id;
    private String name;
    private String sourceDir;
    private String outputDir;
    private String outputMode = "double";
    private String filenamePrefix;
    private String filenameSuffix;
    private int sortRule = 3;
    private int folderCreateRule = 4;
    private int pdfNameSource = 1;
    private List<String> extensions = new ArrayList<>();
    private boolean includeSubdirs = true;
    private boolean enabled = true;
    private int scanIntervalSec = 30;
    private int stableScans = 2;
    private int maxRetries = 3;
    private String disposition = "KEEP";
    private String processedDir;
    private long createdAt;
    private long updatedAt;
    private long lastScanAt;
    private String lastError;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getSourceDir() { return sourceDir; }
    public void setSourceDir(String sourceDir) { this.sourceDir = sourceDir; }
    public String getOutputDir() { return outputDir; }
    public void setOutputDir(String outputDir) { this.outputDir = outputDir; }
    public String getOutputMode() { return outputMode; }
    public void setOutputMode(String outputMode) { this.outputMode = outputMode; }
    public String getFilenamePrefix() { return filenamePrefix; }
    public void setFilenamePrefix(String filenamePrefix) { this.filenamePrefix = filenamePrefix; }
    public String getFilenameSuffix() { return filenameSuffix; }
    public void setFilenameSuffix(String filenameSuffix) { this.filenameSuffix = filenameSuffix; }
    public int getSortRule() { return sortRule; }
    public void setSortRule(int sortRule) { this.sortRule = sortRule; }
    public int getFolderCreateRule() { return folderCreateRule; }
    public void setFolderCreateRule(int folderCreateRule) { this.folderCreateRule = folderCreateRule; }
    public int getPdfNameSource() { return pdfNameSource; }
    public void setPdfNameSource(int pdfNameSource) { this.pdfNameSource = pdfNameSource; }
    public List<String> getExtensions() { return extensions; }
    public void setExtensions(List<String> extensions) { this.extensions = extensions; }
    public boolean isIncludeSubdirs() { return includeSubdirs; }
    public void setIncludeSubdirs(boolean includeSubdirs) { this.includeSubdirs = includeSubdirs; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getScanIntervalSec() { return scanIntervalSec; }
    public void setScanIntervalSec(int scanIntervalSec) { this.scanIntervalSec = scanIntervalSec; }
    public int getStableScans() { return stableScans; }
    public void setStableScans(int stableScans) { this.stableScans = stableScans; }
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    public String getDisposition() { return disposition; }
    public void setDisposition(String disposition) { this.disposition = disposition; }
    public String getProcessedDir() { return processedDir; }
    public void setProcessedDir(String processedDir) { this.processedDir = processedDir; }
    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }
    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }
    public long getLastScanAt() { return lastScanAt; }
    public void setLastScanAt(long lastScanAt) { this.lastScanAt = lastScanAt; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }

    /** 已处理/处理中文件记录（去重与重试依据），key=ruleId|规范路径 */
    public static class ProcessedEntry {
        private String ruleId;
        private String path;
        private long size;
        private long mtime;
        private String hash;
        /** SUBMITTED / DONE / FAILED / FAILED_FINAL / DONE_DISPOSITION_FAILED */
        private String status;
        private int attempts;
        /** 处置时源文件已被替换的连续次数，防反复替换死循环 */
        private int dispositionAttempts;
        private long nextRetryAt;
        private String taskId;
        private String outputPath;
        private String error;
        private long updatedAt;

        public String getRuleId() { return ruleId; }
        public void setRuleId(String ruleId) { this.ruleId = ruleId; }
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public long getSize() { return size; }
        public void setSize(long size) { this.size = size; }
        public long getMtime() { return mtime; }
        public void setMtime(long mtime) { this.mtime = mtime; }
        public String getHash() { return hash; }
        public void setHash(String hash) { this.hash = hash; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public int getAttempts() { return attempts; }
        public void setAttempts(int attempts) { this.attempts = attempts; }
        public int getDispositionAttempts() { return dispositionAttempts; }
        public void setDispositionAttempts(int dispositionAttempts) { this.dispositionAttempts = dispositionAttempts; }
        public long getNextRetryAt() { return nextRetryAt; }
        public void setNextRetryAt(long nextRetryAt) { this.nextRetryAt = nextRetryAt; }
        public String getTaskId() { return taskId; }
        public void setTaskId(String taskId) { this.taskId = taskId; }
        public String getOutputPath() { return outputPath; }
        public void setOutputPath(String outputPath) { this.outputPath = outputPath; }
        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
        public long getUpdatedAt() { return updatedAt; }
        public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }
    }

    /** 最近处理记录（状态页展示，保留最近若干条） */
    public static class HistoryItem {
        private String ruleId;
        private String ruleName;
        private String path;
        private String status;
        private String message;
        private long at;

        public String getRuleId() { return ruleId; }
        public void setRuleId(String ruleId) { this.ruleId = ruleId; }
        public String getRuleName() { return ruleName; }
        public void setRuleName(String ruleName) { this.ruleName = ruleName; }
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public long getAt() { return at; }
        public void setAt(long at) { this.at = at; }
    }
}
