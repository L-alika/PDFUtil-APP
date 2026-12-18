package com.pdfutil.pdf.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.pdfutil.common.config.PdfUtilConfig;
import com.pdfutil.common.utils.FileNameValidator;
import com.pdfutil.common.utils.StringUtils;
import com.pdfutil.pdf.domain.BatchTask;
import com.pdfutil.pdf.domain.PdfConvertRecord;
import com.pdfutil.pdf.utils.PdfOutputPathBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 批量任务中心引擎：任务持久化、断点续跑、暂停/继续/取消/失败重试。
 *
 * 存储：数据目录下 tasks.json（与 records.json 同目录、同为原子写）。
 * 执行：单线程队列逐个文件转换，复用 PdfConvertSimpleService.convertToDirectory，
 *       与现有目录批量转换共用输出路径规则；每个文件同时写一条 PdfConvertRecord，
 *       保持现有记录/日志页面可见。
 * 续跑语义：启动时 RUNNING/QUEUED 任务置 PAUSED，其中 RUNNING 文件重置 PENDING；
 *       继续执行只处理 PENDING 文件，已 SUCCESS 跳过，FAILED 需显式重试。
 * 暂停/取消在文件边界生效：正在转换的文件不中断，完成后停下。
 * 合并模式（merge/merge_ofd）暂不纳入任务中心，仍走 /api/pdf/convert-directory。
 */
@Service
public class BatchTaskService {

    private static final Logger log = LoggerFactory.getLogger(BatchTaskService.class);

    private static final String TASKS_FILE = "tasks.json";
    private static final int MAX_ERROR_LENGTH = 490;
    private static final List<String> SUPPORTED_EXTS = Arrays.asList(
            ".pdf", ".jpg", ".jpeg", ".tif", ".tiff", ".png", ".bmp",
            ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".ofd");
    private static final List<String> SUPPORTED_MODES = Arrays.asList(
            "double", "single", "split", "double_ofd", "single_ofd");

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    @Autowired
    private PdfConvertSimpleService pdfConvertSimpleService;

    @Autowired
    private IPdfConvertRecordService pdfConvertRecordService;

    private Path tasksFilePath;
    private final Object lock = new Object();
    private final Map<String, BatchTask> tasks = new ConcurrentHashMap<>();
    /** 正在执行循环的任务 id，避免同一任务被重复提交 */
    private final Map<String, Boolean> runningLoops = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BatchTask-Worker");
        t.setDaemon(true);
        return t;
    });

    @PostConstruct
    public void init() {
        try {
            Path dataPath = Paths.get(dataDir);
            Files.createDirectories(dataPath);
            tasksFilePath = dataPath.resolve(TASKS_FILE);
            if (Files.exists(tasksFilePath)) {
                String content = new String(Files.readAllBytes(tasksFilePath), StandardCharsets.UTF_8);
                if (StringUtils.isNotEmpty(content) && !content.trim().isEmpty()) {
                    JSONArray array = JSON.parseArray(content);
                    for (int i = 0; i < array.size(); i++) {
                        BatchTask task = array.getJSONObject(i).toJavaObject(BatchTask.class);
                        if (task.getFiles() == null) {
                            task.setFiles(new ArrayList<>());
                        }
                        recoverInterrupted(task);
                        tasks.put(task.getId(), task);
                    }
                }
            }
            persist();
            log.info("批量任务中心初始化完成，任务数: {}", tasks.size());
        } catch (Exception e) {
            log.error("初始化批量任务中心失败", e);
            throw new RuntimeException("初始化批量任务中心失败", e);
        }
    }

    /** 重启恢复：未完成任务暂停待续，处理中文件重置待处理（可能已产出半成品，续跑会覆盖） */
    private void recoverInterrupted(BatchTask task) {
        if ("RUNNING".equals(task.getStatus()) || "QUEUED".equals(task.getStatus())) {
            task.setStatus("PAUSED");
            for (BatchTask.FileItem item : task.getFiles()) {
                if ("RUNNING".equals(item.getStatus())) {
                    item.setStatus("PENDING");
                    item.setError(null);
                }
            }
            task.setUpdatedAt(System.currentTimeMillis());
            log.info("恢复未完成批量任务为待续状态: id={}, name={}", task.getId(), task.getName());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ============ 任务操作 ============

    public BatchTask createTask(String inputDir, String outputDir, String outputMode,
                                String filenamePrefix, String filenameSuffix, int sortRule,
                                int folderCreateRule, int pdfNameSource, String splitType,
                                Integer splitStartPage, Integer splitEndPage) {
        if (StringUtils.isEmpty(inputDir)) {
            throw new IllegalArgumentException("输入目录不能为空");
        }
        File inputDirectory = new File(inputDir);
        if (!inputDirectory.exists() || !inputDirectory.isDirectory()) {
            throw new IllegalArgumentException("输入目录不存在或不是目录: " + inputDir);
        }
        if (!inputDirectory.canRead()) {
            throw new IllegalArgumentException("无法读取输入目录，请检查权限: " + inputDir);
        }
        String mode = StringUtils.isEmpty(outputMode) ? "double" : outputMode.trim().toLowerCase();
        if ("merge".equals(mode) || "merge_ofd".equals(mode)) {
            throw new IllegalArgumentException("合并模式暂不支持任务中心，请使用原目录转换入口");
        }
        if (!SUPPORTED_MODES.contains(mode)) {
            throw new IllegalArgumentException("不支持的输出模式: " + outputMode);
        }
        if (sortRule < 1 || sortRule > 4) {
            throw new IllegalArgumentException("排序规则非法: " + sortRule);
        }
        if (folderCreateRule < 0 || folderCreateRule > 7) {
            throw new IllegalArgumentException("文件夹创建规则非法: " + folderCreateRule);
        }
        if ("split".equals(mode) && "range".equals(splitType)) {
            if (splitStartPage == null || splitEndPage == null
                    || splitStartPage < 1 || splitEndPage < splitStartPage) {
                throw new IllegalArgumentException("拆分页码范围非法");
            }
        }

        String finalOutputDir = StringUtils.isNotEmpty(outputDir) ? outputDir : defaultOutputDir();
        File outDir = new File(finalOutputDir);
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IllegalArgumentException("输出目录创建失败: " + finalOutputDir);
        }
        if (!outDir.isDirectory() || !outDir.canWrite()) {
            throw new IllegalArgumentException("输出目录不可写: " + finalOutputDir);
        }

        List<File> fileList = new ArrayList<>();
        File excluded = isChildPath(outDir, inputDirectory) ? outDir : null;
        scanDirectoryRecursive(inputDirectory, fileList, excluded);
        if (fileList.isEmpty()) {
            throw new IllegalArgumentException("目录中没有支持的文件");
        }
        sortFiles(fileList, sortRule);

        BatchTask task = new BatchTask();
        task.setId(UUID.randomUUID().toString());
        task.setName(inputDirectory.getName() + "（" + fileList.size() + " 个文件）");
        task.setStatus("QUEUED");
        long now = System.currentTimeMillis();
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setInputDir(inputDir);
        task.setOutputDir(finalOutputDir);
        task.setOutputMode(mode);
        task.setFilenamePrefix(filenamePrefix);
        task.setFilenameSuffix(filenameSuffix);
        task.setSortRule(sortRule);
        task.setFolderCreateRule(folderCreateRule);
        task.setPdfNameSource(pdfNameSource);
        task.setSplitType(splitType);
        task.setSplitStartPage(splitStartPage);
        task.setSplitEndPage(splitEndPage);
        for (File file : fileList) {
            BatchTask.FileItem item = new BatchTask.FileItem();
            item.setPath(file.getAbsolutePath());
            item.setName(file.getName());
            item.setStatus("PENDING");
            task.getFiles().add(item);
        }
        synchronized (lock) {
            tasks.put(task.getId(), task);
            persist();
        }
        submit(task.getId());
        log.info("创建批量任务: id={}, 文件数={}", task.getId(), fileList.size());
        return task;
    }

    public List<BatchTask> listTasks() {
        List<BatchTask> list = new ArrayList<>(tasks.values());
        list.sort(Comparator.comparingLong(BatchTask::getCreatedAt).reversed());
        return list;
    }

    public BatchTask getTask(String id) {
        BatchTask task = tasks.get(id);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在: " + id);
        }
        return task;
    }

    public BatchTask pauseTask(String id) {
        BatchTask task = getTask(id);
        synchronized (lock) {
            if (!"RUNNING".equals(task.getStatus()) && !"QUEUED".equals(task.getStatus())) {
                throw new IllegalArgumentException("当前状态不可暂停: " + task.getStatus());
            }
            task.setStatus("PAUSED");
            touch(task);
            persist();
        }
        return task;
    }

    public BatchTask resumeTask(String id) {
        BatchTask task = getTask(id);
        synchronized (lock) {
            if (!"PAUSED".equals(task.getStatus()) && !"CANCELLED".equals(task.getStatus())) {
                throw new IllegalArgumentException("当前状态不可继续: " + task.getStatus());
            }
            if (countByStatus(task, "PENDING") == 0) {
                throw new IllegalArgumentException("没有待处理文件，如需重跑失败文件请使用失败重试");
            }
            task.setStatus("QUEUED");
            touch(task);
            persist();
        }
        submit(id);
        return task;
    }

    public BatchTask cancelTask(String id) {
        BatchTask task = getTask(id);
        synchronized (lock) {
            if ("COMPLETED".equals(task.getStatus())
                    || "COMPLETED_WITH_FAILURES".equals(task.getStatus())
                    || "CANCELLED".equals(task.getStatus())) {
                throw new IllegalArgumentException("当前状态不可取消: " + task.getStatus());
            }
            task.setStatus("CANCELLED");
            touch(task);
            persist();
        }
        return task;
    }

    public BatchTask retryFailed(String id) {
        BatchTask task = getTask(id);
        synchronized (lock) {
            if ("RUNNING".equals(task.getStatus()) || "QUEUED".equals(task.getStatus())) {
                throw new IllegalArgumentException("任务正在执行，请先暂停或等待完成");
            }
            int reset = 0;
            for (BatchTask.FileItem item : task.getFiles()) {
                if ("FAILED".equals(item.getStatus())) {
                    item.setStatus("PENDING");
                    item.setError(null);
                    reset++;
                }
            }
            if (reset == 0) {
                throw new IllegalArgumentException("没有失败文件可重试");
            }
            task.setStatus("QUEUED");
            touch(task);
            persist();
        }
        submit(id);
        return task;
    }

    public void deleteTask(String id) {
        BatchTask task = getTask(id);
        synchronized (lock) {
            if ("RUNNING".equals(task.getStatus()) || "QUEUED".equals(task.getStatus())) {
                throw new IllegalArgumentException("任务正在执行，请先取消再删除");
            }
            tasks.remove(id);
            persist();
        }
    }

    // ============ 执行引擎 ============

    private void submit(String taskId) {
        if (runningLoops.putIfAbsent(taskId, Boolean.TRUE) != null) {
            return;
        }
        executor.submit(() -> {
            try {
                runTask(taskId);
            } finally {
                runningLoops.remove(taskId);
                // 暂停后立刻继续的竞态：旧循环退出时若任务已被重新置 QUEUED，补提交一次
                BatchTask t = tasks.get(taskId);
                if (t != null && "QUEUED".equals(t.getStatus())) {
                    submit(taskId);
                }
            }
        });
    }

    private void runTask(String taskId) {
        BatchTask task = tasks.get(taskId);
        if (task == null) {
            return;
        }
        synchronized (lock) {
            if ("PAUSED".equals(task.getStatus()) || "CANCELLED".equals(task.getStatus())) {
                return;
            }
            task.setStatus("RUNNING");
            touch(task);
            persist();
        }
        while (true) {
            BatchTask.FileItem next = null;
            synchronized (lock) {
                if ("PAUSED".equals(task.getStatus()) || "CANCELLED".equals(task.getStatus())) {
                    log.info("批量任务在文件边界停下: id={}, status={}", taskId, task.getStatus());
                    return;
                }
                for (BatchTask.FileItem item : task.getFiles()) {
                    if ("PENDING".equals(item.getStatus())) {
                        next = item;
                        break;
                    }
                }
                if (next == null) {
                    finishTask(task);
                    persist();
                    return;
                }
                next.setStatus("RUNNING");
                next.setAttempts(next.getAttempts() + 1);
                next.setStartedAt(System.currentTimeMillis());
                next.setError(null);
                touch(task);
                persist();
            }
            convertOne(task, next);
        }
    }

    private void finishTask(BatchTask task) {
        int failed = countByStatus(task, "FAILED");
        task.setStatus(failed > 0 ? "COMPLETED_WITH_FAILURES" : "COMPLETED");
        touch(task);
        log.info("批量任务完成: id={}, status={}, 成功={}, 失败={}",
                task.getId(), task.getStatus(), countByStatus(task, "SUCCESS"), failed);
    }

    private void convertOne(BatchTask task, BatchTask.FileItem item) {
        File file = new File(item.getPath());
        PdfConvertRecord record = null;
        long start = System.currentTimeMillis();
        try {
            if (!file.exists() || !file.isFile()) {
                throw new IllegalArgumentException("源文件不存在: " + item.getPath());
            }
            String extension = getFileExtension(file.getName()).toLowerCase();
            int folderCreateRule = task.getFolderCreateRule();

            String preservePath = "";
            if (folderCreateRule >= 3 && folderCreateRule <= 7) {
                preservePath = PdfOutputPathBuilder.buildPreservePath(task.getInputDir(), file.getAbsolutePath());
            }
            String actualOutputDir;
            if (folderCreateRule == 1 || folderCreateRule == 2) {
                actualOutputDir = task.getOutputDir();
            } else {
                actualOutputDir = PdfOutputPathBuilder.buildOutputDir(
                        task.getOutputDir(), file.getAbsolutePath(), folderCreateRule, preservePath);
            }
            String pdfBaseName;
            if ((folderCreateRule == 3 || folderCreateRule == 4
                    || folderCreateRule == 6 || folderCreateRule == 7)
                    && StringUtils.isNotEmpty(task.getInputDir())) {
                pdfBaseName = PdfOutputPathBuilder.buildPdfNameFromPath(task.getInputDir(), file.getAbsolutePath());
            } else if (folderCreateRule == 5) {
                pdfBaseName = getFileNameWithoutExtension(file.getName());
            } else {
                pdfBaseName = PdfOutputPathBuilder.getPdfBaseName(
                        actualOutputDir, file.getAbsolutePath(), task.getPdfNameSource());
            }
            File actualOutputDirFile = new File(actualOutputDir);
            if (!actualOutputDirFile.exists() && !actualOutputDirFile.mkdirs()) {
                throw new IOException("输出目录创建失败: " + actualOutputDir);
            }
            if (!actualOutputDirFile.canWrite()) {
                throw new IOException("输出目录不可写: " + actualOutputDir);
            }

            StringBuilder targetName = new StringBuilder();
            if (StringUtils.isNotEmpty(task.getFilenamePrefix())) {
                targetName.append(FileNameValidator.sanitizeFileName(task.getFilenamePrefix()));
            }
            targetName.append(FileNameValidator.sanitizeFileName(pdfBaseName));
            if (StringUtils.isNotEmpty(task.getFilenameSuffix())) {
                targetName.append(FileNameValidator.sanitizeFileName(task.getFilenameSuffix()));
            }
            String targetExt = ".pdf";
            if ("ofd".equals(extension) || task.getOutputMode().contains("ofd")) {
                targetExt = ".ofd";
            }
            targetName.append(targetExt);
            String targetFileName = targetName.toString();

            record = new PdfConvertRecord();
            record.setSourceFileName(file.getName());
            record.setSourceFilePath(file.getAbsolutePath());
            record.setTargetFileName(targetFileName);
            record.setTargetFilePath(actualOutputDir + File.separator + targetFileName);
            record.setConvertType(getConvertType(extension, targetExt));
            record.setStatus("1");
            record.setProgress(0);
            record.setCreateBy("desktop");
            pdfConvertRecordService.insertPdfConvertRecord(record);

            // 与现有目录转换一致：规则3/4/6/7 传目标文件名，其余由转换服务决定
            String passTargetName = (folderCreateRule == 3 || folderCreateRule == 4
                    || folderCreateRule == 6 || folderCreateRule == 7) ? targetFileName : null;
            pdfConvertSimpleService.convertToDirectory(
                    file.getAbsolutePath(), actualOutputDir, file.getName(), task.getOutputMode(),
                    task.getFilenamePrefix(), task.getFilenameSuffix(), folderCreateRule,
                    task.getPdfNameSource(), passTargetName, task.getSplitType(),
                    task.getSplitStartPage(), task.getSplitEndPage());

            long duration = System.currentTimeMillis() - start;
            record.setStatus("2");
            record.setProgress(100);
            record.setDuration((int) duration);
            pdfConvertRecordService.updatePdfConvertRecord(record);

            synchronized (lock) {
                item.setStatus("SUCCESS");
                item.setOutputPath(record.getTargetFilePath());
                item.setRecordId(record.getId());
                item.setFinishedAt(System.currentTimeMillis());
                item.setDurationMs(duration);
                touch(task);
                persist();
            }
        } catch (Exception e) {
            log.error("批量任务文件转换失败: taskId={}, file={}", task.getId(), item.getPath(), e);
            String error = e.getMessage() != null ? e.getMessage() : e.toString();
            if (error.length() > MAX_ERROR_LENGTH) {
                error = error.substring(0, MAX_ERROR_LENGTH) + "...";
            }
            try {
                if (record != null && record.getId() != null) {
                    record.setStatus("3");
                    record.setFailReason(error);
                    pdfConvertRecordService.updatePdfConvertRecord(record);
                }
            } catch (Exception ex) {
                log.error("记录失败信息失败", ex);
            }
            synchronized (lock) {
                item.setStatus("FAILED");
                item.setError(error);
                if (record != null) {
                    item.setRecordId(record.getId());
                }
                item.setFinishedAt(System.currentTimeMillis());
                item.setDurationMs(System.currentTimeMillis() - start);
                touch(task);
                persist();
            }
        }
    }

    // ============ 视图与工具 ============

    public Map<String, Object> toView(BatchTask task, boolean withFiles) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", task.getId());
        view.put("name", task.getName());
        view.put("status", task.getStatus());
        view.put("createdAt", task.getCreatedAt());
        view.put("updatedAt", task.getUpdatedAt());
        view.put("inputDir", task.getInputDir());
        view.put("outputDir", task.getOutputDir());
        view.put("outputMode", task.getOutputMode());
        int total = task.getFiles().size();
        int success = countByStatus(task, "SUCCESS");
        int failed = countByStatus(task, "FAILED");
        int running = countByStatus(task, "RUNNING");
        int pending = countByStatus(task, "PENDING");
        view.put("total", total);
        view.put("success", success);
        view.put("failed", failed);
        view.put("running", running);
        view.put("pending", pending);
        view.put("progress", total == 0 ? 100 : (success + failed) * 100 / total);
        if (withFiles) {
            view.put("files", task.getFiles());
        }
        return view;
    }

    private int countByStatus(BatchTask task, String status) {
        int count = 0;
        for (BatchTask.FileItem item : task.getFiles()) {
            if (status.equals(item.getStatus())) {
                count++;
            }
        }
        return count;
    }

    private void touch(BatchTask task) {
        task.setUpdatedAt(System.currentTimeMillis());
    }

    /** 原子写：临时文件 + 替换，与 JsonRecordStorage 一致。调用方须持有 lock（init 除外） */
    private void persist() {
        try {
            List<BatchTask> list = new ArrayList<>(tasks.values());
            list.sort(Comparator.comparingLong(BatchTask::getCreatedAt));
            byte[] bytes = JSON.toJSONString(list, true).getBytes(StandardCharsets.UTF_8);
            Path tmp = tasksFilePath.resolveSibling(TASKS_FILE + ".tmp." + System.currentTimeMillis());
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, tasksFilePath,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicFail) {
                Files.move(tmp, tasksFilePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.error("持久化批量任务失败", e);
        }
    }

    private String defaultOutputDir() {
        String outputDir = PdfUtilConfig.getPdfOutputDir();
        if (StringUtils.isEmpty(outputDir)) {
            outputDir = System.getProperty("user.home") + "/.pdfutil/output";
        }
        return outputDir;
    }

    private void scanDirectoryRecursive(File directory, List<File> fileList, File excludedDirectory) {
        if (directory == null || !directory.isDirectory()) {
            return;
        }
        if (excludedDirectory != null && isSameOrChildPath(directory, excludedDirectory)) {
            return;
        }
        File[] items = directory.listFiles();
        if (items == null) {
            return;
        }
        Arrays.sort(items, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File item : items) {
            if (item.isDirectory()) {
                scanDirectoryRecursive(item, fileList, excludedDirectory);
            } else if (SUPPORTED_EXTS.contains("." + getFileExtension(item.getName()).toLowerCase())) {
                fileList.add(item);
            }
        }
    }

    private void sortFiles(List<File> files, int sortRule) {
        switch (sortRule) {
            case 1:
                files.sort(Comparator.comparingLong(File::lastModified)
                        .thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
                break;
            case 2:
                files.sort((a, b) -> {
                    int c = Long.compare(b.lastModified(), a.lastModified());
                    return c != 0 ? c : String.CASE_INSENSITIVE_ORDER.compare(a.getName(), b.getName());
                });
                break;
            case 4:
                files.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(b.getName(), a.getName()));
                break;
            case 3:
            default:
                files.sort(Comparator.comparing(File::getAbsolutePath, String.CASE_INSENSITIVE_ORDER));
                break;
        }
    }

    private boolean isSameOrChildPath(File path, File parent) {
        try {
            String child = path.getCanonicalPath();
            String p = parent.getCanonicalPath();
            return child.equals(p) || child.startsWith(p + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private boolean isChildPath(File path, File parent) {
        try {
            String child = path.getCanonicalPath();
            String p = parent.getCanonicalPath();
            return !child.equals(p) && child.startsWith(p + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private String getFileExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot < 0 || dot == fileName.length() - 1 ? "" : fileName.substring(dot + 1);
    }

    private String getFileNameWithoutExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }

    private String getConvertType(String extension, String targetExt) {
        String type;
        switch (extension) {
            case "ofd": type = "OFD-DOUBLE"; break;
            case "pdf": type = "PDF-OCR"; break;
            case "jpg": type = "JPG-PDF"; break;
            case "jpeg": type = "JPEG-PDF"; break;
            case "tif":
            case "tiff": type = "TIF-PDF"; break;
            case "png": type = "PNG-PDF"; break;
            case "bmp": type = "BMP-PDF"; break;
            case "doc": type = "DOC-PDF"; break;
            case "docx": type = "DOCX-PDF"; break;
            case "xls": type = "XLS-PDF"; break;
            case "xlsx": type = "XLSX-PDF"; break;
            case "ppt": type = "PPT-PDF"; break;
            case "pptx": type = "PPTX-PDF"; break;
            default: type = "UNKNOWN"; break;
        }
        if (".ofd".equals(targetExt)) {
            if ("PDF-OCR".equals(type) || "UNKNOWN".equals(type)) {
                type = "OFD-DOUBLE";
            } else if (type.endsWith("-PDF")) {
                type = type.substring(0, type.length() - 4) + "-OFD";
            }
        }
        return type;
    }
}
