package com.pdfutil.pdf.metadata;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.metadata.MetadataModels.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 档案元数据模板与批量著录。
 * 存储：数据目录 metadata-templates.json / doc-metadata.json（原子写，与 tasks.json 一致）。
 * 元数据按 docId 关联保存，不改 doc_info 表结构；文档列表/详情由控制器附带返回。
 */
@Service
public class MetadataService {
    private static final Logger log = LoggerFactory.getLogger(MetadataService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList("TEXT", "DATE", "ENUM", "NUMBER"));
    private static final Pattern KEY_RE = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern EXTRACT_PLACEHOLDER =
            Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)}");
    // DateTimeFormatter 线程安全且构建昂贵：批量校验时逐条 ofPattern 是纯浪费
    private static final List<DateTimeFormatter> DATE_FORMATTERS = Arrays.asList(
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu/MM/dd").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT));
    // 档号提取模式编译缓存：apply() 对每篇文档用同一模式调用 extract，
    // 此前每篇都重新编译两条正则。模式来自模板配置，数量有限；超限清空防膨胀。
    private static final Map<String, CompiledExtract> EXTRACT_CACHE = new ConcurrentHashMap<>();

    private static final class CompiledExtract {
        final Pattern pattern;
        final List<String> keys;

        CompiledExtract(Pattern pattern, List<String> keys) {
            this.pattern = pattern;
            this.keys = keys;
        }
    }

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    @Autowired
    private DocInfoDao docInfoDao;

    private final Object lock = new Object();
    private List<Template> templates = new ArrayList<>();
    private Map<String, DocMetadata> records = new LinkedHashMap<>();

    @PostConstruct
    public void init() {
        synchronized (lock) {
            templates = readList("metadata-templates.json", new TypeReference<List<Template>>() {});
            records = readMap("doc-metadata.json");
            if (templates.isEmpty()) {
                templates.add(builtinTemplate());
                persistTemplates();
            }
        }
    }

    public static Template builtinTemplate() {
        Template t = new Template();
        t.id = "builtin-archive";
        t.name = "档案常用模板";
        t.description = "按档案行业惯例的文书档案著录字段，可复制后增删改";
        t.builtin = true;
        t.fields.add(new FieldDef("title", "题名", "TEXT", true, null));
        t.fields.add(new FieldDef("danghao", "档号", "TEXT", true, null));
        t.fields.add(new FieldDef("quanzongHao", "全宗号", "TEXT", false, null));
        t.fields.add(new FieldDef("muluHao", "目录号", "TEXT", false, null));
        t.fields.add(new FieldDef("anjuanHao", "案卷号", "TEXT", false, null));
        t.fields.add(new FieldDef("jianHao", "件号", "TEXT", false, null));
        t.fields.add(new FieldDef("responsible", "责任者", "TEXT", false, null));
        t.fields.add(new FieldDef("docDate", "成文日期", "DATE", false, null));
        t.fields.add(new FieldDef("retention", "保管期限", "ENUM", true, "定期30年", "永久", "定期30年", "定期10年"));
        t.fields.add(new FieldDef("securityLevel", "密级", "ENUM", false, "公开", "公开", "内部", "秘密", "机密"));
        t.fields.add(new FieldDef("pageCount", "页数", "NUMBER", false, null));
        t.fields.add(new FieldDef("remark", "备注", "TEXT", false, null));
        return t;
    }

    // ---------- 模板 CRUD ----------

    public List<Template> listTemplates() {
        synchronized (lock) { return deepCopyTemplates(); }
    }

    public Template getTemplate(String id) {
        synchronized (lock) {
            for (Template t : templates) if (t.id.equals(id)) return copy(t);
            return null;
        }
    }

    public Template saveTemplate(Template in) {
        validateTemplate(in);
        synchronized (lock) {
            if (in.id == null || in.id.trim().isEmpty()) {
                in.id = UUID.randomUUID().toString();
                in.builtin = false;
                templates.add(copy(in));
            } else {
                boolean found = false;
                for (int i = 0; i < templates.size(); i++) {
                    if (templates.get(i).id.equals(in.id)) {
                        in.builtin = templates.get(i).builtin;
                        templates.set(i, copy(in));
                        found = true;
                        break;
                    }
                }
                if (!found) { in.builtin = false; templates.add(copy(in)); }
            }
            persistTemplates();
            return copy(in);
        }
    }

    public void deleteTemplate(String id) {
        synchronized (lock) {
            Template t = null;
            for (Template x : templates) if (x.id.equals(id)) t = x;
            if (t == null) throw new IllegalArgumentException("模板不存在: " + id);
            if (t.builtin) throw new IllegalArgumentException("内置模板不能删除，可复制后修改");
            templates.remove(t);
            persistTemplates();
        }
    }

    static void validateTemplate(Template t) {
        if (t == null || t.name == null || t.name.trim().isEmpty())
            throw new IllegalArgumentException("模板名称不能为空");
        if (t.fields == null || t.fields.isEmpty())
            throw new IllegalArgumentException("模板至少要有一个字段");
        Set<String> keys = new HashSet<>(), labels = new HashSet<>();
        for (FieldDef f : t.fields) {
            if (f.key == null || !KEY_RE.matcher(f.key).matches())
                throw new IllegalArgumentException("字段 key 不合法（字母开头，字母/数字/下划线）: " + f.key);
            if (!keys.add(f.key)) throw new IllegalArgumentException("字段 key 重名: " + f.key);
            if (f.label == null || f.label.trim().isEmpty())
                throw new IllegalArgumentException("字段名不能为空: " + f.key);
            if (!labels.add(f.label.trim())) throw new IllegalArgumentException("字段名重名: " + f.label);
            if (f.type == null || !TYPES.contains(f.type))
                throw new IllegalArgumentException("字段类型不合法（TEXT/DATE/ENUM/NUMBER）: " + f.label);
            if ("ENUM".equals(f.type)) {
                if (f.options == null || f.options.isEmpty())
                    throw new IllegalArgumentException("枚举字段必须有选项: " + f.label);
                if (f.defaultValue != null && !f.defaultValue.isEmpty() && !f.options.contains(f.defaultValue))
                    throw new IllegalArgumentException("默认值不在枚举选项内: " + f.label);
            }
            if (f.defaultValue != null && !f.defaultValue.isEmpty()) {
                String err = checkValue(f, f.defaultValue);
                if (err != null) throw new IllegalArgumentException("默认值不合法（" + f.label + "）: " + err);
            }
        }
    }

    // ---------- 著录记录 ----------

    public DocMetadata getRecord(String docId) {
        synchronized (lock) {
            DocMetadata r = records.get(docId);
            return r == null ? null : copy(r);
        }
    }

    public Map<String, Map<String, String>> valuesByDocIds(Collection<String> docIds) {
        synchronized (lock) {
            Map<String, Map<String, String>> out = new HashMap<>();
            for (String id : docIds) {
                DocMetadata r = records.get(id);
                if (r != null) out.put(id, new LinkedHashMap<>(r.values));
            }
            return out;
        }
    }

    public List<DocMetadata> listRecords(String templateId) {
        Set<String> existing = existingDocIds();
        synchronized (lock) {
            List<DocMetadata> out = new ArrayList<>();
            for (DocMetadata r : records.values())
                // 已删文档的残留记录不进列表/目录导出
                if (existing.contains(r.docId)
                        && (templateId == null || templateId.equals(r.templateId))) out.add(copy(r));
            return out;
        }
    }

    /** 文档删除时清理其元数据记录，避免残留。 */
    public void deleteRecord(String docId) {
        synchronized (lock) {
            if (records.remove(docId) != null) persistRecords();
        }
    }

    private Set<String> existingDocIds() {
        // 不走 findList 分页：超过上限的旧文档会被误判已删，元数据在列表/导出中静默丢失
        return docInfoDao.findAllIds();
    }

    public DocMetadata saveRecord(String docId, SaveRecordRequest req) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) throw new IllegalArgumentException("文档不存在: " + docId);
        Template t = requireTemplate(req.templateId);
        synchronized (lock) {
            DocMetadata r = records.getOrDefault(docId, newRecord(doc, t.id));
            r.templateId = t.id;
            r.fileName = doc.getFileName();
            if (req.values != null) {
                for (FieldDef f : t.fields) {
                    if (req.values.containsKey(f.key)) {
                        String v = trim(req.values.get(f.key));
                        if (v == null) r.values.remove(f.key); else r.values.put(f.key, v);
                    }
                }
            }
            r.updatedAt = now();
            records.put(docId, r);
            persistRecords();
            return copy(r);
        }
    }

    /** 批量套用：默认值 < 公共字段 < 档号提取；overwrite=false 时已有值不覆盖。 */
    public Map<String, Object> apply(ApplyRequest req) {
        Template t = requireTemplate(req.templateId);
        List<DocInfo> docs = resolveDocs(req);
        if (docs.isEmpty()) throw new IllegalArgumentException("没有选中文档");
        int applied = 0;
        List<String> skipped = new ArrayList<>();
        synchronized (lock) {
            for (DocInfo doc : docs) {
                DocMetadata r = records.getOrDefault(doc.getId(), newRecord(doc, t.id));
                r.templateId = t.id;
                r.fileName = doc.getFileName();
                Map<String, String> incoming = new LinkedHashMap<>();
                for (FieldDef f : t.fields)
                    if (f.defaultValue != null && !f.defaultValue.isEmpty()) incoming.put(f.key, f.defaultValue);
                if (req.commonValues != null)
                    for (FieldDef f : t.fields) {
                        String v = trim(req.commonValues.get(f.key));
                        if (v != null) incoming.put(f.key, v);
                    }
                // 文档已有结构化信息作兜底
                if (doc.getArchiveCode() != null && !doc.getArchiveCode().trim().isEmpty())
                    incoming.putIfAbsent("danghao", doc.getArchiveCode().trim());
                if (doc.getPageCount() != null)
                    incoming.putIfAbsent("pageCount", String.valueOf(doc.getPageCount()));
                if (req.extractPattern != null && !req.extractPattern.trim().isEmpty()) {
                    String source = doc.getArchiveCode() != null && !doc.getArchiveCode().trim().isEmpty()
                            ? doc.getArchiveCode().trim() : stem(doc.getFileName());
                    Map<String, String> extracted = extract(source, req.extractPattern.trim());
                    if (extracted.isEmpty()) skipped.add(doc.getFileName() + "（档号提取未匹配）");
                    incoming.putAll(extracted);
                }
                for (Map.Entry<String, String> e : incoming.entrySet()) {
                    if (req.overwrite || !r.values.containsKey(e.getKey()))
                        r.values.put(e.getKey(), e.getValue());
                }
                r.updatedAt = now();
                records.put(doc.getId(), r);
                applied++;
            }
            persistRecords();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("applied", applied);
        out.put("skipped", skipped);
        out.put("issues", validate(t.id, docs.stream().map(DocInfo::getId).collect(Collectors.toList())));
        return out;
    }

    /** 档号提取：模式 {key} 占位、其余为字面分隔符，如 {quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}。 */
    public static Map<String, String> extract(String source, String pattern) {
        Map<String, String> out = new LinkedHashMap<>();
        if (source == null || pattern == null) return out;
        CompiledExtract compiled = EXTRACT_CACHE.get(pattern);
        if (compiled == null) {
            Matcher pm = EXTRACT_PLACEHOLDER.matcher(pattern);
            StringBuilder regex = new StringBuilder("^");
            List<String> keys = new ArrayList<>();
            int last = 0;
            while (pm.find()) {
                regex.append(Pattern.quote(pattern.substring(last, pm.start())));
                regex.append("(.+?)");
                keys.add(pm.group(1));
                last = pm.end();
            }
            regex.append(Pattern.quote(pattern.substring(last))).append("$");
            compiled = new CompiledExtract(
                    keys.isEmpty() ? null : Pattern.compile(regex.toString()), keys);
            if (EXTRACT_CACHE.size() > 128) EXTRACT_CACHE.clear();
            EXTRACT_CACHE.put(pattern, compiled);
        }
        if (compiled.keys.isEmpty()) return out;
        Matcher m = compiled.pattern.matcher(source.trim());
        if (!m.matches()) return out;
        for (int i = 0; i < compiled.keys.size(); i++)
            out.put(compiled.keys.get(i), m.group(i + 1).trim());
        // 档号整体回填（模式提取成功时源串即档号）
        out.putIfAbsent("danghao", source.trim());
        return out;
    }

    // ---------- 校验 ----------

    public List<Issue> validate(String templateId, List<String> docIds) {
        Template t = requireTemplate(templateId);
        Set<String> existing = existingDocIds();
        synchronized (lock) {
            List<DocMetadata> targets = new ArrayList<>();
            if (docIds == null || docIds.isEmpty()) {
                for (DocMetadata r : records.values())
                    if (existing.contains(r.docId) && t.id.equals(r.templateId)) targets.add(r);
            } else {
                for (String id : docIds) {
                    DocMetadata r = records.get(id);
                    if (r != null) targets.add(r);
                    else {
                        DocInfo doc = docInfoDao.findById(id);
                        targets.add(newRecord(doc, t.id));
                    }
                }
            }
            // 档号重复：在全部记录范围内查
            Map<String, List<String>> byDanghao = new HashMap<>();
            for (DocMetadata r : records.values()) {
                if (!existing.contains(r.docId)) continue;
                String dh = trim(r.values.get("danghao"));
                if (dh != null) byDanghao.computeIfAbsent(dh, k -> new ArrayList<>()).add(r.docId);
            }
            List<Issue> issues = new ArrayList<>();
            for (DocMetadata r : targets) {
                for (FieldDef f : t.fields) {
                    String v = trim(r.values.get(f.key));
                    if (v == null) {
                        if (f.required) issues.add(new Issue(r.docId, r.fileName, f.key, f.label, "必填缺失"));
                        continue;
                    }
                    String err = checkValue(f, v);
                    if (err != null) issues.add(new Issue(r.docId, r.fileName, f.key, f.label, err));
                }
                String dh = trim(r.values.get("danghao"));
                if (dh != null && byDanghao.getOrDefault(dh, Collections.emptyList()).size() > 1)
                    issues.add(new Issue(r.docId, r.fileName, "danghao", "档号", "档号重复: " + dh));
            }
            return issues;
        }
    }

    static String checkValue(FieldDef f, String v) {
        switch (f.type) {
            case "DATE":
                return parseDate(v) == null ? "日期格式应为 yyyy-MM-dd: " + v : null;
            case "NUMBER":
                try {
                    // parseDouble 接受 NaN/Infinity 字面量，元数据数字必须有限
                    return Double.isFinite(Double.parseDouble(v)) ? null : "不是数字: " + v;
                } catch (NumberFormatException e) { return "不是数字: " + v; }
            case "ENUM":
                return f.options != null && f.options.contains(v) ? null : "不在枚举选项内: " + v;
            default:
                return null;
        }
    }

    static LocalDate parseDate(String v) {
        // STRICT + uuuu（yyyy 是 year-of-era，严格模式下无 era 会解析失败）：
        // 2024-02-31 等不可能日期直接报错，不再被 SMART 规范化放行
        for (DateTimeFormatter formatter : DATE_FORMATTERS) {
            try {
                return LocalDate.parse(v, formatter);
            } catch (Exception ignored) {}
        }
        return null;
    }

    // ---------- 导出 / 导入 ----------

    public byte[] exportXlsx(String templateId) throws IOException {
        Template t = requireTemplate(templateId);
        List<DocMetadata> rows = listRecords(t.id);
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("档案目录");
            Row head = sheet.createRow(0);
            head.createCell(0).setCellValue("文件名");
            head.createCell(1).setCellValue("文档ID");
            for (int i = 0; i < t.fields.size(); i++)
                head.createCell(i + 2).setCellValue(t.fields.get(i).label);
            int r = 1;
            for (DocMetadata rec : rows) {
                Row row = sheet.createRow(r++);
                row.createCell(0).setCellValue(rec.fileName == null ? "" : rec.fileName);
                row.createCell(1).setCellValue(rec.docId);
                for (int i = 0; i < t.fields.size(); i++) {
                    String v = rec.values.get(t.fields.get(i).key);
                    // 字符串单元格，Excel 不会当公式执行
                    row.createCell(i + 2).setCellValue(v == null ? "" : v);
                }
            }
            wb.write(bos);
            return bos.toByteArray();
        }
    }

    public byte[] exportCsv(String templateId) {
        Template t = requireTemplate(templateId);
        List<DocMetadata> rows = listRecords(t.id);
        StringBuilder sb = new StringBuilder("\uFEFF");
        List<String> head = new ArrayList<>(Arrays.asList("文件名", "文档ID"));
        for (FieldDef f : t.fields) head.add(f.label);
        sb.append(joinCsv(head)).append("\r\n");
        for (DocMetadata rec : rows) {
            List<String> cells = new ArrayList<>();
            cells.add(rec.fileName == null ? "" : rec.fileName);
            cells.add(rec.docId);
            for (FieldDef f : t.fields) cells.add(rec.values.getOrDefault(f.key, ""));
            sb.append(joinCsv(cells)).append("\r\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String joinCsv(List<String> cells) {
        return cells.stream().map(MetadataService::csvCell).collect(Collectors.joining(","));
    }

    /** 防公式注入：去前导空白后以 = + - @ 开头（或制表/回车开头）前置单引号。 */
    static String csvCell(String v) {
        if (v == null) v = "";
        String stripped = v.replaceFirst("^[ \\t\\r\\n]+", "");
        if (!stripped.isEmpty() && "=+-@\t\r".indexOf(stripped.charAt(0)) >= 0) v = "'" + v;
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    /** 导入 Excel/CSV 回填：优先按导出的文档ID匹配，其次唯一档号/文件名；歧义跳过并报告。列名认字段 label 或 key。 */
    public Map<String, Object> importCatalog(String templateId, String fileName, InputStream in) throws IOException {
        Template t = requireTemplate(templateId);
        List<List<String>> table = fileName != null && fileName.toLowerCase().endsWith(".csv")
                ? parseCsv(new String(readAll(in), StandardCharsets.UTF_8))
                : parseXlsx(in);
        if (table.isEmpty()) throw new IllegalArgumentException("导入文件为空");
        List<String> header = table.get(0);
        Map<Integer, String> colField = new HashMap<>();
        int fileNameCol = -1, docIdCol = -1;
        for (int i = 0; i < header.size(); i++) {
            String h = header.get(i) == null ? "" : header.get(i).trim();
            if (h.equals("文件名")) { fileNameCol = i; continue; }
            if (h.equals("文档ID") || h.equals("docId")) { docIdCol = i; continue; }
            for (FieldDef f : t.fields)
                if (h.equals(f.label) || h.equals(f.key)) colField.put(i, f.key);
        }
        if (colField.isEmpty())
            throw new IllegalArgumentException("导入文件列与模板字段不匹配，未识别到任何字段列（表头应为模板字段名）");

        List<DocInfo> allDocs = docInfoDao.findAll();
        Map<String, DocInfo> byId = new HashMap<>();
        Map<String, List<DocInfo>> byFileName = new HashMap<>(), byArchive = new HashMap<>();
        for (DocInfo d : allDocs) {
            if (d.getId() != null) byId.put(d.getId(), d);
            if (d.getFileName() != null)
                byFileName.computeIfAbsent(d.getFileName(), k -> new ArrayList<>()).add(d);
            if (d.getArchiveCode() != null && !d.getArchiveCode().trim().isEmpty())
                byArchive.computeIfAbsent(d.getArchiveCode().trim(), k -> new ArrayList<>()).add(d);
        }
        int matched = 0;
        List<String> unmatched = new ArrayList<>();
        synchronized (lock) {
            // 已有著录的档号也可匹配（仅现存文档；同档号多条视为歧义）
            Map<String, List<String>> docIdsByDanghao = new HashMap<>();
            for (DocMetadata r : records.values()) {
                if (!byId.containsKey(r.docId)) continue;
                String dh = trim(r.values.get("danghao"));
                if (dh != null) docIdsByDanghao.computeIfAbsent(dh, k -> new ArrayList<>()).add(r.docId);
            }
            for (int r = 1; r < table.size(); r++) {
                List<String> row = table.get(r);
                Map<String, String> vals = new LinkedHashMap<>();
                for (Map.Entry<Integer, String> e : colField.entrySet()) {
                    String v = e.getKey() < row.size() ? trim(row.get(e.getKey())) : null;
                    if (v != null) vals.put(e.getValue(), v);
                }
                if (vals.isEmpty()) continue;
                String dh = vals.get("danghao");
                String rowDocId = docIdCol >= 0 && docIdCol < row.size() ? trim(row.get(docIdCol)) : null;
                String rowFileName = fileNameCol >= 0 && fileNameCol < row.size()
                        ? trim(row.get(fileNameCol)) : null;
                DocInfo doc = null;
                String ambiguous = null;
                if (rowDocId != null) {
                    // 导出文件带文档ID 时优先按 ID 精确匹配；ID 不存在不退回猜测，避免写错文档
                    doc = byId.get(rowDocId);
                    if (doc == null) {
                        unmatched.add("第" + (r + 1) + "行（文档ID=" + rowDocId + "）未匹配到文档，已跳过");
                        continue;
                    }
                } else if (dh != null && byArchive.containsKey(dh)) {
                    List<DocInfo> cands = byArchive.get(dh);
                    if (cands.size() == 1) doc = cands.get(0);
                    else ambiguous = "档号 " + dh + " 对应 " + cands.size() + " 个文档";
                } else if (rowFileName != null && byFileName.containsKey(rowFileName)) {
                    List<DocInfo> cands = byFileName.get(rowFileName);
                    if (cands.size() == 1) doc = cands.get(0);
                    else ambiguous = "文件名 " + rowFileName + " 对应 " + cands.size() + " 个文档";
                }
                String docId = doc != null ? doc.getId() : null;
                if (docId == null && ambiguous == null && dh != null) {
                    List<String> cands = docIdsByDanghao.getOrDefault(dh, Collections.emptyList());
                    if (cands.size() == 1) { docId = cands.get(0); doc = byId.get(docId); }
                    else if (cands.size() > 1) ambiguous = "档号 " + dh + " 已著录于 " + cands.size() + " 个文档";
                }
                if (docId == null) {
                    unmatched.add(ambiguous != null
                            ? "第" + (r + 1) + "行匹配歧义（" + ambiguous + "），已跳过，请补文档ID列后重导"
                            : "第" + (r + 1) + "行（档号=" + dh + "）未匹配到文档");
                    continue;
                }
                DocMetadata rec = records.get(docId);
                if (rec == null) {
                    rec = new DocMetadata();
                    rec.docId = docId;
                    rec.fileName = doc != null ? doc.getFileName() : null;
                }
                rec.templateId = t.id;
                rec.values.putAll(vals);
                rec.updatedAt = now();
                records.put(docId, rec);
                matched++;
            }
            persistRecords();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched);
        out.put("unmatched", unmatched);
        out.put("issues", validate(t.id, null));
        return out;
    }

    static List<List<String>> parseXlsx(InputStream in) throws IOException {
        List<List<String>> table = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            for (Row row : sheet) {
                List<String> cells = new ArrayList<>();
                int last = Math.max(row.getLastCellNum(), 0);
                for (int i = 0; i < last; i++) {
                    Cell c = row.getCell(i);
                    cells.add(c == null ? "" : fmt.formatCellValue(c));
                }
                table.add(cells);
            }
        }
        return table;
    }

    static List<List<String>> parseCsv(String text) {
        List<List<String>> table = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        String s = text.startsWith("\uFEFF") ? text.substring(1) : text;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') { cell.append('"'); i++; }
                    else inQuotes = false;
                } else cell.append(c);
            } else if (c == '"') inQuotes = true;
            else if (c == ',') { row.add(cell.toString()); cell.setLength(0); }
            else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                row.add(cell.toString()); cell.setLength(0);
                table.add(row); row = new ArrayList<>();
            } else cell.append(c);
        }
        if (cell.length() > 0 || !row.isEmpty()) { row.add(cell.toString()); table.add(row); }
        return table;
    }

    // ---------- 内部 ----------

    private Template requireTemplate(String id) {
        Template t = id == null ? null : getTemplate(id);
        if (t == null) throw new IllegalArgumentException("模板不存在: " + id);
        return t;
    }

    private List<DocInfo> resolveDocs(ApplyRequest req) {
        List<DocInfo> docs = new ArrayList<>();
        if (req.docIds != null && !req.docIds.isEmpty()) {
            for (String id : req.docIds) {
                DocInfo d = docInfoDao.findById(id);
                if (d != null) docs.add(d);
            }
        } else if (req.folderId != null) {
            // 全量取后按文件夹过滤，避免分页上限截掉旧文档
            for (DocInfo d : docInfoDao.findAll())
                if (req.folderId.trim().isEmpty() || "ALL".equalsIgnoreCase(req.folderId)
                        || req.folderId.equals(d.getFolderId()))
                    docs.add(d);
        }
        return docs;
    }

    private DocMetadata newRecord(DocInfo doc, String templateId) {
        DocMetadata r = new DocMetadata();
        r.docId = doc == null ? null : doc.getId();
        r.fileName = doc == null ? null : doc.getFileName();
        r.templateId = templateId;
        return r;
    }

    private static String stem(String fileName) {
        if (fileName == null) return "";
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String trim(String v) {
        if (v == null) return null;
        String s = v.trim();
        return s.isEmpty() ? null : s;
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private List<Template> deepCopyTemplates() {
        List<Template> out = new ArrayList<>();
        for (Template t : templates) out.add(copy(t));
        return out;
    }

    private static Template copy(Template t) {
        return MAPPER.convertValue(t, Template.class);
    }

    private static DocMetadata copy(DocMetadata r) {
        return MAPPER.convertValue(r, DocMetadata.class);
    }

    private <T> T readList(String name, TypeReference<T> type) {
        Path p = Paths.get(dataDir, name);
        if (!Files.exists(p)) return (T) new ArrayList<>();
        try { return MAPPER.readValue(p.toFile(), type); }
        catch (Exception e) { log.warn("读取 {} 失败，按空处理: {}", name, e.getMessage()); return (T) new ArrayList<>(); }
    }

    private Map<String, DocMetadata> readMap(String name) {
        Path p = Paths.get(dataDir, name);
        if (!Files.exists(p)) return new LinkedHashMap<>();
        try {
            List<DocMetadata> list = MAPPER.readValue(p.toFile(), new TypeReference<List<DocMetadata>>() {});
            Map<String, DocMetadata> map = new LinkedHashMap<>();
            for (DocMetadata r : list) if (r.docId != null) map.put(r.docId, r);
            return map;
        } catch (Exception e) {
            log.warn("读取 {} 失败，按空处理: {}", name, e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    private void persistTemplates() { writeAtomic("metadata-templates.json", templates); }
    private void persistRecords() { writeAtomic("doc-metadata.json", new ArrayList<>(records.values())); }

    private void writeAtomic(String name, Object value) {
        try {
            Path dir = Paths.get(dataDir);
            Files.createDirectories(dir);
            Path tmp = dir.resolve(name + ".tmp");
            // 紧凑格式：doc-metadata.json 在 10 万条量级时 pretty 格式多写约 1/4 字节，
            // 且每次保存全量重写；解析等价，旧文件可直接读。
            MAPPER.writeValue(tmp.toFile(), value);
            try {
                Files.move(tmp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.error("写入 {} 失败", name, e);
            throw new IllegalStateException("元数据保存失败: " + e.getMessage());
        }
    }
}
