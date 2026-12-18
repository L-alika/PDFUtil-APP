package com.pdfutil.pdf.classify;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pdfutil.pdf.classify.ClassifyModels.*;
import com.pdfutil.pdf.dao.DocFolderDao;
import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.dao.DocPageDao;
import com.pdfutil.pdf.domain.DocFolder;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.domain.DocPage;
import com.pdfutil.pdf.metadata.MetadataModels;
import com.pdfutil.pdf.metadata.MetadataService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * 智能分类规则引擎（不接外部 AI）。
 *
 * 命中多条规则时：优先级最高（数字最小）的一条决定文件夹/元数据模板/保管期限/密级/门类，
 * 标签从全部命中规则合并。试运行（dry-run）只预览不执行；执行记录原文件夹/标签/元数据，
 * 可整批回滚。存储：数据目录 classify.json（规则+最近执行记录，原子写）。
 */
@Service
public class ClassifyService {
    private static final Logger log = LoggerFactory.getLogger(ClassifyService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> COND_TYPES = new HashSet<>(Arrays.asList(
            "FILENAME_CONTAINS", "FILENAME_REGEX", "EXTENSION", "CONTENT_KEYWORD",
            "METADATA_EQUALS", "METADATA_CONTAINS", "PAGE_COUNT_RANGE"));
    private static final Set<String> RETENTIONS = new HashSet<>(Arrays.asList("永久", "定期30年", "定期10年"));
    private static final Set<String> SECURITY = new HashSet<>(Arrays.asList("公开", "内部", "秘密", "机密"));
    private static final int MAX_RUNS_KEPT = 50;
    private static final int MAX_CONTENT_CHARS = 200_000;

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    @Autowired private DocInfoDao docInfoDao;
    @Autowired private DocFolderDao docFolderDao;
    @Autowired private DocPageDao docPageDao;
    @Autowired(required = false) private MetadataService metadataService;

    private final Object lock = new Object();
    /** 执行/回滚串行化，防并发双跑重复移动与记录互相覆盖 */
    private final Object runLock = new Object();
    private List<Rule> rules = new ArrayList<>();
    private List<RunRecord> runs = new ArrayList<>();

    public static class Store {
        public List<Rule> rules = new ArrayList<>();
        public List<RunRecord> runs = new ArrayList<>();
    }

    @PostConstruct
    public void init() {
        synchronized (lock) {
            try {
                File f = storeFile();
                if (f.exists()) {
                    Store s = MAPPER.readValue(Files.readString(f.toPath(), StandardCharsets.UTF_8), Store.class);
                    if (s != null) {
                        rules = s.rules == null ? new ArrayList<>() : s.rules;
                        runs = s.runs == null ? new ArrayList<>() : s.runs;
                    }
                }
            } catch (Exception e) {
                log.warn("加载智能分类规则失败（按空规则启动）: {}", e.getMessage());
            }
        }
    }

    private File storeFile() {
        File dir = new File(dataDir);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "classify.json");
    }

    private void persist() {
        try {
            Store s = new Store();
            s.rules = rules;
            s.runs = runs.size() > MAX_RUNS_KEPT ? new ArrayList<>(runs.subList(0, MAX_RUNS_KEPT)) : runs;
            Path target = storeFile().toPath();
            Path tmp = target.resolveSibling("classify.json.tmp");
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.error("持久化智能分类规则失败: {}", e.getMessage());
        }
    }

    // ---------- 规则 CRUD ----------

    public List<Rule> listRules() {
        synchronized (lock) {
            List<Rule> out = new ArrayList<>(rules);
            out.sort(Comparator.comparingInt((Rule r) -> r.priority).thenComparingLong(r -> r.createdAt));
            return out;
        }
    }

    public Rule saveRule(Rule in) {
        validateRule(in);
        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (in.id == null || in.id.trim().isEmpty()) {
                in.id = UUID.randomUUID().toString();
                in.createdAt = now;
                rules.add(in);
            } else {
                boolean found = false;
                for (int i = 0; i < rules.size(); i++) {
                    if (rules.get(i).id.equals(in.id)) {
                        in.createdAt = rules.get(i).createdAt;
                        rules.set(i, in);
                        found = true;
                        break;
                    }
                }
                if (!found) { in.createdAt = now; rules.add(in); }
            }
            in.updatedAt = now;
            persist();
            return in;
        }
    }

    public void deleteRule(String id) {
        synchronized (lock) {
            if (!rules.removeIf(r -> r.id.equals(id)))
                throw new IllegalArgumentException("规则不存在: " + id);
            persist();
        }
    }

    void validateRule(Rule r) {
        if (r == null || r.name == null || r.name.trim().isEmpty())
            throw new IllegalArgumentException("规则名称不能为空");
        r.name = r.name.trim();
        if (r.matchMode == null || (!"ALL".equals(r.matchMode) && !"ANY".equals(r.matchMode)))
            throw new IllegalArgumentException("matchMode 只能是 ALL 或 ANY");
        if (r.conditions == null || r.conditions.isEmpty())
            throw new IllegalArgumentException("规则至少要有一个条件（空条件会命中全部文档，已禁止）");
        if (r.conditions.size() > 20) throw new IllegalArgumentException("单条规则条件最多 20 个");
        for (Condition c : r.conditions) validateCondition(c);
        if (r.action == null) throw new IllegalArgumentException("规则动作不能为空");
        Action a = r.action;
        boolean hasAction = notEmpty(a.folderId) || notEmpty(a.targetFolderName) || notEmpty(a.templateId)
                || notEmpty(a.tags) || notEmpty(a.category) || notEmpty(a.retention) || notEmpty(a.securityLevel)
                || (a.metadataValues != null && !a.metadataValues.isEmpty());
        if (!hasAction) throw new IllegalArgumentException("规则至少要有一个动作（文件夹/模板/标签/门类/期限/密级）");
        if (notEmpty(a.retention) && !RETENTIONS.contains(a.retention.trim()))
            throw new IllegalArgumentException("保管期限只能是 永久/定期30年/定期10年");
        if (notEmpty(a.securityLevel) && !SECURITY.contains(a.securityLevel.trim()))
            throw new IllegalArgumentException("密级只能是 公开/内部/秘密/机密");
        if (notEmpty(a.folderId) && !"0".equals(a.folderId.trim())
                && docFolderDao.findById(a.folderId.trim()) == null)
            throw new IllegalArgumentException("目标文件夹不存在: " + a.folderId);
        if (notEmpty(a.templateId) && metadataService != null
                && metadataService.getTemplate(a.templateId.trim()) == null)
            throw new IllegalArgumentException("元数据模板不存在: " + a.templateId);
        if (a.metadataValues != null && a.metadataValues.size() > 50)
            throw new IllegalArgumentException("元数据填值最多 50 个字段");
    }

    static void validateCondition(Condition c) {
        if (c == null || c.type == null || !COND_TYPES.contains(c.type))
            throw new IllegalArgumentException("条件类型不合法: " + (c == null ? null : c.type));
        switch (c.type) {
            case "PAGE_COUNT_RANGE":
                if (c.minPages == null && c.maxPages == null)
                    throw new IllegalArgumentException("页数范围至少填最小或最大页数");
                if (c.minPages != null && c.minPages < 0) throw new IllegalArgumentException("最小页数不能为负");
                if (c.maxPages != null && c.maxPages < 0) throw new IllegalArgumentException("最大页数不能为负");
                if (c.minPages != null && c.maxPages != null && c.minPages > c.maxPages)
                    throw new IllegalArgumentException("最小页数不能大于最大页数");
                break;
            case "METADATA_EQUALS":
            case "METADATA_CONTAINS":
                if (!notEmpty(c.fieldKey)) throw new IllegalArgumentException("元数据条件必须填字段 key");
                if (!notEmpty(c.value)) throw new IllegalArgumentException("元数据条件值不能为空");
                break;
            case "FILENAME_REGEX":
                if (!notEmpty(c.value)) throw new IllegalArgumentException("正则不能为空");
                if (c.value.length() > 500) throw new IllegalArgumentException("正则最长 500 字符");
                try {
                    Pattern.compile(c.value);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("正则不合法: " + e.getDescription());
                }
                break;
            default:
                if (!notEmpty(c.value)) throw new IllegalArgumentException("条件值不能为空: " + c.type);
        }
        if (c.value != null && c.value.length() > 500)
            throw new IllegalArgumentException("条件值最长 500 字符");
    }

    private static boolean notEmpty(String s) { return s != null && !s.trim().isEmpty(); }

    // ---------- 匹配 ----------

    /** 纯匹配逻辑（便于等价脚本验证）：content/metadata 可为 null 表示未加载。 */
    static boolean matches(Rule rule, DocInfo doc, Map<String, String> metadata, String content) {
        List<Boolean> results = new ArrayList<>();
        for (Condition c : rule.conditions) results.add(matchCondition(c, doc, metadata, content));
        if ("ANY".equals(rule.matchMode)) return results.stream().anyMatch(Boolean::booleanValue);
        return results.stream().allMatch(Boolean::booleanValue);
    }

    static boolean matchCondition(Condition c, DocInfo doc, Map<String, String> metadata, String content) {
        String fileName = doc.getFileName() == null ? "" : doc.getFileName();
        switch (c.type) {
            case "FILENAME_CONTAINS":
                return fileName.toLowerCase().contains(c.value.trim().toLowerCase());
            case "FILENAME_REGEX":
                try {
                    return Pattern.compile(c.value).matcher(fileName).find();
                } catch (PatternSyntaxException e) {
                    return false;
                }
            case "EXTENSION": {
                Set<String> exts = Arrays.stream(c.value.split("[,，;；\\s]+"))
                        .map(s -> s.trim().toLowerCase().replaceFirst("^\\.", ""))
                        .filter(s -> !s.isEmpty()).collect(Collectors.toSet());
                String ext = doc.getFileExt();
                if (ext == null || ext.isEmpty()) {
                    int dot = fileName.lastIndexOf('.');
                    ext = dot >= 0 ? fileName.substring(dot + 1) : "";
                }
                return exts.contains(ext.toLowerCase().replaceFirst("^\\.", ""));
            }
            case "CONTENT_KEYWORD":
                return content != null && content.toLowerCase().contains(c.value.trim().toLowerCase());
            case "METADATA_EQUALS": {
                String v = metadata == null ? null : metadata.get(c.fieldKey.trim());
                return v != null && v.trim().equals(c.value.trim());
            }
            case "METADATA_CONTAINS": {
                String v = metadata == null ? null : metadata.get(c.fieldKey.trim());
                return v != null && v.toLowerCase().contains(c.value.trim().toLowerCase());
            }
            case "PAGE_COUNT_RANGE": {
                Integer pages = doc.getPageCount();
                if (pages == null) return false;
                if (c.minPages != null && pages < c.minPages) return false;
                return c.maxPages == null || pages <= c.maxPages;
            }
            default:
                return false;
        }
    }

    private boolean ruleNeedsContent(Rule r) {
        return r.conditions.stream().anyMatch(c -> "CONTENT_KEYWORD".equals(c.type));
    }

    private String loadContent(String docId) {
        StringBuilder sb = new StringBuilder();
        try {
            for (DocPage p : docPageDao.findByDocId(docId)) {
                if (p.getTextContent() != null) sb.append(p.getTextContent()).append('\n');
                if (sb.length() >= MAX_CONTENT_CHARS) break;
            }
        } catch (Exception e) {
            log.warn("加载文档正文失败 doc={}: {}", docId, e.getMessage());
        }
        return sb.length() > MAX_CONTENT_CHARS ? sb.substring(0, MAX_CONTENT_CHARS) : sb.toString();
    }

    // ---------- 试运行 / 执行 / 回滚 ----------

    public RunRecord dryRun(RunRequest req) {
        return run(req, true, "MANUAL", null);
    }

    public RunRecord execute(RunRequest req) {
        return run(req, false, "MANUAL", null);
    }

    /** 是否有启用的自动分类规则；调用方可在查文档库前先问，避免无规则时白扫全库。 */
    public boolean hasAutoClassifyRules() {
        synchronized (lock) {
            return rules.stream().anyMatch(r -> r.enabled && r.autoClassify);
        }
    }

    /** 新文档入库后自动分类；无命中不记记录，避免日志刷屏。 */
    public void autoClassifyDoc(String docId) {
        try {
            if (!hasAutoClassifyRules() || docId == null) return;
            RunRequest req = new RunRequest();
            req.docIds = Collections.singletonList(docId);
            RunRecord rec = run(req, false, "AUTO", Boolean.TRUE);
            if (rec.matched > 0) log.info("自动分类完成 doc={} 命中规则 {}", docId, rec.items.get(0).matchedRuleNames);
        } catch (Exception e) {
            log.warn("自动分类失败 doc={}: {}", docId, e.getMessage());
        }
    }

    /** 文件夹监控转换完成后：按输出/源文件名在文档库找唯一同名文档再自动分类（监控产物本身不是库内文档）。 */
    public void autoClassifyByFileName(String fileName) {
        if (!notEmpty(fileName)) return;
        autoClassifyByFileNames(Collections.singletonList(new String[]{fileName, null}));
    }

    /**
     * 批量版（监控一轮回收多个文件时用）：无自动规则直接返回不查库；
     * 文档库只扫一遍建词干索引，逐对解析后去重再分类。
     * 每对为 [输出文件名, 原始监控文件名]：监控规则加了文件名前后缀或改名模式时
     * 输出名与库内文档名对不上，输出名零命中时再试原始名；输出名多命中则跳过，
     * 不回退原始名，避免在同名歧义下猜错文档。
     */
    public void autoClassifyByFileNames(List<String[]> outputAndSourceNames) {
        if (outputAndSourceNames == null || outputAndSourceNames.isEmpty()) return;
        if (!hasAutoClassifyRules()) return;
        Map<String, List<DocInfo>> byStem = new HashMap<>();
        for (DocInfo d : docInfoDao.findAll())
            byStem.computeIfAbsent(stem(d.getFileName()).toLowerCase(Locale.ROOT),
                    k -> new ArrayList<>()).add(d);
        Set<String> docIds = new LinkedHashSet<>();
        for (String[] pair : outputAndSourceNames) {
            if (pair == null || pair.length == 0 || !notEmpty(pair[0])) continue;
            List<DocInfo> hits = byStem.getOrDefault(
                    stem(pair[0]).toLowerCase(Locale.ROOT), Collections.emptyList());
            if (hits.isEmpty() && pair.length > 1 && notEmpty(pair[1])
                    && !stem(pair[1]).equalsIgnoreCase(stem(pair[0]))) {
                hits = byStem.getOrDefault(
                        stem(pair[1]).toLowerCase(Locale.ROOT), Collections.emptyList());
            }
            if (hits.size() == 1) docIds.add(hits.get(0).getId());
            else if (hits.size() > 1)
                log.info("监控自动分类跳过：同名文档 {} 个 ({})", hits.size(), pair[0]);
        }
        for (String docId : docIds) autoClassifyDoc(docId);
    }

    static String stem(String name) {
        if (name == null) return "";
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private RunRecord run(RunRequest req, boolean dryRun, String trigger, Boolean autoOnly) {
        synchronized (runLock) {
            return runLocked(req, dryRun, trigger, autoOnly);
        }
    }

    private RunRecord runLocked(RunRequest req, boolean dryRun, String trigger, Boolean autoOnly) {
        final RunRequest reqFinal = req == null ? new RunRequest() : req;
        List<Rule> active;
        synchronized (lock) {
            active = rules.stream()
                    .filter(r -> r.enabled)
                    .filter(r -> autoOnly == null || r.autoClassify)
                    .filter(r -> reqFinal.ruleIds == null || reqFinal.ruleIds.isEmpty() || reqFinal.ruleIds.contains(r.id))
                    .sorted(Comparator.comparingInt((Rule r) -> r.priority).thenComparingLong(r -> r.createdAt))
                    .collect(Collectors.toList());
        }
        if (active.isEmpty()) throw new IllegalArgumentException("没有可用的启用规则");

        List<DocInfo> docs;
        if (reqFinal.docIds != null && !reqFinal.docIds.isEmpty()) {
            if (reqFinal.docIds.size() > 5000) throw new IllegalArgumentException("单次最多 5000 个文档");
            docs = new ArrayList<>();
            for (String id : reqFinal.docIds) {
                DocInfo d = docInfoDao.findById(id);
                if (d != null) docs.add(d);
            }
        } else {
            docs = docInfoDao.findAll();
            if (notEmpty(reqFinal.folderId) && !"ALL".equalsIgnoreCase(reqFinal.folderId.trim()))
                docs = docs.stream().filter(d -> reqFinal.folderId.trim().equals(d.getFolderId()))
                        .collect(Collectors.toList());
        }

        boolean needContent = active.stream().anyMatch(this::ruleNeedsContent);
        Map<String, Map<String, String>> metaByDoc = metadataService == null ? Collections.emptyMap()
                : metadataService.valuesByDocIds(docs.stream().map(DocInfo::getId).collect(Collectors.toList()));

        RunRecord rec = new RunRecord();
        rec.id = UUID.randomUUID().toString();
        rec.trigger = trigger;
        rec.dryRun = dryRun;
        rec.startedAt = System.currentTimeMillis();
        rec.scanned = docs.size();

        for (DocInfo doc : docs) {
            String content = needContent ? loadContent(doc.getId()) : null;
            Map<String, String> meta = metaByDoc.getOrDefault(doc.getId(), Collections.emptyMap());
            List<Rule> matched = active.stream()
                    .filter(r -> matches(r, doc, meta, content)).collect(Collectors.toList());
            if (matched.isEmpty()) continue;
            rec.matched++;
            RunItem item = new RunItem();
            item.docId = doc.getId();
            item.fileName = doc.getFileName();
            item.matchedRuleNames = matched.stream().map(r -> r.name).collect(Collectors.toList());
            item.effectiveRuleName = matched.get(0).name;
            item.fromFolderId = doc.getFolderId();
            item.prevTags = doc.getTags();
            item.prevCategory = doc.getCategory();
            item.prevSecurityLevel = doc.getSecurityLevel();
            if (dryRun) {
                item.toFolderId = previewTargetFolder(matched.get(0).action);
                item.appliedActions = describeActions(matched);
                rec.items.add(item);
                continue;
            }
            try {
                applyActions(doc, matched, item);
                rec.applied++;
            } catch (Exception e) {
                item.error = e.getMessage();
                rec.failed++;
                log.warn("分类执行失败 doc={}: {}", doc.getId(), e.getMessage());
            }
            rec.items.add(item);
        }
        rec.finishedAt = System.currentTimeMillis();
        rec.status = rec.failed == 0 ? "COMPLETED" : "PARTIAL";
        if (!dryRun && (rec.matched > 0 || "MANUAL".equals(trigger))) {
            synchronized (lock) {
                runs.add(0, rec);
                if (runs.size() > MAX_RUNS_KEPT) runs = new ArrayList<>(runs.subList(0, MAX_RUNS_KEPT));
                persist();
            }
        }
        return rec;
    }

    private String previewTargetFolder(Action a) {
        if (notEmpty(a.folderId)) return a.folderId.trim();
        if (notEmpty(a.targetFolderName)) return "（新建/已有文件夹：" + a.targetFolderName.trim() + "）";
        return null;
    }

    private List<String> describeActions(List<Rule> matched) {
        List<String> out = new ArrayList<>();
        Action a = matched.get(0).action;
        if (notEmpty(a.folderId) || notEmpty(a.targetFolderName))
            out.add("归入文件夹 " + previewTargetFolder(a));
        if (notEmpty(a.templateId)) out.add("套元数据模板 " + a.templateId);
        if (a.metadataValues != null && !a.metadataValues.isEmpty())
            out.add("填元数据 " + a.metadataValues.keySet());
        if (notEmpty(a.retention)) out.add("保管期限建议 " + a.retention.trim());
        if (notEmpty(a.securityLevel)) out.add("密级建议 " + a.securityLevel.trim());
        if (notEmpty(a.category)) out.add("门类 " + a.category.trim());
        Set<String> tags = collectTags(matched);
        if (!tags.isEmpty()) out.add("打标签 " + String.join(",", tags));
        return out;
    }

    private Set<String> collectTags(List<Rule> matched) {
        Set<String> tags = new LinkedHashSet<>();
        for (Rule r : matched) {
            if (notEmpty(r.action.tags))
                for (String t : r.action.tags.split("[,，]"))
                    if (!t.trim().isEmpty()) tags.add(t.trim());
        }
        return tags;
    }

    private String resolveTargetFolder(Action a) {
        if (notEmpty(a.folderId)) {
            String id = a.folderId.trim();
            if (!"0".equals(id) && docFolderDao.findById(id) == null)
                throw new IllegalArgumentException("目标文件夹不存在: " + id);
            return id;
        }
        if (notEmpty(a.targetFolderName)) {
            String name = a.targetFolderName.trim();
            for (DocFolder f : docFolderDao.listAll())
                if (name.equals(f.getName()) && "0".equals(f.getParentId())) return f.getId();
            DocFolder f = new DocFolder();
            f.setId(UUID.randomUUID().toString().replace("-", ""));
            f.setName(name);
            f.setParentId("0");
            docFolderDao.insert(f);
            return f.getId();
        }
        return null;
    }

    private void applyActions(DocInfo doc, List<Rule> matched, RunItem item) {
        Action a = matched.get(0).action;
        // 先校验与快照、后落写：模板不存在/目标文件夹被删等错误要在写元数据前暴露，
        // 否则 catch 把条目标 error 后回滚会跳过它，已写的元数据残留无法撤销。
        Map<String, String> explicit = new LinkedHashMap<>();
        if (a.metadataValues != null)
            for (Map.Entry<String, String> e : a.metadataValues.entrySet())
                if (notEmpty(e.getValue())) explicit.put(e.getKey(), e.getValue());
        if (notEmpty(a.retention)) explicit.put("retention", a.retention.trim());
        if (notEmpty(a.securityLevel)) explicit.put("securityLevel", a.securityLevel.trim());
        String templateId = notEmpty(a.templateId) ? a.templateId.trim() : null;
        if (!explicit.isEmpty() && templateId == null && metadataService != null) {
            MetadataModels.DocMetadata existing = metadataService.getRecord(doc.getId());
            templateId = existing != null ? existing.templateId : "builtin-archive";
        }
        MetadataModels.Template template = null;
        Map<String, String> toSave = null;
        if (templateId != null && metadataService != null) {
            template = metadataService.getTemplate(templateId);
            if (template == null) throw new IllegalArgumentException("元数据模板不存在: " + templateId);
            MetadataModels.DocMetadata existing = metadataService.getRecord(doc.getId());
            item.prevTemplateId = existing == null ? null : existing.templateId;
            item.prevMetadata = existing == null || existing.values == null ? null
                    : new LinkedHashMap<>(existing.values);
            // 套模板应用字段默认值（与 MetadataService.apply 一致），规则显式填值优先
            Map<String, String> metaToSet = new LinkedHashMap<>();
            for (MetadataModels.FieldDef f : template.fields)
                if (notEmpty(f.defaultValue)) metaToSet.put(f.key, f.defaultValue);
            metaToSet.putAll(explicit);
            Set<String> fieldKeys = template.fields.stream().map(f -> f.key).collect(Collectors.toSet());
            toSave = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : metaToSet.entrySet()) {
                if (!fieldKeys.contains(e.getKey())) continue;
                boolean hasExisting = existing != null && existing.values != null
                        && notEmpty(existing.values.get(e.getKey()));
                if (a.overwriteMetadata || !hasExisting) toSave.put(e.getKey(), e.getValue());
            }
        }
        // 目标文件夹也在写元数据前解析（不存在则在此抛错，尚无副作用；
        // 按名新建的文件夹即使后续失败也只是空文件夹，不污染文档数据）
        String targetFolder = resolveTargetFolder(a);
        try {
            if (template != null) {
                item.metadataTouched = true;
                // 套模板本身也要落记录（即使没有填值）
                MetadataModels.SaveRecordRequest save = new MetadataModels.SaveRecordRequest();
                save.templateId = templateId;
                save.values = toSave;
                metadataService.saveRecord(doc.getId(), save);
                item.appliedActions.add("套元数据模板 " + template.name
                        + (toSave.isEmpty() ? "" : "，填 " + toSave.keySet()));
            }
            if (targetFolder != null && !targetFolder.equals(doc.getFolderId())) {
                doc.setFolderId(targetFolder);
                item.toFolderId = targetFolder;
                item.appliedActions.add("归入文件夹 " + targetFolder);
            } else if (targetFolder != null) {
                item.toFolderId = targetFolder;
            }
            Set<String> tags = collectTags(matched);
            if (!tags.isEmpty()) {
                Set<String> merged = new LinkedHashSet<>();
                if (notEmpty(doc.getTags()))
                    for (String t : doc.getTags().split("[,，]")) if (!t.trim().isEmpty()) merged.add(t.trim());
                merged.addAll(tags);
                doc.setTags(String.join(",", merged));
                item.appliedActions.add("打标签 " + String.join(",", tags));
            }
            if (notEmpty(a.category)) {
                doc.setCategory(a.category.trim());
                item.appliedActions.add("门类 " + a.category.trim());
            }
            if (notEmpty(a.securityLevel)) {
                doc.setSecurityLevel(a.securityLevel.trim());
                item.appliedActions.add("密级建议 " + a.securityLevel.trim());
            }
            if (notEmpty(a.retention)) item.appliedActions.add("保管期限建议 " + a.retention.trim());
            docInfoDao.update(doc);
        } catch (RuntimeException e) {
            // 后段失败（如文档更新抛错）时补偿恢复已写元数据，失败条目不留半执行状态；
            // 补偿也失败则靠回滚兜底（rollbackLocked 不再跳过 metadataTouched 的 error 条目）
            if (item.metadataTouched && metadataService != null) {
                try {
                    restoreMetadata(item);
                } catch (Exception restoreError) {
                    log.warn("分类失败后恢复元数据也失败 doc={}: {}，可整批回滚兜底",
                            doc.getId(), restoreError.getMessage());
                }
            }
            doc.setFolderId(item.fromFolderId);
            doc.setTags(item.prevTags);
            doc.setCategory(item.prevCategory);
            doc.setSecurityLevel(item.prevSecurityLevel);
            throw e;
        }
    }

    /** 按执行前快照恢复元数据：原来无记录则删除，有则逐字段写回（含清空新增字段）。 */
    private void restoreMetadata(RunItem item) {
        if (item.prevTemplateId == null) {
            metadataService.deleteRecord(item.docId);
            return;
        }
        MetadataModels.Template t = metadataService.getTemplate(item.prevTemplateId);
        if (t == null) return;
        Map<String, String> restore = new LinkedHashMap<>();
        for (MetadataModels.FieldDef f : t.fields)
            restore.put(f.key, item.prevMetadata == null ? null : item.prevMetadata.get(f.key));
        MetadataModels.SaveRecordRequest save = new MetadataModels.SaveRecordRequest();
        save.templateId = item.prevTemplateId;
        save.values = restore;
        metadataService.saveRecord(item.docId, save);
    }

    public List<RunRecord> listRuns(int limit) {
        synchronized (lock) {
            int n = Math.min(Math.max(limit, 1), MAX_RUNS_KEPT);
            return new ArrayList<>(runs.subList(0, Math.min(n, runs.size())));
        }
    }

    /** 整批回滚：恢复原文件夹/标签/门类/密级/元数据。文档已删或文件夹已删的条目报错跳过。 */
    public RunRecord rollback(String runId) {
        synchronized (runLock) {
            return rollbackLocked(runId);
        }
    }

    private RunRecord rollbackLocked(String runId) {
        RunRecord rec;
        synchronized (lock) {
            rec = runs.stream().filter(r -> r.id.equals(runId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("执行记录不存在: " + runId));
        }
        if (rec.dryRun) throw new IllegalArgumentException("试运行记录无需回滚");
        int ok = 0, fail = 0;
        for (RunItem item : rec.items) {
            // 执行失败但已写过元数据的条目也要回滚（补偿恢复可能也失败了）；
            // 无副作用的失败条目无可恢复，跳过。回滚失败的条目 error 被改写，
            // metadataTouched 的可再次回滚重试。
            if (item.rolledBack || (item.error != null && !item.metadataTouched)) continue;
            try {
                DocInfo doc = docInfoDao.findById(item.docId);
                if (doc == null) throw new IllegalArgumentException("文档已删除");
                if (item.fromFolderId != null && !"0".equals(item.fromFolderId)
                        && docFolderDao.findById(item.fromFolderId) == null)
                    throw new IllegalArgumentException("原文件夹已删除，无法移回");
                doc.setFolderId(item.fromFolderId == null ? "0" : item.fromFolderId);
                doc.setTags(item.prevTags);
                doc.setCategory(item.prevCategory);
                doc.setSecurityLevel(item.prevSecurityLevel);
                docInfoDao.update(doc);
                if (item.metadataTouched && metadataService != null) restoreMetadata(item);
                item.rolledBack = true;
                ok++;
            } catch (Exception e) {
                item.error = "回滚失败: " + e.getMessage();
                fail++;
            }
        }
        synchronized (lock) {
            rec.status = fail == 0 ? "ROLLED_BACK" : "PARTIAL_ROLLBACK";
            persist();
        }
        log.info("分类回滚 run={} 成功 {} 失败 {}", runId, ok, fail);
        return rec;
    }
}
