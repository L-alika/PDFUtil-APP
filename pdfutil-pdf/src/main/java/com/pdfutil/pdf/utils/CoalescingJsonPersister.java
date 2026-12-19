package com.pdfutil.pdf.utils;

import com.alibaba.fastjson.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 本地 JSON 全量文件的合并落盘器。
 *
 * 背景：doc_infos/doc_pages/doc_tasks/doc_folders/records 等本地降级存储此前每条
 * insert/update 都把整个文件 pretty-print 后全量重写，批量导入 N 条即 O(N^2) 字节
 * 写入（10 万条记录量级可达 TB 级累计写盘），且先构建全量 String 再转 byte[]，
 * 峰值内存为文件大小的 2~3 倍。
 *
 * 策略（与 BatchTaskService 的 checkpoint 节流同思路）：
 * - markDirty() 只计数，不写盘；
 * - 累计 MAX_PENDING 次变更，或距首个未落盘变更 MAX_DELAY_MS 后，异步全量写一次；
 * - 两次写盘至少间隔 MIN_INTERVAL_MS，避免大文件背靠背全量写；
 * - flushNow() 强制落盘，用于删除/清空/正常关闭（@PreDestroy），正常关闭不丢数据；
 * - 进程崩溃/强杀最多丢失最近 MAX_DELAY_MS 内尚未落盘的变更（内存与数据库双轨
 *   不受影响，重启后任务恢复机制会重跑未完成任务）。
 *
 * 写入方式：紧凑 JSON 流式写临时文件再原子替换，不构建全量字符串，
 * 峰值内存 O(缓冲区)；紧凑格式与原 pretty 格式解析等价，旧文件可直接读。
 */
public final class CoalescingJsonPersister {

    private static final Logger log = LoggerFactory.getLogger(CoalescingJsonPersister.class);

    /** 累计多少次变更后触发落盘。 */
    static final int MAX_PENDING = 200;
    /** 首个未落盘变更最长等待时间。 */
    static final long MAX_DELAY_MS = 30_000L;
    /** 两次全量写盘的最小间隔。 */
    static final long MIN_INTERVAL_MS = 5_000L;

    // 每实例独立调度线程：大 store（如 doc_pages.json）序列化耗时不能阻塞
    // 其他 store 的落盘，否则其脏数据窗口会被拉长超过 MAX_DELAY_MS。
    private final ScheduledExecutorService scheduler;

    private final Path file;
    private final Supplier<Object> snapshotSupplier;
    private final Object stateLock = new Object();
    private final Object flushLock = new Object();

    private int pending;
    private long lastFlushStartedAt;
    private ScheduledFuture<?> scheduled;

    public CoalescingJsonPersister(Path file, Supplier<Object> snapshotSupplier) {
        this.file = file;
        this.snapshotSupplier = snapshotSupplier;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "json-persister-" + file.getFileName());
            t.setDaemon(true);
            return t;
        });
    }

    /** 标记一次变更；不阻塞调用方写盘。 */
    public void markDirty() {
        synchronized (stateLock) {
            pending++;
            if (pending >= MAX_PENDING) {
                scheduleLocked(0L);
            } else if (scheduled == null || scheduled.isDone()) {
                scheduleLocked(MAX_DELAY_MS);
            }
        }
    }

    /** 强制落盘（删除/清空/关闭时调用）。返回是否成功（含无待落盘变更）。 */
    public boolean flushNow() {
        return flush(true);
    }

    private void scheduleLocked(long delayMs) {
        // 始终取消旧任务再重排：最小间隔 defer 时 scheduled 指向正在运行的任务本身，
        // 若因其未完成而跳过调度，pending 数据可能无限期不落盘。cancel(false) 对
        // 运行中任务无作用、不中断写盘（真正写盘前 scheduled 已置 null），对尚未
        // 运行的任务则取消后按新延迟重排。调用方均持有 stateLock，竞态安全。
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        scheduled = scheduler.schedule(() -> flush(false), delayMs, TimeUnit.MILLISECONDS);
    }

    private boolean flush(boolean force) {
        synchronized (flushLock) {
            int toFlush;
            synchronized (stateLock) {
                if (pending == 0) {
                    return true;
                }
                long now = System.currentTimeMillis();
                if (!force && lastFlushStartedAt > 0
                        && now - lastFlushStartedAt < MIN_INTERVAL_MS) {
                    scheduleLocked(MIN_INTERVAL_MS - (now - lastFlushStartedAt));
                    return true;
                }
                toFlush = pending;
                pending = 0;
                if (scheduled != null) {
                    scheduled.cancel(false);
                    scheduled = null;
                }
                lastFlushStartedAt = now;
            }
            try {
                writeAtomically(snapshotSupplier.get());
                return true;
            } catch (Exception e) {
                log.error("持久化 {} 失败，将在 {}ms 后重试: {}",
                        file, MAX_DELAY_MS, e.getMessage());
                synchronized (stateLock) {
                    pending += toFlush;
                    scheduleLocked(MAX_DELAY_MS);
                }
                return false;
            }
        }
    }

    private void writeAtomically(Object snapshot) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // 唯一临时名（#35 AtomicFileWriter 同款）：多实例/多进程写同一文件时不互踩临时文件
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            try (OutputStream out = new BufferedOutputStream(
                    Files.newOutputStream(tmp), 64 * 1024)) {
                JSON.writeJSONString(out, snapshot);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                // 部分文件系统/Windows 不支持 ATOMIC_MOVE+REPLACE 时回退普通替换（#35 同款）
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            throw e;
        }
    }
}
