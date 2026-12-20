package com.pdfutil.pdf.service;

import com.pdfutil.pdf.domain.BatchTask;
import com.pdfutil.pdf.domain.WatchRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文件夹监控纯逻辑：稳定检测计数、文件变更重置、已完成去重、失败退避、
 * 临时/隐藏/不支持文件过滤、规则归一化与校验。
 * 不调用 init()（无调度线程、无落盘，persist 在 watchFilePath 为 null 时 no-op）；
 * BatchTaskService 用子类 fake 记录提交，scanRule 为 private 经反射同步调用。
 * 注意：并行 PR 正在调整 DONE_DISPOSITION_FAILED 收集与退避细节，
 * 本测试只断言与该改动无关的既有行为，避免合并顺序耦合。
 */
class FolderWatchServiceTest {

    /** 记录提交文件的 fake，不真正转换。 */
    static class FakeBatchTaskService extends BatchTaskService {
        final List<List<File>> submissions = new ArrayList<>();
        private int seq;

        @Override
        public BatchTask createTaskForFiles(String name, String inputDir, String outputDir,
                                            String outputMode, String filenamePrefix,
                                            String filenameSuffix, int sortRule,
                                            int folderCreateRule, int pdfNameSource,
                                            List<File> files) {
            submissions.add(new ArrayList<>(files));
            BatchTask task = new BatchTask();
            task.setId("task-" + (++seq));
            return task;
        }
    }

    private FolderWatchService service;
    private FakeBatchTaskService fakeTasks;
    private Path sourceDir;
    private Path outputDir;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        service = new FolderWatchService();
        fakeTasks = new FakeBatchTaskService();
        Field f = FolderWatchService.class.getDeclaredField("batchTaskService");
        f.setAccessible(true);
        f.set(service, fakeTasks);
        sourceDir = Files.createDirectories(tempDir.resolve("source"));
        outputDir = Files.createDirectories(tempDir.resolve("output"));
    }

    private WatchRule newRuleInput() {
        WatchRule input = new WatchRule();
        input.setName("测试监控");
        input.setSourceDir(sourceDir.toString());
        input.setOutputDir(outputDir.toString());
        return input;
    }

    /** 创建规则并取回服务内部保存的规则对象（scanRule 需要它）。 */
    @SuppressWarnings("unchecked")
    private WatchRule createRule(WatchRule input) throws Exception {
        Map<String, Object> view = service.createRule(input, false);
        Field f = FolderWatchService.class.getDeclaredField("rules");
        f.setAccessible(true);
        Map<String, WatchRule> rules = (Map<String, WatchRule>) f.get(service);
        return rules.get((String) view.get("id"));
    }

    private void scan(WatchRule rule, boolean manual) throws Exception {
        Method m = FolderWatchService.class.getDeclaredMethod("scanRule", WatchRule.class, boolean.class);
        m.setAccessible(true);
        try {
            m.invoke(service, rule, manual);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, WatchRule.ProcessedEntry> processed() throws Exception {
        Field f = FolderWatchService.class.getDeclaredField("processed");
        f.setAccessible(true);
        return (Map<String, WatchRule.ProcessedEntry>) f.get(service);
    }

    private Path writeSource(String name, String content) throws Exception {
        Path path = sourceDir.resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    // ---------- 稳定检测 ----------

    @Test
    void fileSubmittedOnlyAfterStableScans() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(2);
        WatchRule rule = createRule(input);
        writeSource("a.pdf", "fake-pdf-content");

        scan(rule, false);
        assertEquals(0, fakeTasks.submissions.size(), "首次扫描只计数，不提交");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
        assertEquals(1, fakeTasks.submissions.get(0).size());
        assertEquals("a.pdf", fakeTasks.submissions.get(0).get(0).getName());

        // 已 SUBMITTED 且任务未回收：再次扫描不重复提交
        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
    }

    @Test
    void stableScansOneSubmitsOnFirstScan() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        WatchRule rule = createRule(input);
        writeSource("a.pdf", "fake-pdf-content");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
    }

    @Test
    void fileChangeResetsStabilityCounter() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(2);
        WatchRule rule = createRule(input);
        Path file = writeSource("a.pdf", "version-1");

        scan(rule, false);
        // 文件仍在写入：大小与修改时间变化，稳定计数重置
        Files.write(file, "version-2-longer".getBytes(StandardCharsets.UTF_8));
        assertTrue(file.toFile().setLastModified(System.currentTimeMillis() + 10_000));

        scan(rule, false);
        assertEquals(0, fakeTasks.submissions.size(), "变更后第一次扫描重新计数");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
    }

    // ---------- 过滤 ----------

    @Test
    void tempHiddenUnsupportedAndZeroByteFilesAreSkipped() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        WatchRule rule = createRule(input);
        writeSource("keep.pdf", "content");
        writeSource(".hidden.pdf", "content");
        writeSource("~$lock.pdf", "content");
        writeSource("downloading.pdf.tmp", "content");
        writeSource("notes.txt", "content");
        writeSource("empty.pdf", "");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
        assertEquals(1, fakeTasks.submissions.get(0).size());
        assertEquals("keep.pdf", fakeTasks.submissions.get(0).get(0).getName());
    }

    @Test
    void extensionWhitelistIsRespected() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        input.setExtensions(Collections.singletonList("png"));
        WatchRule rule = createRule(input);
        writeSource("a.pdf", "content");
        writeSource("b.png", "content");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());
        assertEquals("b.png", fakeTasks.submissions.get(0).get(0).getName());
    }

    // ---------- 去重 / 新版本 ----------

    @Test
    void doneFileIsNotResubmittedUntilItChanges() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        WatchRule rule = createRule(input);
        Path file = writeSource("a.pdf", "version-1");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());

        // 模拟任务完成回收：条目置 DONE
        for (WatchRule.ProcessedEntry entry : processed().values()) {
            entry.setStatus("DONE");
        }
        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size(), "未变化的 DONE 文件不重复提交");

        // 文件被替换为新版本（大小/时间变化）后重新提交
        Files.write(file, "version-2-with-different-size".getBytes(StandardCharsets.UTF_8));
        assertTrue(file.toFile().setLastModified(System.currentTimeMillis() + 10_000));
        scan(rule, false);
        assertEquals(2, fakeTasks.submissions.size());
    }

    @Test
    void failedFileWaitsForBackoffUnlessManualScan() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        WatchRule rule = createRule(input);
        writeSource("a.pdf", "content");

        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size());

        // 模拟失败进入退避
        for (WatchRule.ProcessedEntry entry : processed().values()) {
            entry.setStatus("FAILED");
            entry.setNextRetryAt(System.currentTimeMillis() + 60_000);
        }
        scan(rule, false);
        assertEquals(1, fakeTasks.submissions.size(), "退避未到期不自动重试");

        scan(rule, true);
        assertEquals(2, fakeTasks.submissions.size(), "手动扫描可立即重试");
    }

    @Test
    void retryFailedResetsFailedEntries() throws Exception {
        WatchRule input = newRuleInput();
        input.setStableScans(1);
        WatchRule rule = createRule(input);
        writeSource("a.pdf", "content");
        scan(rule, false);
        for (WatchRule.ProcessedEntry entry : processed().values()) {
            entry.setStatus("FAILED_FINAL");
            entry.setAttempts(3);
            entry.setNextRetryAt(System.currentTimeMillis() + 60_000);
        }

        int reset = service.retryFailed(rule.getId());
        assertEquals(1, reset);
        for (WatchRule.ProcessedEntry entry : processed().values()) {
            assertEquals("FAILED", entry.getStatus());
            assertEquals(0, entry.getAttempts());
            assertEquals(0, entry.getNextRetryAt());
        }
    }

    // ---------- 规则归一化 / 校验 ----------

    @Test
    void createRuleNormalizesExtensionsAndClampsNumbers() throws Exception {
        WatchRule input = newRuleInput();
        input.setExtensions(Arrays.asList(".PDF", "png", "exe", "pdf"));
        input.setScanIntervalSec(1);      // clamp 到下限 5
        input.setStableScans(99);         // clamp 到上限 10
        input.setMaxRetries(99);          // clamp 到上限 10
        WatchRule rule = createRule(input);
        assertEquals(Arrays.asList("pdf", "png"), rule.getExtensions());
        assertEquals(5, rule.getScanIntervalSec());
        assertEquals(10, rule.getStableScans());
        assertEquals(10, rule.getMaxRetries());
    }

    @Test
    void createRuleZeroNumbersFallBackToDefaults() throws Exception {
        WatchRule input = newRuleInput();
        input.setScanIntervalSec(0);
        input.setStableScans(0);
        WatchRule rule = createRule(input);
        assertEquals(30, rule.getScanIntervalSec());
        assertEquals(2, rule.getStableScans());
    }

    @Test
    void createRuleMaxRetriesZeroMeansNoRetry() throws Exception {
        WatchRule input = newRuleInput();
        input.setMaxRetries(0);
        assertEquals(0, createRule(input).getMaxRetries());
        WatchRule negative = newRuleInput();
        negative.setMaxRetries(-1);
        assertEquals(3, createRule(negative).getMaxRetries());
    }

    @Test
    void createRuleRejectsOutputEqualToSource() {
        WatchRule input = newRuleInput();
        input.setOutputDir(sourceDir.toString());
        assertThrows(IllegalArgumentException.class, () -> service.createRule(input, false));
    }

    @Test
    void createRuleRejectsDeleteDispositionWithoutConfirm() {
        WatchRule input = newRuleInput();
        input.setDisposition("DELETE");
        assertThrows(IllegalArgumentException.class, () -> service.createRule(input, false));
    }

    @Test
    void createRuleRejectsUnsupportedModeAndExtensions() {
        WatchRule badMode = newRuleInput();
        badMode.setOutputMode("merge");
        assertThrows(IllegalArgumentException.class, () -> service.createRule(badMode, false));

        WatchRule badExt = newRuleInput();
        badExt.setExtensions(Collections.singletonList("exe"));
        assertThrows(IllegalArgumentException.class, () -> service.createRule(badExt, false));
    }

    @Test
    void createRuleRejectsRelativeOrMissingSourceDir() {
        WatchRule relative = newRuleInput();
        relative.setSourceDir("relative/path");
        assertThrows(IllegalArgumentException.class, () -> service.createRule(relative, false));

        WatchRule missing = newRuleInput();
        missing.setSourceDir(tempDir.resolve("no-such-dir").toString());
        assertThrows(IllegalArgumentException.class, () -> service.createRule(missing, false));
    }

    @Test
    void moveDispositionDefaultsProcessedDirUnderSource() throws Exception {
        WatchRule input = newRuleInput();
        input.setDisposition("MOVE");
        WatchRule rule = createRule(input);
        assertTrue(rule.getProcessedDir().endsWith("_processed"), rule.getProcessedDir());
    }
}
