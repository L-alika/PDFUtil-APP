package com.pdfutil.pdf.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.pdfutil.common.config.PdfUtilConfig;
import com.pdfutil.common.utils.StringUtils;
import com.pdfutil.pdf.domain.BatchTask;
import com.pdfutil.pdf.domain.WatchRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 文件夹监控自动转换归档。
 *
 * 引擎取舍：定时扫描为主，不用 WatchService——Windows 网络盘/共享目录上
 * WatchService 事件不可靠且易溢出丢失，扫描对本地盘与网络盘行为一致；
 * 代价是发现延迟约一个扫描间隔（默认 30 秒，可配 5–3600）。
 *
 * 稳定检测：文件大小+修改时间连续 stableScans 次扫描不变才提交，
 * 防拷贝/扫描仪写入中途被转换。零字节、临时文件（.tmp/.part/锁文件等）、
 * 符号链接跳过。
 * 去重：ruleId+规范路径为键，记录大小/修改时间/哈希（≤200MB 计算 SHA-256）；
 * 同路径文件内容变化（大小/时间/哈希任一不同）视为新版本重新处理，
 * 未变化且已完成/已提交不重复。记录持久化 watch.json，重启不重复。
 * 处理走批量任务中心显式文件清单建任务（可暂停/追踪）；每条规则同时
 * 只跑一个监控任务，新文件等当前任务结束后再提交，避免重复与处置竞态。
 * 失败按退避重试（1/5/15/60 分钟），超过 maxRetries 进失败清单，
 * 可手动重置重试。源文件处置默认保留；移动/删除只在转换成功后执行，
 * 删除需规则创建/更新时显式 confirmDelete。
 * 规则目录不存在/不可读时记 lastError 不崩溃，目录恢复后自动继续。
 * OCR 模型/DPI 为全局配置，任务中心不支持按任务覆盖，规则不单独设。
 */
@Service
public class FolderWatchService {

    private static final Logger log = LoggerFactory.getLogger(FolderWatchService.class);
    private static final String WATCH_FILE = "watch.json";
    private static final int MAX_HISTORY = 500;
    private static final int MAX_FILES_PER_TASK = 500;
    /** 每轮最多哈希核对的未变处置失败文件数，超出部分轮转到后续扫描 */
    private static final int MAX_DISPOSITION_CHECKS_PER_SCAN = 500;
    private static final long HASH_MAX_BYTES = 200L * 1024 * 1024;
    private static final long[] RETRY_BACKOFF_MS = {60_000L, 300_000L, 900_000L, 3_600_000L};
    private static final List<String> SUPPORTED_EXTS = Arrays.asList(
            "pdf", "jpg", "jpeg", "tif", "tiff", "png", "bmp",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "ofd");
    private static final List<String> TEMP_EXTS = Arrays.asList(
            "tmp", "part", "crdownload", "download", "partial", "swp", "lock");
    private static final List<String> SUPPORTED_MODES = Arrays.asList(
            "double", "single", "split", "double_ofd", "single_ofd");

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    @Autowired
    private BatchTaskService batchTaskService;

    @Autowired(required = false)
    private com.pdfutil.pdf.classify.ClassifyService classifyService;

    private Path watchFilePath;
    private final Object lock = new Object();
    private final Map<String, WatchRule> rules = new LinkedHashMap<>();
    private final Map<String, WatchRule.ProcessedEntry> processed = new LinkedHashMap<>();
    private final List<WatchRule.HistoryItem> history = new ArrayList<>();
    /** 稳定检测中间态：key -> [size, mtime, 连续不变次数]，仅内存，重启重新计数更安全 */
    private final Map<String, long[]> stability = new ConcurrentHashMap<>();
    private final Map<String, Boolean> scanning = new ConcurrentHashMap<>();
    /** 处置失败文件轮转核对游标：ruleId -> 下一轮跳过的前 N 个（遍历顺序稳定） */
    private final Map<String, Integer> dispositionCheckOffset = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;
    /** 监控完成后的自动分类串行执行：一轮回收最多 500 个文件，逐个起平台线程会爆线程；
     *  单线程池 + 整批提交，队列里只是文件名对。 */
    private final ExecutorService classifyExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "watch-auto-classify");
        t.setDaemon(true);
        return t;
    });

    @PostConstruct
    public void init() {
        try {
            Path dataPath = Paths.get(dataDir);
            Files.createDirectories(dataPath);
            watchFilePath = dataPath.resolve(WATCH_FILE);
            load();
        } catch (Exception e) {
            // 监控初始化失败不应拖垮整个应用：记日志，规则为空可重新创建
            log.error("初始化文件夹监控失败，监控功能暂不可用", e);
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "FolderWatch-Scanner");
            t.setDaemon(true);
            return t;
        });
        // 5 秒一跳，规则各自按 scanIntervalSec 到期扫描；同时回收任务结果做处置/重试
        scheduler.scheduleWithFixedDelay(this::tickSafely, 5, 5, TimeUnit.SECONDS);
        log.info("文件夹监控初始化完成，规则数: {}", rules.size());
    }

    @PreDestroy
    public void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        classifyExecutor.shutdownNow();
        synchronized (lock) {
            persist();
        }
    }

    private void load() throws IOException {
        if (!Files.exists(watchFilePath)) {
            return;
        }
        String content = new String(Files.readAllBytes(watchFilePath), StandardCharsets.UTF_8);
        if (StringUtils.isEmpty(content) || content.trim().isEmpty()) {
            return;
        }
        JSONObject root = JSON.parseObject(content);
        JSONArray ruleArr = root.getJSONArray("rules");
        if (ruleArr != null) {
            for (int i = 0; i < ruleArr.size(); i++) {
                WatchRule rule = ruleArr.getJSONObject(i).toJavaObject(WatchRule.class);
                if (rule.getId() != null) {
                    rules.put(rule.getId(), rule);
                }
            }
        }
        JSONArray procArr = root.getJSONArray("processed");
        if (procArr != null) {
            for (int i = 0; i < procArr.size(); i++) {
                WatchRule.ProcessedEntry e = procArr.getJSONObject(i)
                        .toJavaObject(WatchRule.ProcessedEntry.class);
                if (e.getRuleId() != null && e.getPath() != null) {
                    processed.put(key(e.getRuleId(), e.getPath()), e);
                }
            }
        }
        JSONArray histArr = root.getJSONArray("history");
        if (histArr != null) {
            for (int i = 0; i < histArr.size(); i++) {
                history.add(histArr.getJSONObject(i).toJavaObject(WatchRule.HistoryItem.class));
            }
        }
    }

    /** 调用方须持有 lock（init/shutdown 除外） */
    private void persist() {
        if (watchFilePath == null) {
            return;
        }
        try {
            JSONObject root = new JSONObject(true);
            root.put("rules", new ArrayList<>(rules.values()));
            root.put("processed", new ArrayList<>(processed.values()));
            root.put("history", history);
            byte[] bytes = JSON.toJSONString(root, true).getBytes(StandardCharsets.UTF_8);
            Path tmp = watchFilePath.resolveSibling(WATCH_FILE + ".tmp." + System.currentTimeMillis());
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, watchFilePath,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicFail) {
                Files.move(tmp, watchFilePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.error("持久化文件夹监控状态失败", e);
        }
    }

    // ============ 规则 CRUD ============

    public List<Map<String, Object>> listRules() {
        synchronized (lock) {
            List<Map<String, Object>> views = new ArrayList<>();
            for (WatchRule rule : rules.values()) {
                views.add(toView(rule));
            }
            return views;
        }
    }

    public Map<String, Object> createRule(WatchRule input, boolean confirmDelete) {
        synchronized (lock) {
            WatchRule rule = normalize(input, null, confirmDelete);
            rule.setId(UUID.randomUUID().toString());
            long now = System.currentTimeMillis();
            rule.setCreatedAt(now);
            rule.setUpdatedAt(now);
            rules.put(rule.getId(), rule);
            persist();
            return toView(rule);
        }
    }

    public Map<String, Object> updateRule(String id, WatchRule input, boolean confirmDelete) {
        synchronized (lock) {
            WatchRule existing = rules.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("监控规则不存在: " + id);
            }
            WatchRule rule = normalize(input, existing, confirmDelete);
            rule.setId(id);
            rule.setCreatedAt(existing.getCreatedAt());
            rule.setLastScanAt(existing.getLastScanAt());
            rule.setUpdatedAt(System.currentTimeMillis());
            rules.put(id, rule);
            // 源目录变更后旧稳定性计数作废
            stability.keySet().removeIf(k -> k.startsWith(id + "|"));
            persist();
            return toView(rule);
        }
    }

    public void deleteRule(String id) {
        synchronized (lock) {
            if (rules.remove(id) == null) {
                throw new IllegalArgumentException("监控规则不存在: " + id);
            }
            processed.keySet().removeIf(k -> k.startsWith(id + "|"));
            stability.keySet().removeIf(k -> k.startsWith(id + "|"));
            persist();
        }
    }

    public Map<String, Object> setEnabled(String id, boolean enabled) {
        synchronized (lock) {
            WatchRule rule = rules.get(id);
            if (rule == null) {
                throw new IllegalArgumentException("监控规则不存在: " + id);
            }
            rule.setEnabled(enabled);
            rule.setUpdatedAt(System.currentTimeMillis());
            if (enabled) {
                rule.setLastScanAt(0);
            }
            persist();
            return toView(rule);
        }
    }

    /** 手动立即扫描（异步执行，立即返回）；规则禁用时也允许手动扫一次 */
    public Map<String, Object> scanNow(String id) {
        WatchRule rule;
        synchronized (lock) {
            rule = rules.get(id);
            if (rule == null) {
                throw new IllegalArgumentException("监控规则不存在: " + id);
            }
        }
        if (scanning.putIfAbsent(id, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("该规则正在扫描中");
        }
        Thread t = new Thread(() -> {
            try {
                scanRule(rule, true);
            } finally {
                scanning.remove(id);
            }
        }, "FolderWatch-Manual");
        t.setDaemon(true);
        t.start();
        Map<String, Object> view;
        synchronized (lock) {
            view = toView(rule);
        }
        view.put("scanStarted", true);
        return view;
    }

    /** 手动重置失败清单，下次扫描重新提交 */
    public int retryFailed(String id) {
        synchronized (lock) {
            if (!rules.containsKey(id)) {
                throw new IllegalArgumentException("监控规则不存在: " + id);
            }
            int reset = 0;
            for (WatchRule.ProcessedEntry e : processed.values()) {
                if (id.equals(e.getRuleId())
                        && ("FAILED".equals(e.getStatus()) || "FAILED_FINAL".equals(e.getStatus())
                        || "DONE_DISPOSITION_FAILED".equals(e.getStatus()))) {
                    e.setStatus("FAILED");
                    e.setAttempts(0);
                    e.setDispositionAttempts(0);
                    e.setNextRetryAt(0);
                    e.setError(null);
                    e.setUpdatedAt(System.currentTimeMillis());
                    reset++;
                }
            }
            if (reset > 0) {
                persist();
            }
            return reset;
        }
    }

    public List<WatchRule.HistoryItem> listHistory(String ruleId, int limit) {
        synchronized (lock) {
            List<WatchRule.HistoryItem> out = new ArrayList<>();
            for (int i = history.size() - 1; i >= 0 && out.size() < Math.max(1, Math.min(limit, 500)); i--) {
                WatchRule.HistoryItem h = history.get(i);
                if (ruleId == null || ruleId.equals(h.getRuleId())) {
                    out.add(h);
                }
            }
            return out;
        }
    }

    public List<WatchRule.ProcessedEntry> listFailed(String ruleId) {
        synchronized (lock) {
            List<WatchRule.ProcessedEntry> out = new ArrayList<>();
            for (WatchRule.ProcessedEntry e : processed.values()) {
                if ((ruleId == null || ruleId.equals(e.getRuleId()))
                        && ("FAILED".equals(e.getStatus()) || "FAILED_FINAL".equals(e.getStatus())
                        || "DONE_DISPOSITION_FAILED".equals(e.getStatus()))) {
                    out.add(e);
                }
            }
            out.sort(Comparator.comparingLong(WatchRule.ProcessedEntry::getUpdatedAt).reversed());
            return out;
        }
    }

    // ============ 校验与视图 ============

    private WatchRule normalize(WatchRule input, WatchRule existing, boolean confirmDelete) {
        if (input == null) {
            throw new IllegalArgumentException("规则不能为空");
        }
        WatchRule rule = new WatchRule();
        rule.setName(StringUtils.isNotEmpty(input.getName()) ? input.getName().trim() : "未命名监控");
        rule.setSourceDir(requireAbsoluteDir(input.getSourceDir(), "源目录", true));
        rule.setOutputDir(StringUtils.isEmpty(input.getOutputDir()) ? null
                : requireAbsoluteDir(input.getOutputDir(), "输出目录", false));
        String mode = StringUtils.isEmpty(input.getOutputMode())
                ? "double" : input.getOutputMode().trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_MODES.contains(mode)) {
            throw new IllegalArgumentException("不支持的输出模式: " + input.getOutputMode()
                    + "（合并模式不支持监控自动处理）");
        }
        rule.setOutputMode(mode);
        rule.setFilenamePrefix(input.getFilenamePrefix());
        rule.setFilenameSuffix(input.getFilenameSuffix());
        if (input.getSortRule() < 1 || input.getSortRule() > 4) {
            throw new IllegalArgumentException("排序规则非法: " + input.getSortRule());
        }
        rule.setSortRule(input.getSortRule());
        if (input.getFolderCreateRule() < 0 || input.getFolderCreateRule() > 7) {
            throw new IllegalArgumentException("文件夹创建规则非法: " + input.getFolderCreateRule());
        }
        rule.setFolderCreateRule(input.getFolderCreateRule());
        rule.setPdfNameSource(input.getPdfNameSource());
        List<String> exts = new ArrayList<>();
        if (input.getExtensions() != null) {
            for (String ext : input.getExtensions()) {
                if (ext == null) {
                    continue;
                }
                String e = ext.trim().toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
                if (!e.isEmpty() && SUPPORTED_EXTS.contains(e) && !exts.contains(e)) {
                    exts.add(e);
                }
            }
        }
        if (input.getExtensions() != null && !input.getExtensions().isEmpty() && exts.isEmpty()) {
            throw new IllegalArgumentException("文件类型均不支持，支持: " + String.join(",", SUPPORTED_EXTS));
        }
        rule.setExtensions(exts);
        rule.setIncludeSubdirs(input.isIncludeSubdirs());
        rule.setEnabled(input.isEnabled());
        rule.setScanIntervalSec(clamp(input.getScanIntervalSec(), 5, 3600, 30));
        rule.setStableScans(clamp(input.getStableScans(), 1, 10, 2));
        rule.setMaxRetries(clampAllowZero(input.getMaxRetries(), 0, 10, 3));
        String disposition = StringUtils.isEmpty(input.getDisposition())
                ? "KEEP" : input.getDisposition().trim().toUpperCase(Locale.ROOT);
        if (!Arrays.asList("KEEP", "MOVE", "DELETE").contains(disposition)) {
            throw new IllegalArgumentException("源文件处置方式非法: " + input.getDisposition());
        }
        if ("DELETE".equals(disposition) && !confirmDelete
                && (existing == null || !"DELETE".equals(existing.getDisposition()))) {
            throw new IllegalArgumentException(
                    "删除源文件不可恢复，请确认后再开启（confirmDelete=true）");
        }
        rule.setDisposition(disposition);
        if ("MOVE".equals(disposition)) {
            if (StringUtils.isEmpty(input.getProcessedDir())) {
                // 默认源目录下 _processed 子目录，扫描时自动排除
                rule.setProcessedDir(new File(rule.getSourceDir(), "_processed").getPath());
            } else {
                rule.setProcessedDir(requireAbsoluteDir(input.getProcessedDir(), "已处理目录", false));
            }
        } else {
            rule.setProcessedDir(null);
        }
        // 目录关系校验：防转换产出被再次监控形成循环。
        // 输出目录留空时任务中心走全局默认输出，同样要按实际生效目录校验/排除，
        // 否则默认输出在源目录内时产出的 PDF 会被再次监控重复转换。
        String effectiveOutput = effectiveOutputDir(rule);
        if (samePath(rule.getSourceDir(), effectiveOutput)) {
            throw new IllegalArgumentException("输出目录不能与源目录相同，转换产出会被重复监控");
        }
        if (isChild(rule.getSourceDir(), effectiveOutput)) {
            throw new IllegalArgumentException("源目录不能位于输出目录内，请调换或分开两个目录");
        }
        if (rule.getProcessedDir() != null && samePath(rule.getSourceDir(), rule.getProcessedDir())) {
            throw new IllegalArgumentException("已处理目录不能与源目录相同");
        }
        checkNotSystemDir(rule.getSourceDir());
        return rule;
    }

    private String requireAbsoluteDir(String dir, String label, boolean mustExist) {
        if (StringUtils.isEmpty(dir)) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        File f = new File(dir.trim());
        if (!f.isAbsolute()) {
            throw new IllegalArgumentException(label + "必须是绝对路径: " + dir);
        }
        try {
            String canonical = f.getCanonicalPath();
            if (mustExist && (!f.exists() || !f.isDirectory())) {
                throw new IllegalArgumentException(label + "不存在或不是目录: " + dir);
            }
            return canonical;
        } catch (IOException e) {
            throw new IllegalArgumentException(label + "路径非法: " + dir);
        }
    }

    /** 拒绝监控盘根/系统目录；用户主目录等只在视图里给警告 */
    private void checkNotSystemDir(String sourceDir) {
        File f = new File(sourceDir);
        if (f.getParentFile() == null) {
            throw new IllegalArgumentException("不能监控盘根目录，请选择具体业务文件夹");
        }
        String lower = sourceDir.toLowerCase(Locale.ROOT);
        String[] systemRoots = {System.getenv("SystemRoot"), System.getenv("ProgramFiles"),
                System.getenv("ProgramFiles(x86)"), "/etc", "/usr", "/var", "/bin", "/sbin", "/boot"};
        for (String root : systemRoots) {
            if (root != null && (lower.equals(root.toLowerCase(Locale.ROOT))
                    || lower.startsWith(root.toLowerCase(Locale.ROOT) + File.separator))) {
                throw new IllegalArgumentException("不能监控系统目录: " + sourceDir);
            }
        }
    }

    private List<String> warnings(WatchRule rule) {
        List<String> warnings = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (home != null && samePath(rule.getSourceDir(), home)) {
            warnings.add("正在监控用户主目录，文件很多时扫描较慢，建议改监控具体业务文件夹");
        }
        if (isChild(effectiveOutputDir(rule), rule.getSourceDir())) {
            warnings.add("输出目录位于源目录内，已自动排除该子目录防重复转换");
        }
        if ("DELETE".equals(rule.getDisposition())) {
            warnings.add("转换成功后将删除源文件，不可恢复");
        }
        File src = new File(rule.getSourceDir());
        if (!src.isDirectory()) {
            warnings.add("源目录当前不存在或不可访问，恢复后自动继续监控");
        }
        return warnings;
    }

    private Map<String, Object> toView(WatchRule rule) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", rule.getId());
        view.put("name", rule.getName());
        view.put("sourceDir", rule.getSourceDir());
        view.put("outputDir", rule.getOutputDir());
        view.put("outputMode", rule.getOutputMode());
        view.put("filenamePrefix", rule.getFilenamePrefix());
        view.put("filenameSuffix", rule.getFilenameSuffix());
        view.put("sortRule", rule.getSortRule());
        view.put("folderCreateRule", rule.getFolderCreateRule());
        view.put("pdfNameSource", rule.getPdfNameSource());
        view.put("extensions", rule.getExtensions());
        view.put("includeSubdirs", rule.isIncludeSubdirs());
        view.put("enabled", rule.isEnabled());
        view.put("scanIntervalSec", rule.getScanIntervalSec());
        view.put("stableScans", rule.getStableScans());
        view.put("maxRetries", rule.getMaxRetries());
        view.put("disposition", rule.getDisposition());
        view.put("processedDir", rule.getProcessedDir());
        view.put("createdAt", rule.getCreatedAt());
        view.put("updatedAt", rule.getUpdatedAt());
        view.put("lastScanAt", rule.getLastScanAt());
        view.put("lastError", rule.getLastError());
        view.put("warnings", warnings(rule));
        int done = 0, failed = 0, submitted = 0;
        String activeTaskId = null;
        for (WatchRule.ProcessedEntry e : processed.values()) {
            if (!rule.getId().equals(e.getRuleId())) {
                continue;
            }
            if ("DONE".equals(e.getStatus()) || "DONE_DISPOSITION_FAILED".equals(e.getStatus())) {
                done++;
            } else if ("FAILED".equals(e.getStatus()) || "FAILED_FINAL".equals(e.getStatus())) {
                failed++;
            } else if ("SUBMITTED".equals(e.getStatus())) {
                submitted++;
                activeTaskId = e.getTaskId();
            }
        }
        view.put("doneCount", done);
        view.put("failedCount", failed);
        view.put("submittedCount", submitted);
        view.put("activeTaskId", activeTaskId);
        view.put("scanning", scanning.containsKey(rule.getId()));
        return view;
    }

    // ============ 扫描引擎 ============

    private void tickSafely() {
        try {
            // 先回收已提交任务结果（处置/重试），再到期扫描
            reconcileSubmitted();
            List<WatchRule> snapshot;
            synchronized (lock) {
                snapshot = new ArrayList<>(rules.values());
            }
            long now = System.currentTimeMillis();
            for (WatchRule rule : snapshot) {
                if (!rule.isEnabled()) {
                    continue;
                }
                if (now - rule.getLastScanAt() < rule.getScanIntervalSec() * 1000L) {
                    continue;
                }
                if (scanning.putIfAbsent(rule.getId(), Boolean.TRUE) != null) {
                    continue;
                }
                try {
                    scanRule(rule, false);
                } finally {
                    scanning.remove(rule.getId());
                }
            }
        } catch (Exception e) {
            log.error("文件夹监控 tick 失败", e);
        }
    }

    private void scanRule(WatchRule rule, boolean manual) {
        long now = System.currentTimeMillis();
        File source = new File(rule.getSourceDir());
        synchronized (lock) {
            WatchRule current = rules.get(rule.getId());
            if (current == null) {
                return;
            }
            current.setLastScanAt(now);
            if (!source.isDirectory() || !source.canRead()) {
                current.setLastError("源目录不存在或不可读: " + rule.getSourceDir());
                persist();
                return;
            }
            // 全局默认输出可能在规则创建后才改到源目录内/与源相同，扫描时再拦一次
            String effectiveOutput = effectiveOutputDir(current);
            if (samePath(current.getSourceDir(), effectiveOutput)
                    || isChild(current.getSourceDir(), effectiveOutput)) {
                current.setLastError("实际输出目录与源目录重叠（" + effectiveOutput
                        + "），已暂停扫描防重复转换，请调整规则或全局输出目录");
                persist();
                return;
            }
            current.setLastError(null);
            persist();
            rule = current;
        }
        // 每规则同时只跑一个监控任务：有未回收的 SUBMITTED 时先等它完成
        synchronized (lock) {
            for (WatchRule.ProcessedEntry e : processed.values()) {
                if (rule.getId().equals(e.getRuleId()) && "SUBMITTED".equals(e.getStatus())) {
                    return;
                }
            }
        }
        List<File> candidates = new ArrayList<>();
        int dispositionOffset = dispositionCheckOffset.getOrDefault(rule.getId(), 0);
        int[] dispositionStats = new int[]{0, 0}; // [本轮见到, 本轮收集核对]
        collectFiles(rule, source, candidates, manual, now, new int[]{0},
                dispositionOffset, dispositionStats);
        // 轮转游标：本轮核对完一批下一轮接着核对后面的，绕回开头；
        // 这样处置失败文件再多，每轮收集/哈希有界，且每个最终都会被核对到。
        int nextOffset = dispositionOffset + dispositionStats[1];
        dispositionCheckOffset.put(rule.getId(),
                nextOffset >= dispositionStats[0] ? 0 : nextOffset);
        List<File> ready = new ArrayList<>();
        Map<String, String> readyHashes = new HashMap<>();
        for (File file : candidates) {
            if (ready.size() >= MAX_FILES_PER_TASK) {
                break;
            }
            String path = canonical(file);
            if (path == null) {
                continue;
            }
            long size = file.length();
            long mtime = file.lastModified();
            if (size <= 0) {
                continue;
            }
            String k = key(rule.getId(), path);
            WatchRule.ProcessedEntry entry;
            synchronized (lock) {
                entry = processed.get(k);
            }
            // 退避截止不看大小/时间是否变化：处置时发现源文件被替换（大小/时间已变）
            // 转 FAILED 后，记录里还是旧版本元数据，若只在元数据相同时才拦，
            // 新版本过稳定检测就立即重提，绕过退避、快速耗尽处置重试次数。
            if (entry != null && "FAILED".equals(entry.getStatus())
                    && entry.getNextRetryAt() > now && !manual) {
                continue;
            }
            if (entry != null && entry.getSize() == size && entry.getMtime() == mtime) {
                if ("DONE".equals(entry.getStatus())
                        || "SUBMITTED".equals(entry.getStatus())
                        || "FAILED_FINAL".equals(entry.getStatus())) {
                    stability.remove(k);
                    continue;
                }
            }
            // 稳定检测：大小+修改时间连续 stableScans 次不变
            long[] state = stability.get(k);
            if (state == null || state[0] != size || state[1] != mtime) {
                stability.put(k, new long[]{size, mtime, 1});
                if (rule.getStableScans() > 1) {
                    continue;
                }
            } else {
                state[2]++;
                if (state[2] < rule.getStableScans()) {
                    continue;
                }
            }
            // 哈希去重：同大小同时间但内容被换掉时靠哈希识别新版本
            String hash = size <= HASH_MAX_BYTES ? sha256(file) : null;
            if (entry != null && "DONE".equals(entry.getStatus())
                    && entry.getSize() == size && entry.getMtime() == mtime
                    && (hash == null || hash.equals(entry.getHash()))) {
                stability.remove(k);
                continue;
            }
            // 处置失败但文件未变（同大小/时间/哈希）：转换已完成，不重复转换，
            // 等失败清单手动重试；哈希已变说明是未转换的新版本，继续提交。
            // 这样修复前卡在 DONE_DISPOSITION_FAILED 的存量记录也能自动恢复。
            if (entry != null && "DONE_DISPOSITION_FAILED".equals(entry.getStatus())
                    && entry.getSize() == size && entry.getMtime() == mtime
                    && (hash == null || hash.equals(entry.getHash()))) {
                stability.remove(k);
                continue;
            }
            // 提交前再确认一次文件没在哈希期间变化
            if (file.length() != size || file.lastModified() != mtime) {
                stability.put(k, new long[]{file.length(), file.lastModified(), 1});
                continue;
            }
            ready.add(file);
            readyHashes.put(path, hash);
        }
        if (ready.isEmpty()) {
            return;
        }
        BatchTask task;
        try {
            task = batchTaskService.createTaskForFiles(
                    "监控[" + rule.getName() + "] " + ready.size() + " 个文件",
                    rule.getSourceDir(), rule.getOutputDir(), rule.getOutputMode(),
                    rule.getFilenamePrefix(), rule.getFilenameSuffix(), rule.getSortRule(),
                    rule.getFolderCreateRule(), rule.getPdfNameSource(), ready);
        } catch (Exception e) {
            log.error("监控建任务失败: rule={}", rule.getName(), e);
            synchronized (lock) {
                WatchRule current = rules.get(rule.getId());
                if (current != null) {
                    current.setLastError("建任务失败: " + e.getMessage());
                    persist();
                }
            }
            return;
        }
        synchronized (lock) {
            for (File file : ready) {
                String path = canonical(file);
                String k = key(rule.getId(), path);
                WatchRule.ProcessedEntry entry = processed.get(k);
                if (entry == null) {
                    entry = new WatchRule.ProcessedEntry();
                    entry.setRuleId(rule.getId());
                    entry.setPath(path);
                    processed.put(k, entry);
                }
                boolean newVersion = entry.getSize() != file.length()
                        || entry.getMtime() != file.lastModified()
                        || (readyHashes.get(path) != null
                                && !readyHashes.get(path).equals(entry.getHash()));
                if (newVersion) {
                    entry.setAttempts(0);
                }
                entry.setSize(file.length());
                entry.setMtime(file.lastModified());
                entry.setHash(readyHashes.get(path));
                entry.setStatus("SUBMITTED");
                entry.setTaskId(task.getId());
                entry.setError(null);
                entry.setUpdatedAt(System.currentTimeMillis());
                stability.remove(k);
            }
            addHistory(rule, null, "SUBMITTED",
                    "提交 " + ready.size() + " 个文件到任务中心，任务 " + task.getId());
            persist();
        }
        log.info("文件夹监控提交任务: rule={}, task={}, 文件数={}", rule.getName(), task.getId(), ready.size());
    }

    /** 实际生效输出目录：规则未填时与任务中心一致，走全局默认输出 */
    private String effectiveOutputDir(WatchRule rule) {
        String dir = rule.getOutputDir();
        if (StringUtils.isEmpty(dir)) {
            dir = PdfUtilConfig.getPdfOutputDir();
        }
        if (StringUtils.isEmpty(dir)) {
            dir = System.getProperty("user.home") + "/.pdfutil/output";
        }
        try {
            return new File(dir).getCanonicalPath();
        } catch (IOException e) {
            return dir;
        }
    }

    /**
     * counted[0] 为本轮计入 5000 上限的候选数。元数据未变的
     * DONE_DISPOSITION_FAILED 文件仍要收集（scanRule 靠哈希判断是否被同大小/
     * 同时间替换），但不计入上限：否则靠前子目录里 5000 个未变化的处置失败
     * 文件占满名额，后面子目录的新文件每轮都扫不到。
     */
    private void collectFiles(WatchRule rule, File dir, List<File> out, boolean manual, long now,
                              int[] counted, int dispositionOffset, int[] dispositionStats) {
        if (counted[0] >= 5000) {
            return;
        }
        File[] items = dir.listFiles();
        if (items == null) {
            return;
        }
        Arrays.sort(items, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File item : items) {
            if (Files.isSymbolicLink(item.toPath())) {
                continue;
            }
            if (item.isDirectory()) {
                if (!rule.isIncludeSubdirs()) {
                    continue;
                }
                String path = canonical(item);
                if (path == null) {
                    continue;
                }
                // 排除实际生效的输出/已处理子目录（输出留空时为全局默认输出），防产出被重复监控
                if (isSameOrChild(path, effectiveOutputDir(rule))) {
                    continue;
                }
                if (rule.getProcessedDir() != null && isSameOrChild(path, rule.getProcessedDir())) {
                    continue;
                }
                if (item.getName().startsWith(".")) {
                    continue;
                }
                collectFiles(rule, item, out, manual, now, counted, dispositionOffset, dispositionStats);
            } else if (item.isFile()) {
                String name = item.getName();
                if (name.startsWith(".") || name.startsWith("~$")) {
                    continue;
                }
                String ext = extension(name);
                if (TEMP_EXTS.contains(ext)) {
                    continue;
                }
                if (!SUPPORTED_EXTS.contains(ext)) {
                    continue;
                }
                if (rule.getExtensions() != null && !rule.getExtensions().isEmpty()
                        && !rule.getExtensions().contains(ext)) {
                    continue;
                }
                // 已终态/退避中的文件不占收集上限：否则前 5000 个已完成文件
                // 每轮都占满名额，后面的子目录永远扫不到（饿死）。
                // 上限只约束本轮可处理候选，处理完一批下一轮自然推进到后面。
                String path = canonical(item);
                boolean uncounted = false;
                if (path != null) {
                    WatchRule.ProcessedEntry entry;
                    synchronized (lock) {
                        entry = processed.get(key(rule.getId(), path));
                    }
                    // 退避中的 FAILED 不收集，且不看元数据是否变化（源文件被替换
                    // 大小/时间已变时同样要等退避，理由见 scanRule）。
                    if (entry != null && "FAILED".equals(entry.getStatus())
                            && entry.getNextRetryAt() > now && !manual) {
                        continue;
                    }
                    if (entry != null && entry.getSize() == item.length()
                            && entry.getMtime() == item.lastModified()) {
                        if ("DONE".equals(entry.getStatus())
                                || "FAILED_FINAL".equals(entry.getStatus())
                                || "SUBMITTED".equals(entry.getStatus())) {
                            continue;
                        }
                        if ("DONE_DISPOSITION_FAILED".equals(entry.getStatus())) {
                            // 收集但不占 5000 上限，scanRule 哈希核对未变才丢弃；
                            // 但每轮只收集一批轮转核对，防处置失败文件成千上万时
                            // 候选列表无界增长、每轮全量哈希堵住扫描线程。
                            dispositionStats[0]++;
                            if (dispositionStats[0] <= dispositionOffset
                                    || dispositionStats[1] >= MAX_DISPOSITION_CHECKS_PER_SCAN) {
                                continue;
                            }
                            dispositionStats[1]++;
                            uncounted = true;
                        }
                    }
                }
                if (!uncounted) {
                    if (counted[0] >= 5000) {
                        continue;
                    }
                    counted[0]++;
                }
                out.add(item);
            }
        }
    }

    // ============ 任务结果回收：处置与重试 ============

    private void reconcileSubmitted() {
        List<WatchRule.ProcessedEntry> submitted = new ArrayList<>();
        synchronized (lock) {
            for (WatchRule.ProcessedEntry e : processed.values()) {
                if ("SUBMITTED".equals(e.getStatus())) {
                    submitted.add(e);
                }
            }
        }
        if (submitted.isEmpty()) {
            return;
        }
        Map<String, BatchTask> taskCache = new HashMap<>();
        boolean changed = false;
        // 本轮成功文件攒成一批再提交自动分类（[输出名, 原始监控名]），不在持锁时做分类 IO
        List<String[]> classifyBatch = new ArrayList<>();
        for (WatchRule.ProcessedEntry entry : submitted) {
            BatchTask task = taskCache.computeIfAbsent(entry.getTaskId(),
                    id -> batchTaskService.findTask(id));
            WatchRule rule;
            synchronized (lock) {
                rule = rules.get(entry.getRuleId());
            }
            if (rule == null) {
                continue;
            }
            if (task == null) {
                // 任务记录被删：重置为待重试，不计失败次数
                synchronized (lock) {
                    entry.setStatus("FAILED");
                    entry.setNextRetryAt(0);
                    entry.setError("任务记录已删除，等待重新提交");
                    entry.setUpdatedAt(System.currentTimeMillis());
                    changed = true;
                }
                continue;
            }
            BatchTask.FileItem item = null;
            for (BatchTask.FileItem fi : task.getFiles()) {
                if (entry.getPath().equals(canonical(new File(fi.getPath())))) {
                    item = fi;
                    break;
                }
            }
            if (item == null) {
                synchronized (lock) {
                    entry.setStatus("FAILED");
                    entry.setNextRetryAt(0);
                    entry.setError("任务中找不到该文件，等待重新提交");
                    entry.setUpdatedAt(System.currentTimeMillis());
                    changed = true;
                }
                continue;
            }
            if ("SUCCESS".equals(item.getStatus())) {
                DispositionOutcome outcome = applyDisposition(rule, entry);
                synchronized (lock) {
                    entry.setOutputPath(item.getOutputPath());
                    entry.setAttempts(0);
                    entry.setUpdatedAt(System.currentTimeMillis());
                    if (outcome.error == null) {
                        entry.setStatus("DONE");
                        entry.setError(null);
                        entry.setNextRetryAt(0);
                        entry.setDispositionAttempts(0);
                        addHistory(rule, entry.getPath(), "DONE",
                                "转换完成" + dispositionNote(rule));
                        // 智能分类：监控产物不是库内文档，按文件名找唯一同名文档自动归类。
                        // 规则加了前/后缀或改名模式时输出名对不上库内文档名，
                        // 一并带上原始监控名供零命中时回退匹配。整批在循环后提交。
                        String outName = item.getOutputPath() != null
                                ? new File(item.getOutputPath()).getName()
                                : new File(entry.getPath()).getName();
                        classifyBatch.add(new String[]{outName, new File(entry.getPath()).getName()});
                    } else if (outcome.sourceChanged) {
                        // 源文件在转换期间被替换：当前文件是未转换的新版本，
                        // 不能记终态 DONE_DISPOSITION_FAILED（扫描会当已完成，
                        // 新版本永远不转换）。转待重试走退避重新提交；
                        // 连续替换用 dispositionAttempts 封顶防死循环，
                        // 超限进失败清单可手动重试。
                        int dAttempts = entry.getDispositionAttempts() + 1;
                        entry.setDispositionAttempts(dAttempts);
                        entry.setError(outcome.error);
                        if (dAttempts > rule.getMaxRetries()) {
                            entry.setStatus("FAILED_FINAL");
                            entry.setNextRetryAt(0);
                            addHistory(rule, entry.getPath(), "FAILED_FINAL",
                                    "源文件反复被替换，处置核对失败 " + dAttempts
                                            + " 次，已停自动重试: " + outcome.error);
                        } else {
                            entry.setStatus("FAILED");
                            long backoff = RETRY_BACKOFF_MS[Math.min(dAttempts - 1,
                                    RETRY_BACKOFF_MS.length - 1)];
                            entry.setNextRetryAt(System.currentTimeMillis() + backoff);
                            addHistory(rule, entry.getPath(), "FAILED",
                                    "源文件已被替换，新版本稍后重新转换: " + outcome.error);
                        }
                    } else {
                        entry.setStatus("DONE_DISPOSITION_FAILED");
                        entry.setError(outcome.error);
                        entry.setNextRetryAt(0);
                        entry.setDispositionAttempts(0);
                        addHistory(rule, entry.getPath(), "DONE_DISPOSITION_FAILED",
                                "转换完成但源文件处置失败: " + outcome.error);
                    }
                    changed = true;
                }
            } else if ("FAILED".equals(item.getStatus())) {
                synchronized (lock) {
                    int attempts = entry.getAttempts() + 1;
                    entry.setAttempts(attempts);
                    entry.setError(item.getError());
                    entry.setUpdatedAt(System.currentTimeMillis());
                    if (attempts > rule.getMaxRetries()) {
                        entry.setStatus("FAILED_FINAL");
                        entry.setNextRetryAt(0);
                        addHistory(rule, entry.getPath(), "FAILED_FINAL",
                                "重试 " + rule.getMaxRetries() + " 次仍失败: " + item.getError());
                    } else {
                        entry.setStatus("FAILED");
                        long backoff = RETRY_BACKOFF_MS[Math.min(attempts - 1, RETRY_BACKOFF_MS.length - 1)];
                        entry.setNextRetryAt(System.currentTimeMillis() + backoff);
                        addHistory(rule, entry.getPath(), "FAILED",
                                "转换失败（第 " + attempts + " 次），稍后重试: " + item.getError());
                    }
                    changed = true;
                }
            }
            // PENDING/RUNNING：任务未完成，继续等；任务被暂停/取消时文件停在
            // PENDING，规则不会提交新任务，用户在任务中心继续/取消后此处回收。
            // 取消的任务文件永不执行：识别并转待重试，避免规则永久卡住。
            // 只回收 PENDING：RUNNING 文件在取消后仍会转换到文件边界才停，
            // 提前转待重试会让下一轮扫描重复提交、与未结束转换同写一个输出。
            // 保持 SUBMITTED 等它落到 SUCCESS/FAILED 再由上面分支回收；
            // 应用重启后 RUNNING 会被任务恢复重置为 PENDING，届时再回收。
            if ("CANCELLED".equals(task.getStatus())
                    && "PENDING".equals(item.getStatus())) {
                synchronized (lock) {
                    entry.setStatus("FAILED");
                    entry.setNextRetryAt(0);
                    entry.setError("任务已取消，等待重新提交");
                    entry.setUpdatedAt(System.currentTimeMillis());
                    changed = true;
                }
            }
        }
        if (changed) {
            synchronized (lock) {
                persist();
            }
        }
        // 整批一次提交到单线程池；无自动分类规则时连文档库都不查
        if (!classifyBatch.isEmpty() && classifyService != null
                && classifyService.hasAutoClassifyRules()) {
            classifyExecutor.execute(() -> classifyService.autoClassifyByFileNames(classifyBatch));
        }
    }

    private String dispositionNote(WatchRule rule) {
        if ("MOVE".equals(rule.getDisposition())) {
            return "，源文件已移到已处理目录";
        }
        if ("DELETE".equals(rule.getDisposition())) {
            return "，源文件已删除";
        }
        return "";
    }

    private static class DispositionOutcome {
        private final String error;
        /** 源文件已被替换为未转换的新版本，调用方须转待重试而非终态 */
        private final boolean sourceChanged;

        private DispositionOutcome(String error, boolean sourceChanged) {
            this.error = error;
            this.sourceChanged = sourceChanged;
        }
    }

    /** error 为 null 表示处置成功。只在转换成功后调用。 */
    private DispositionOutcome applyDisposition(WatchRule rule, WatchRule.ProcessedEntry entry) {
        if ("KEEP".equals(rule.getDisposition())) {
            return new DispositionOutcome(null, false);
        }
        File source = new File(entry.getPath());
        if (!source.isFile()) {
            return new DispositionOutcome(null, false);
        }
        // 处置前确认文件还是提交时那一版，期间被替换的新文件不能误删/移
        if (source.length() != entry.getSize() || source.lastModified() != entry.getMtime()) {
            return new DispositionOutcome(
                    "源文件在转换期间已被修改，未执行处置，新版本将重新处理", true);
        }
        // 有记录哈希时必须核对哈希：同大小同 mtime 的替换文件靠大小+时间
        // 识别不出来，不能把未转换的版本移动/删除。超大文件无哈希才退化。
        if (entry.getHash() != null) {
            String currentHash = sha256(source);
            if (currentHash == null || !currentHash.equals(entry.getHash())) {
                return new DispositionOutcome(
                        "源文件内容与提交时不一致（哈希不匹配），未执行处置，新版本将重新处理", true);
            }
        }
        try {
            if ("DELETE".equals(rule.getDisposition())) {
                Files.delete(source.toPath());
                return new DispositionOutcome(null, false);
            }
            // MOVE：保留相对源目录的路径，目标必须落在已处理目录内
            Path sourceRoot = Paths.get(rule.getSourceDir());
            Path rel = sourceRoot.relativize(Paths.get(entry.getPath()));
            Path target = Paths.get(rule.getProcessedDir()).resolve(rel).normalize();
            if (!target.startsWith(Paths.get(rule.getProcessedDir()).normalize())) {
                return new DispositionOutcome("已处理目标路径越界，已跳过移动", false);
            }
            Files.createDirectories(target.getParent());
            Path finalTarget = target;
            int n = 1;
            while (Files.exists(finalTarget)) {
                String name = target.getFileName().toString();
                int dot = name.lastIndexOf('.');
                String renamed = dot > 0
                        ? name.substring(0, dot) + "-" + System.currentTimeMillis() + "-" + (n++) + name.substring(dot)
                        : name + "-" + System.currentTimeMillis() + "-" + (n++);
                finalTarget = target.getParent().resolve(renamed);
            }
            try {
                Files.move(source.toPath(), finalTarget);
            } catch (IOException moveFail) {
                // 跨盘移动退化为复制+删除
                Files.copy(source.toPath(), finalTarget);
                Files.delete(source.toPath());
            }
            return new DispositionOutcome(null, false);
        } catch (Exception e) {
            return new DispositionOutcome(
                    e.getMessage() != null ? e.getMessage() : e.toString(), false);
        }
    }

    private void addHistory(WatchRule rule, String path, String status, String message) {
        WatchRule.HistoryItem h = new WatchRule.HistoryItem();
        h.setRuleId(rule.getId());
        h.setRuleName(rule.getName());
        h.setPath(path);
        h.setStatus(status);
        h.setMessage(message);
        h.setAt(System.currentTimeMillis());
        history.add(h);
        while (history.size() > MAX_HISTORY) {
            history.remove(0);
        }
    }

    // ============ 工具 ============

    private String key(String ruleId, String path) {
        return ruleId + "|" + path;
    }

    private int clamp(int value, int min, int max, int fallback) {
        if (value <= 0) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    /** maxRetries 专用：0 是合法显式值（不重试；模型默认 3，缺省不会传 0），
     *  负数才回退默认。此前 0 被 clamp 回退成 3，用户填 0 关不掉重试。 */
    private int clampAllowZero(int value, int min, int max, int fallback) {
        if (value < 0) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    private String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return null;
        }
    }

    private boolean samePath(String a, String b) {
        try {
            return new File(a).getCanonicalPath().equals(new File(b).getCanonicalPath());
        } catch (IOException e) {
            return a.equals(b);
        }
    }

    private boolean isChild(String path, String parent) {
        try {
            String c = new File(path).getCanonicalPath();
            String p = new File(parent).getCanonicalPath();
            return !c.equals(p) && c.startsWith(p + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private boolean isSameOrChild(String path, String parent) {
        return samePath(path, parent) || isChild(path, parent);
    }

    private String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1
                ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private String sha256(File file) {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("计算文件哈希失败，退化为大小+时间去重: {}", file.getPath());
            return null;
        }
    }
}
