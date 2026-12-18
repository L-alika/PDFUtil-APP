package com.pdfutil.pdf.dao;

import com.alibaba.fastjson.JSON;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.utils.CoalescingJsonPersister;
import com.pdfutil.pdf.utils.TextMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文档信息 DAO 数据库访问层
 * 支持 PostgreSQL 与本地 JSON 自动降级双轨运行
 *
 * @author Alika
 */
@Repository
public class DocInfoDao {

    private static final Logger log = LoggerFactory.getLogger(DocInfoDao.class);

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    private final Map<String, DocInfo> localCache = new ConcurrentHashMap<>();
    private File storageFile;
    private CoalescingJsonPersister persister;

    @PostConstruct
    public void init() {
        try {
            File dir = new File(dataDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            storageFile = new File(dir, "doc_infos.json");
            persister = new CoalescingJsonPersister(storageFile.toPath(),
                    () -> new ArrayList<>(localCache.values()));
            if (storageFile.exists()) {
                String json = Files.readString(storageFile.toPath(), StandardCharsets.UTF_8);
                List<DocInfo> list = JSON.parseArray(json, DocInfo.class);
                if (list != null) {
                    for (DocInfo d : list) {
                        // 跳过损坏条目（null/无 id）：ConcurrentHashMap 不接受 null 键，
                        // 一条坏数据不应中断整个缓存加载
                        if (d != null && d.getId() != null) {
                            localCache.put(d.getId(), d);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("加载本地文档元数据缓存失败: {}", e.getMessage());
        }
    }

    /** 合并落盘：批量写入不再逐条全量重写 doc_infos.json（见 CoalescingJsonPersister）。 */
    private void persistLocal() {
        if (persister != null) persister.markDirty();
    }

    @PreDestroy
    public void shutdown() {
        if (persister != null) persister.flushNow();
    }

    private boolean matchesLocal(DocInfo d, String keyword, String archiveCode,
                                 String status, String folderId) {
        return (keyword == null || keyword.isEmpty()
                    || TextMatch.containsIgnoreCase(d.getFileName(), keyword))
                && (archiveCode == null || archiveCode.isEmpty()
                    || (d.getArchiveCode() != null && d.getArchiveCode().contains(archiveCode)))
                && (status == null || status.isEmpty() || status.equalsIgnoreCase(d.getStatus()))
                && (folderId == null || folderId.isEmpty() || "ALL".equalsIgnoreCase(folderId)
                    || Objects.equals(folderId, d.getFolderId()));
    }

    private static int compareCreateTimeDesc(DocInfo a, DocInfo b) {
        if (a.getCreateTime() == null && b.getCreateTime() == null) return 0;
        if (a.getCreateTime() == null) return 1;
        if (b.getCreateTime() == null) return -1;
        return b.getCreateTime().compareTo(a.getCreateTime());
    }

    public int insert(DocInfo doc) {
        if (doc.getId() == null) {
            doc.setId(UUID.randomUUID().toString().replace("-", ""));
        }
        Date now = new Date();
        doc.setCreateTime(now);
        doc.setUpdateTime(now);

        localCache.put(doc.getId(), doc);
        persistLocal();

        if (jdbcTemplate != null) {
            try {
                String sql = "INSERT INTO doc_info (id, file_name, archive_code, file_ext, file_size, page_count, " +
                        "raw_storage_path, preview_pdf_path, thumb_path, convert_type, status, ocr_status, " +
                        "dept_id, folder_id, category, security_level, tags, create_by, create_time, update_time) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                return jdbcTemplate.update(sql,
                        doc.getId(), doc.getFileName(), doc.getArchiveCode(), doc.getFileExt(),
                        doc.getFileSize(), doc.getPageCount(), doc.getRawStoragePath(), doc.getPreviewPdfPath(),
                        doc.getThumbPath(), doc.getConvertType(), doc.getStatus(), doc.getOcrStatus(),
                        doc.getDeptId(), doc.getFolderId(), doc.getCategory(), doc.getSecurityLevel(), doc.getTags(),
                        doc.getCreateBy(), doc.getCreateTime(), doc.getUpdateTime());
            } catch (Exception ignored) {
            }
        }
        return 1;
    }

    public int update(DocInfo doc) {
        doc.setUpdateTime(new Date());
        localCache.put(doc.getId(), doc);
        persistLocal();

        if (jdbcTemplate != null) {
            try {
                String sql = "UPDATE doc_info SET file_name = ?, archive_code = ?, page_count = ?, " +
                        "raw_storage_path = ?, preview_pdf_path = ?, thumb_path = ?, status = ?, " +
                        "ocr_status = ?, folder_id = ?, category = ?, security_level = ?, tags = ?, update_time = ? WHERE id = ?";
                return jdbcTemplate.update(sql,
                        doc.getFileName(), doc.getArchiveCode(), doc.getPageCount(),
                        doc.getRawStoragePath(), doc.getPreviewPdfPath(), doc.getThumbPath(),
                        doc.getStatus(), doc.getOcrStatus(), doc.getFolderId(), doc.getCategory(), doc.getSecurityLevel(), doc.getTags(), new Date(), doc.getId());
            } catch (Exception ignored) {
            }
        }
        return 1;
    }

    public DocInfo findById(String id) {
        if (jdbcTemplate != null) {
            try {
                String sql = "SELECT * FROM doc_info WHERE id = ?";
                return jdbcTemplate.queryForObject(sql, new BeanPropertyRowMapper<>(DocInfo.class), id);
            } catch (Exception ignored) {
            }
        }
        return localCache.get(id);
    }

    /** 转义 LIKE 通配符，用户输入的 %/_ 应按字面量匹配而非通配全库。 */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public List<DocInfo> findList(String keyword, String archiveCode, String status, String deptId, String folderId, int page, int pageSize) {
        // pageSize<=0 时 SQL LIMIT 报错后本地降级 limit(负数) 会抛异常；统一钳制
        pageSize = Math.max(1, Math.min(pageSize, 1000));
        if (jdbcTemplate != null) {
            try {
                StringBuilder sql = new StringBuilder("SELECT * FROM doc_info WHERE 1=1 ");
                List<Object> params = new ArrayList<>();

                if (keyword != null && !keyword.trim().isEmpty()) {
                    sql.append("AND file_name ILIKE ? ESCAPE '\\' ");
                    params.add("%" + escapeLike(keyword.trim()) + "%");
                }
                if (archiveCode != null && !archiveCode.trim().isEmpty()) {
                    sql.append("AND archive_code ILIKE ? ESCAPE '\\' ");
                    params.add("%" + escapeLike(archiveCode.trim()) + "%");
                }
                if (status != null && !status.trim().isEmpty()) {
                    sql.append("AND status = ? ");
                    params.add(status.trim());
                }
                if (deptId != null && !deptId.trim().isEmpty()) {
                    sql.append("AND dept_id = ? ");
                    params.add(deptId.trim());
                }
                if (folderId != null && !folderId.trim().isEmpty() && !"ALL".equalsIgnoreCase(folderId)) {
                    sql.append("AND folder_id = ? ");
                    params.add(folderId.trim());
                }

                sql.append("ORDER BY create_time DESC LIMIT ? OFFSET ?");
                params.add(pageSize);
                params.add((long) (Math.max(1, page) - 1) * pageSize);

                return jdbcTemplate.query(sql.toString(), new BeanPropertyRowMapper<>(DocInfo.class), params.toArray());
            } catch (Exception ignored) {
            }
        }

        // 本地降级过滤：只保留 offset+pageSize 条的最小堆，避免对全部命中
        // 结果排序 O(M log M)；堆内维护创建时间最小者，扫描 O(N log K)，K=页尾位置。
        if (pageSize <= 0) return new ArrayList<>();
        long offset = (long) (Math.max(1, page) - 1) * pageSize;
        int keep = (int) Math.min(Integer.MAX_VALUE, offset + pageSize);
        PriorityQueue<DocInfo> heap = new PriorityQueue<>(
                Comparator.comparing(DocInfo::getCreateTime,
                        Comparator.nullsFirst(Date::compareTo)));
        for (DocInfo d : localCache.values()) {
            if (!matchesLocal(d, keyword, archiveCode, status, folderId)) continue;
            if (heap.size() < keep) {
                heap.offer(d);
            } else if (compareCreateTimeDesc(d, heap.peek()) < 0) {
                heap.poll();
                heap.offer(d);
            }
        }
        List<DocInfo> top = new ArrayList<>(heap);
        top.sort(DocInfoDao::compareCreateTimeDesc);
        if (offset >= top.size()) return new ArrayList<>();
        return new ArrayList<>(top.subList((int) offset, top.size()));
    }

    public int count(String keyword, String archiveCode, String status, String deptId, String folderId) {
        if (jdbcTemplate != null) {
            try {
                StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM doc_info WHERE 1=1 ");
                List<Object> params = new ArrayList<>();

                if (keyword != null && !keyword.trim().isEmpty()) {
                    sql.append("AND file_name ILIKE ? ESCAPE '\\' ");
                    params.add("%" + escapeLike(keyword.trim()) + "%");
                }
                if (archiveCode != null && !archiveCode.trim().isEmpty()) {
                    sql.append("AND archive_code ILIKE ? ESCAPE '\\' ");
                    params.add("%" + escapeLike(archiveCode.trim()) + "%");
                }
                if (status != null && !status.trim().isEmpty()) {
                    sql.append("AND status = ? ");
                    params.add(status.trim());
                }
                if (deptId != null && !deptId.trim().isEmpty()) {
                    sql.append("AND dept_id = ? ");
                    params.add(deptId.trim());
                }
                if (folderId != null && !folderId.trim().isEmpty() && !"ALL".equalsIgnoreCase(folderId)) {
                    sql.append("AND folder_id = ? ");
                    params.add(folderId.trim());
                }

                Integer total = jdbcTemplate.queryForObject(sql.toString(), Integer.class, params.toArray());
                if (total != null) return total;
            } catch (Exception ignored) {
            }
        }

        int total = 0;
        for (DocInfo d : localCache.values()) {
            if (matchesLocal(d, keyword, archiveCode, status, folderId)) total++;
        }
        return total;
    }

    /** 全部现存文档 id（无分页上限）。DB 与本地缓存取并集，避免任一侧缺失导致元数据被误判为已删而静默丢失。 */
    public Set<String> findAllIds() {
        Set<String> ids = new HashSet<>(localCache.keySet());
        if (jdbcTemplate != null) {
            try {
                ids.addAll(jdbcTemplate.queryForList("SELECT id FROM doc_info", String.class));
            } catch (Exception ignored) {
            }
        }
        ids.remove(null);
        return ids;
    }

    public int deleteById(String id) {
        localCache.remove(id);
        // 删除强制落盘，避免崩溃后已删文档复活
        if (persister != null) {
            persister.markDirty();
            persister.flushNow();
        }

        if (jdbcTemplate != null) {
            try {
                return jdbcTemplate.update("DELETE FROM doc_info WHERE id = ?", id);
            } catch (Exception ignored) {
            }
        }
        return 1;
    }

    /**
     * 全部文档（无分页上限），按创建时间倒序。
     * 数据库与本地缓存取并集（同 id 以数据库为准）：双轨写入任一侧失败时另一侧仍可见，
     * 删除同时清两侧，不会把已删文档带回来。供元数据导入/批量著录等全量场景使用，
     * 避免 findList 分页上限把旧文档静默截掉。
     */
    public List<DocInfo> findAll() {
        Map<String, DocInfo> byId = new LinkedHashMap<>();
        if (jdbcTemplate != null) {
            try {
                for (DocInfo d : jdbcTemplate.query(
                        "SELECT * FROM doc_info ORDER BY create_time DESC",
                        new BeanPropertyRowMapper<>(DocInfo.class)))
                    if (d.getId() != null) byId.put(d.getId(), d);
            } catch (Exception ignored) {
            }
        }
        for (DocInfo d : localCache.values())
            if (d.getId() != null) byId.putIfAbsent(d.getId(), d);
        List<DocInfo> all = new ArrayList<>(byId.values());
        all.sort((a, b) -> {
            if (a.getCreateTime() == null && b.getCreateTime() == null) return 0;
            if (a.getCreateTime() == null) return 1;
            if (b.getCreateTime() == null) return -1;
            return b.getCreateTime().compareTo(a.getCreateTime());
        });
        return all;
    }
}
