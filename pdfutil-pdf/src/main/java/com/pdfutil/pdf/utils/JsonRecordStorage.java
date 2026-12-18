package com.pdfutil.pdf.utils;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.pdfutil.common.utils.StringUtils;
import com.pdfutil.pdf.domain.PdfConvertRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * JSON文件存储工具类
 * 用于替代数据库存储PDF转换记录
 *
 * @author Alika
 * @date 2025-02-27
 */
@Component
public class JsonRecordStorage {

    private static final Logger log = LoggerFactory.getLogger(JsonRecordStorage.class);

    private static final String RECORDS_FILE = "records.json";

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    private Path recordsFilePath;
    private AtomicLong idGenerator = new AtomicLong(0);
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    // 新记录在队首。ArrayDeque 头插 O(1)，替代 CopyOnWriteArrayList.add(0, ...)
    // 每次全数组拷贝 O(N)；index 使 findById O(1)，替代 loadAll 拷贝+线性扫描。
    private final ArrayDeque<PdfConvertRecord> cache = new ArrayDeque<>();
    private final Map<Long, PdfConvertRecord> index = new HashMap<>();
    private CoalescingJsonPersister persister;

    @PostConstruct
    public void init() {
        try {
            // 确保数据目录存在
            Path dataPath = Paths.get(dataDir);
            if (!Files.exists(dataPath)) {
                Files.createDirectories(dataPath);
                log.info("创建数据目录: {}", dataPath.toAbsolutePath());
            }

            recordsFilePath = dataPath.resolve(RECORDS_FILE);
            persister = new CoalescingJsonPersister(recordsFilePath, this::snapshotRecords);

            // 如果文件不存在，创建空文件并写入空数组
            if (!Files.exists(recordsFilePath)) {
                Files.write(recordsFilePath, "[]".getBytes(StandardCharsets.UTF_8));
                log.info("创建记录文件: {}", recordsFilePath.toAbsolutePath());
            }

            // 初始化时从磁盘加载数据到内存缓存中
            String content = new String(Files.readAllBytes(recordsFilePath), StandardCharsets.UTF_8);
            if (StringUtils.isNotEmpty(content) && !content.trim().isEmpty()) {
                JSONArray array = JSON.parseArray(content);
                List<PdfConvertRecord> records = new ArrayList<>();
                if (array != null) {
                    for (int i = 0; i < array.size(); i++) {
                        JSONObject obj = array.getJSONObject(i);
                        if (obj == null) {
                            continue;
                        }
                        PdfConvertRecord record = obj.toJavaObject(PdfConvertRecord.class);
                        if (record != null) {
                            records.add(record);
                        }
                    }
                }
                for (PdfConvertRecord record : records) {
                    cache.addLast(record);
                    if (record.getId() != null) {
                        index.putIfAbsent(record.getId(), record);
                    }
                }
            }

            // 初始化ID生成器
            if (!cache.isEmpty()) {
                // 旧数据可能含 null id，naturalOrder 对 null 抛 NPE 会导致启动失败
                long maxId = cache.stream()
                        .map(PdfConvertRecord::getId)
                        .filter(java.util.Objects::nonNull)
                        .mapToLong(Long::longValue)
                        .max()
                        .orElse(0L);
                idGenerator.set(maxId + 1);
            }

            log.info("JSON存储初始化完成，当前记录数: {}", cache.size());
        } catch (Exception e) {
            log.error("初始化JSON存储失败", e);
            throw new RuntimeException("初始化JSON存储失败", e);
        }
    }

    /**
     * 加载所有记录
     * 从内存缓存直接读取，无需加锁，支持高并发并发读取
     */
    public List<PdfConvertRecord> loadAll() {
        rwLock.readLock().lock();
        try {
            return new ArrayList<>(cache);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private List<PdfConvertRecord> snapshotRecords() {
        return loadAll();
    }

    @PreDestroy
    public void shutdown() {
        if (persister != null) {
            persister.flushNow();
        }
    }

    /**
     * 合并落盘：此前每条 insert/update 都 pretty-print 全量重写 records.json，
     * 批量转换 N 个文件即 O(N^2) 字节写盘。现内存先行、累计/定时合并写，
     * 删除/清空/正常关闭强制落盘（见 CoalescingJsonPersister）。
     */
    private void markDirty() {
        if (persister != null) {
            persister.markDirty();
        }
    }

    private void flushOrThrow() {
        if (persister != null) {
            persister.markDirty();
            if (!persister.flushNow()) {
                throw new RuntimeException("保存记录失败");
            }
        }
    }

    /**
     * 生成新ID
     */
    public Long generateId() {
        return idGenerator.getAndIncrement();
    }

    /**
     * 根据ID查询记录
     */
    public PdfConvertRecord findById(Long id) {
        if (id == null) {
            return null;
        }
        rwLock.readLock().lock();
        try {
            return index.get(id);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * 查询记录列表
     */
    public List<PdfConvertRecord> findList(PdfConvertRecord query) {
        List<PdfConvertRecord> records = loadAll();

        if (query == null) {
            return records;
        }

        List<PdfConvertRecord> result = new ArrayList<>();
        for (PdfConvertRecord r : records) {
            if (StringUtils.isNotEmpty(query.getSourceFileName())
                    && (r.getSourceFileName() == null
                        || !r.getSourceFileName().contains(query.getSourceFileName()))) {
                continue;
            }
            if (StringUtils.isNotEmpty(query.getStatus())
                    && !query.getStatus().equals(r.getStatus())) {
                continue;
            }
            if (StringUtils.isNotEmpty(query.getConvertType())
                    && !query.getConvertType().equals(r.getConvertType())) {
                continue;
            }
            result.add(r);
        }
        return result;
    }

    /**
     * 插入记录
     */
    public int insert(PdfConvertRecord record) {
        if (record == null) {
            return 0;
        }

        rwLock.writeLock().lock();
        try {
            if (record.getId() == null) {
                record.setId(generateId());
            }
            cache.addFirst(record); // 新记录放在最前面，O(1)
            index.put(record.getId(), record);
        } finally {
            rwLock.writeLock().unlock();
        }
        markDirty();
        log.debug("插入记录: id={}, fileName={}", record.getId(), record.getSourceFileName());
        return 1;
    }

    /**
     * 更新记录
     */
    public int update(PdfConvertRecord record) {
        if (record == null || record.getId() == null) {
            return 0;
        }

        rwLock.writeLock().lock();
        try {
            PdfConvertRecord existing = index.get(record.getId());
            if (existing == null) {
                return 0;
            }
            if (existing != record) {
                // 异对象更新：原位替换保持列表顺序。调用方多为同对象原地修改，
                // 走 O(1) 路径；此重建仅发生在请求体新建对象更新时。
                ArrayDeque<PdfConvertRecord> rebuilt = new ArrayDeque<>(cache.size());
                for (PdfConvertRecord r : cache) {
                    rebuilt.addLast(r == existing ? record : r);
                }
                cache.clear();
                cache.addAll(rebuilt);
                index.put(record.getId(), record);
            }
        } finally {
            rwLock.writeLock().unlock();
        }
        markDirty();
        log.debug("更新记录: id={}", record.getId());
        return 1;
    }

    /**
     * 根据ID删除记录
     */
    public int deleteById(Long id) {
        if (id == null) {
            return 0;
        }

        int deleted;
        rwLock.writeLock().lock();
        try {
            int originalSize = cache.size();
            cache.removeIf(r -> id.equals(r.getId()));
            index.remove(id);
            deleted = originalSize - cache.size();
        } finally {
            rwLock.writeLock().unlock();
        }
        if (deleted > 0) {
            flushOrThrow();
            log.debug("删除记录: id={}", id);
            return 1;
        }
        return 0;
    }

    /**
     * 批量删除记录
     */
    public int deleteByIds(Long[] ids) {
        if (ids == null || ids.length == 0) {
            return 0;
        }

        // HashSet 判存：O(N+M)，替代 List.contains 的 O(N*M)
        Set<Long> idSet = new HashSet<>(Arrays.asList(ids));
        int deleted;
        rwLock.writeLock().lock();
        try {
            int originalSize = cache.size();
            cache.removeIf(r -> idSet.contains(r.getId()));
            for (Long id : idSet) {
                index.remove(id);
            }
            deleted = originalSize - cache.size();
        } finally {
            rwLock.writeLock().unlock();
        }
        if (deleted > 0) {
            flushOrThrow();
            log.debug("批量删除记录: count={}", deleted);
        }
        return deleted;
    }

    /**
     * 获取记录总数
     */
    public long count() {
        rwLock.readLock().lock();
        try {
            return cache.size();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * 分页查询
     */
    public List<PdfConvertRecord> findByPage(int pageNum, int pageSize) {
        // pageNum<1 / pageSize<=0 钳制到第一页/每页 1 条（#35 语义），
        // 大页码乘法用 long 防溢出；只拷贝目标页，替代先 loadAll 全量拷贝再 subList
        int safePageSize = Math.max(1, pageSize);
        long start = (long) (Math.max(1, pageNum) - 1) * safePageSize;
        List<PdfConvertRecord> page = new ArrayList<>(Math.min(safePageSize, 1024));
        rwLock.readLock().lock();
        try {
            Iterator<PdfConvertRecord> it = cache.iterator();
            long skipped = 0;
            while (it.hasNext() && skipped < start) {
                it.next();
                skipped++;
            }
            while (it.hasNext() && page.size() < safePageSize) {
                page.add(it.next());
            }
        } finally {
            rwLock.readLock().unlock();
        }
        return page;
    }

    /**
     * 清空所有记录
     */
    public int clearAll() {
        int count;
        rwLock.writeLock().lock();
        try {
            count = cache.size();
            cache.clear();
            index.clear();
            // 重置ID生成器
            idGenerator.set(0);
        } finally {
            rwLock.writeLock().unlock();
        }
        flushOrThrow();
        log.info("清空所有记录: count={}", count);
        return count;
    }
}