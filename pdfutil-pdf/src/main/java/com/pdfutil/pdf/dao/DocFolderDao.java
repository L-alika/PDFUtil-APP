package com.pdfutil.pdf.dao;

import com.alibaba.fastjson.JSON;
import com.pdfutil.pdf.domain.DocFolder;
import com.pdfutil.pdf.utils.CoalescingJsonPersister;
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
import java.util.stream.Collectors;

/**
 * 目录文件夹 DAO 数据访问层
 * 支持 PostgreSQL 与本地 JSON 双轨运行（开发/单机无缝降级）
 *
 * @author Alika
 */
@Repository
public class DocFolderDao {

    private static final Logger log = LoggerFactory.getLogger(DocFolderDao.class);

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    private final Map<String, DocFolder> localCache = new ConcurrentHashMap<>();
    private File storageFile;
    private CoalescingJsonPersister persister;

    @PostConstruct
    public void init() {
        try {
            File dir = new File(dataDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            storageFile = new File(dir, "doc_folders.json");
            persister = new CoalescingJsonPersister(storageFile.toPath(),
                    () -> new ArrayList<>(localCache.values()));
            if (storageFile.exists()) {
                String json = Files.readString(storageFile.toPath(), StandardCharsets.UTF_8);
                List<DocFolder> list = JSON.parseArray(json, DocFolder.class);
                if (list != null) {
                    for (DocFolder f : list) {
                        if (f != null && f.getId() != null) {
                            localCache.put(f.getId(), f);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("加载本地目录文件夹缓存失败: {}", e.getMessage());
        }
    }

    /** 合并落盘（见 CoalescingJsonPersister）。 */
    private void persistLocal() {
        if (persister != null) persister.markDirty();
    }

    @PreDestroy
    public void shutdown() {
        if (persister != null) persister.flushNow();
    }

    public List<DocFolder> listAll() {
        if (jdbcTemplate != null) {
            try {
                String sql = "SELECT * FROM doc_folder ORDER BY create_time ASC";
                return jdbcTemplate.query(sql, new BeanPropertyRowMapper<>(DocFolder.class));
            } catch (Exception ignored) {
                // 若表未建立则回退至本地存储
            }
        }
        return localCache.values().stream()
                .sorted(Comparator.comparing(DocFolder::getCreateTime, Comparator.nullsLast(Date::compareTo)))
                .collect(Collectors.toList());
    }

    public int insert(DocFolder folder) {
        if (folder.getId() == null) {
            folder.setId(UUID.randomUUID().toString().replace("-", ""));
        }
        Date now = new Date();
        folder.setCreateTime(now);
        folder.setUpdateTime(now);

        localCache.put(folder.getId(), folder);
        persistLocal();

        if (jdbcTemplate != null) {
            try {
                String sql = "INSERT INTO doc_folder (id, name, parent_id, create_by, create_time, update_time) VALUES (?, ?, ?, ?, ?, ?)";
                return jdbcTemplate.update(sql, folder.getId(), folder.getName(), folder.getParentId(), folder.getCreateBy(), folder.getCreateTime(), folder.getUpdateTime());
            } catch (Exception ignored) {
            }
        }
        return 1;
    }

    public int update(DocFolder folder) {
        if (folder == null || folder.getId() == null) {
            return 0;
        }
        folder.setUpdateTime(new Date());
        localCache.put(folder.getId(), folder);
        persistLocal();

        if (jdbcTemplate != null) {
            try {
                String sql = "UPDATE doc_folder SET name = ?, parent_id = ?, update_time = ? WHERE id = ?";
                return jdbcTemplate.update(sql, folder.getName(), folder.getParentId(), folder.getUpdateTime(), folder.getId());
            } catch (Exception ignored) {
            }
        }
        return 1;
    }

    public int delete(String id) {
        if (id == null) {
            return 0;
        }
        Set<String> toDeleteIds = new HashSet<>();
        collectDescendantIds(id, toDeleteIds);
        toDeleteIds.add(id);

        for (String delId : toDeleteIds) {
            localCache.remove(delId);
        }
        // 删除强制落盘，避免崩溃后已删目录复活
        if (persister != null) {
            persister.markDirty();
            persister.flushNow();
        }

        if (jdbcTemplate != null) {
            try {
                for (String delId : toDeleteIds) {
                    jdbcTemplate.update("DELETE FROM doc_folder WHERE id = ?", delId);
                }
            } catch (Exception ignored) {
            }
        }
        return toDeleteIds.size();
    }

    /**
     * 收集全部后代目录 id：先建 parentId -> 子 id 索引再迭代遍历，
     * O(F) 替代原递归逐层全表扫描 O(F^2)，且深目录树不再递归爆栈。
     */
    private void collectDescendantIds(String parentId, Set<String> result) {
        Map<String, List<String>> children = new HashMap<>();
        for (DocFolder f : localCache.values()) {
            if (f.getParentId() != null) {
                children.computeIfAbsent(f.getParentId(), k -> new ArrayList<>()).add(f.getId());
            }
        }
        Deque<String> stack = new ArrayDeque<>(
                children.getOrDefault(parentId, Collections.emptyList()));
        while (!stack.isEmpty()) {
            String current = stack.pop();
            if (result.add(current)) {
                stack.addAll(children.getOrDefault(current, Collections.emptyList()));
            }
        }
    }

    public DocFolder findById(String id) {
        if (jdbcTemplate != null) {
            try {
                return jdbcTemplate.queryForObject("SELECT * FROM doc_folder WHERE id = ?", new BeanPropertyRowMapper<>(DocFolder.class), id);
            } catch (Exception ignored) {
            }
        }
        return localCache.get(id);
    }
}
