package com.pdfutil.pdf.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * 批量转换任务（任务中心）。
 *
 * 持久化到数据目录 tasks.json，应用重启后可读回并断点续跑。
 * 任务状态：QUEUED / RUNNING / PAUSED / COMPLETED / COMPLETED_WITH_FAILURES / CANCELLED
 * 文件状态：PENDING / RUNNING / SUCCESS / FAILED
 */
public class BatchTask {

    private String id;
    private String name;
    private String status;
    private long createdAt;
    private long updatedAt;

    // 转换参数（与 /api/pdf/convert-directory 入参一致）
    private String inputDir;
    private String outputDir;
    private String outputMode;
    private String filenamePrefix;
    private String filenameSuffix;
    private int sortRule;
    private int folderCreateRule;
    private int pdfNameSource;
    private String splitType;
    private Integer splitStartPage;
    private Integer splitEndPage;

    private List<FileItem> files = new ArrayList<>();

    public static class FileItem {
        private String path;
        private String name;
        private String status;
        private String error;
        private String outputPath;
        private Long recordId;
        private int attempts;
        private long startedAt;
        private long finishedAt;
        private long durationMs;

        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
        public String getOutputPath() { return outputPath; }
        public void setOutputPath(String outputPath) { this.outputPath = outputPath; }
        public Long getRecordId() { return recordId; }
        public void setRecordId(Long recordId) { this.recordId = recordId; }
        public int getAttempts() { return attempts; }
        public void setAttempts(int attempts) { this.attempts = attempts; }
        public long getStartedAt() { return startedAt; }
        public void setStartedAt(long startedAt) { this.startedAt = startedAt; }
        public long getFinishedAt() { return finishedAt; }
        public void setFinishedAt(long finishedAt) { this.finishedAt = finishedAt; }
        public long getDurationMs() { return durationMs; }
        public void setDurationMs(long durationMs) { this.durationMs = durationMs; }
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }
    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }
    public String getInputDir() { return inputDir; }
    public void setInputDir(String inputDir) { this.inputDir = inputDir; }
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
    public String getSplitType() { return splitType; }
    public void setSplitType(String splitType) { this.splitType = splitType; }
    public Integer getSplitStartPage() { return splitStartPage; }
    public void setSplitStartPage(Integer splitStartPage) { this.splitStartPage = splitStartPage; }
    public Integer getSplitEndPage() { return splitEndPage; }
    public void setSplitEndPage(Integer splitEndPage) { this.splitEndPage = splitEndPage; }
    public List<FileItem> getFiles() { return files; }
    public void setFiles(List<FileItem> files) { this.files = files; }
}
