package com.pdfutil.pdf.metadata;

import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.metadata.MetadataModels.DocMetadata;
import com.pdfutil.pdf.metadata.MetadataModels.FieldDef;
import com.pdfutil.pdf.metadata.MetadataModels.Issue;
import com.pdfutil.pdf.metadata.MetadataModels.Template;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 元数据：档号提取规则、字段值校验（日期严格解析/数字/枚举）、
 * 模板定义校验、著录校验（必填缺失/重复档号）。
 * validate() 需要模板与记录状态，经反射注入内存状态并用子类 fake 替代 DocInfoDao，
 * 不触碰文件与数据库。档号均为构造数据。
 */
class MetadataServiceTest {

    // ---------- 档号提取 extract ----------

    @Test
    void extractFourPartArchiveCode() {
        Map<String, String> out = MetadataService.extract(
                "J001-WS-03-0005", "{quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}");
        assertEquals("J001", out.get("quanzongHao"));
        assertEquals("WS", out.get("muluHao"));
        assertEquals("03", out.get("anjuanHao"));
        assertEquals("0005", out.get("jianHao"));
        // 提取成功时源串整体回填档号
        assertEquals("J001-WS-03-0005", out.get("danghao"));
    }

    @Test
    void extractIsNonGreedySoLastSegmentKeepsRemainder() {
        Map<String, String> out = MetadataService.extract("1-2-3", "{a}-{b}");
        assertEquals("1", out.get("a"));
        assertEquals("2-3", out.get("b"));
    }

    @Test
    void extractTreatsLiteralSeparatorsLiterally() {
        // 模式中的 . 是字面分隔符，不是正则任意字符
        assertEquals("Y", MetadataService.extract("X.Y", "{a}.{b}").get("b"));
        assertTrue(MetadataService.extract("XZY", "{a}.{b}").isEmpty());
    }

    @Test
    void extractSupportsLiteralPrefix() {
        Map<String, String> out = MetadataService.extract("档号:J001-0005", "档号:{a}-{b}");
        assertEquals("J001", out.get("a"));
        assertEquals("0005", out.get("b"));
    }

    @Test
    void extractMismatchYieldsEmpty() {
        assertTrue(MetadataService.extract("ABC", "{a}-{b}").isEmpty());
        assertTrue(MetadataService.extract(null, "{a}").isEmpty());
        assertTrue(MetadataService.extract("ABC", null).isEmpty());
        // 模式无占位符时不提取
        assertTrue(MetadataService.extract("ABC", "ABC").isEmpty());
    }

    @Test
    void extractTrimsSourceAndGroups() {
        Map<String, String> out = MetadataService.extract("  J001 - 0005 ", "{a}-{b}");
        assertEquals("J001", out.get("a"));
        assertEquals("0005", out.get("b"));
        assertEquals("J001 - 0005", out.get("danghao"));
    }

    @Test
    void extractExplicitDanghaoPlaceholderWinsOverBackfill() {
        Map<String, String> out = MetadataService.extract("ABC-001", "{danghao}-{jianHao}");
        assertEquals("ABC", out.get("danghao"));
        assertEquals("001", out.get("jianHao"));
    }

    @Test
    void extractDuplicatePlaceholderLastWins() {
        Map<String, String> out = MetadataService.extract("1-2", "{a}-{a}");
        assertEquals("2", out.get("a"));
        assertEquals("1-2", out.get("danghao"));
    }

    // ---------- 日期严格解析 ----------

    @ParameterizedTest(name = "合法日期 {0}")
    @ValueSource(strings = {"2024-02-29", "2024/02/29", "20240229", "2023-01-31"})
    void parseDateAcceptsRealDates(String value) {
        assertNotNull(MetadataService.parseDate(value));
    }

    @Test
    void parseDateReturnsExpectedValue() {
        assertEquals(LocalDate.of(2024, 2, 29), MetadataService.parseDate("2024-02-29"));
        assertEquals(LocalDate.of(2024, 2, 29), MetadataService.parseDate("20240229"));
    }

    @ParameterizedTest(name = "不可能/非法日期 {0} 被拒（STRICT，不做 SMART 规范化）")
    @ValueSource(strings = {"2023-02-29", "2024-02-31", "2024-04-31", "2024-13-01",
            "2024-00-10", "2024-02-29T00:00", "not-a-date", ""})
    void parseDateRejectsImpossibleDates(String value) {
        assertNull(MetadataService.parseDate(value));
    }

    // ---------- checkValue ----------

    @Test
    void checkValueByType() {
        FieldDef date = new FieldDef("docDate", "成文日期", "DATE", false, null);
        assertNull(MetadataService.checkValue(date, "2024-02-29"));
        assertNotNull(MetadataService.checkValue(date, "2024-02-31"));

        FieldDef number = new FieldDef("pageCount", "页数", "NUMBER", false, null);
        assertNull(MetadataService.checkValue(number, "12"));
        assertNull(MetadataService.checkValue(number, "-3.5"));
        assertNull(MetadataService.checkValue(number, "1e3"));
        assertNotNull(MetadataService.checkValue(number, "12a"));
        // parseDouble 接受的非有限字面量必须拒绝
        assertNotNull(MetadataService.checkValue(number, "NaN"));
        assertNotNull(MetadataService.checkValue(number, "Infinity"));
        assertNotNull(MetadataService.checkValue(number, "-Infinity"));
        assertNotNull(MetadataService.checkValue(number, "一二"));

        FieldDef enumField = new FieldDef("retention", "保管期限", "ENUM", true, "定期30年",
                "永久", "定期30年", "定期10年");
        assertNull(MetadataService.checkValue(enumField, "永久"));
        assertNotNull(MetadataService.checkValue(enumField, "定期5年"));

        FieldDef text = new FieldDef("title", "题名", "TEXT", true, null);
        assertNull(MetadataService.checkValue(text, "任意文本 123 !@#"));
    }

    @Test
    void checkValueEnumWithoutOptionsAlwaysFails() {
        FieldDef f = new FieldDef("retention", "保管期限", "ENUM", false, null);
        f.options = null;
        assertNotNull(MetadataService.checkValue(f, "永久"));
    }

    // ---------- validateTemplate ----------

    private static Template templateWith(FieldDef... fields) {
        Template t = new Template();
        t.id = "t1";
        t.name = "测试模板";
        t.fields = new ArrayList<>(Arrays.asList(fields));
        return t;
    }

    @Test
    void builtinTemplateIsValid() {
        MetadataService.validateTemplate(MetadataService.builtinTemplate());
    }

    @Test
    void validateTemplateRejectsStructuralProblems() {
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(null));

        Template noName = templateWith(new FieldDef("a", "甲", "TEXT", false, null));
        noName.name = "  ";
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(noName));

        Template noFields = templateWith();
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(noFields));

        // key 必须字母开头、仅字母/数字/下划线、最长 64
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("1abc", "甲", "TEXT", false, null))));
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a-b", "甲", "TEXT", false, null))));
        StringBuilder longKey = new StringBuilder("a");
        for (int i = 0; i < 64; i++) {
            longKey.append('b');
        }
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef(longKey.toString(), "甲", "TEXT", false, null))));

        // key / 字段名重名
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "TEXT", false, null),
                        new FieldDef("a", "乙", "TEXT", false, null))));
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "TEXT", false, null),
                        new FieldDef("b", " 甲 ", "TEXT", false, null))));

        // 类型不合法 / 枚举无选项 / 默认值不在选项内 / 日期默认值不可能
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "BOOLEAN", false, null))));
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "ENUM", false, null))));
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "ENUM", false, "丙", "甲", "乙"))));
        assertThrows(IllegalArgumentException.class, () -> MetadataService.validateTemplate(
                templateWith(new FieldDef("a", "甲", "DATE", false, "2024-02-31"))));
    }

    // ---------- validate：必填 / 重复档号 ----------

    private MetadataService service;
    private Set<String> existingIds;
    private Map<String, DocMetadata> records;

    @BeforeEach
    void setUp() throws Exception {
        service = new MetadataService();
        existingIds = new HashSet<>();
        records = new LinkedHashMap<>();

        DocInfoDao fakeDao = new DocInfoDao() {
            @Override
            public Set<String> findAllIds() {
                return new HashSet<>(existingIds);
            }

            @Override
            public DocInfo findById(String id) {
                if (!existingIds.contains(id)) {
                    return null;
                }
                DocInfo doc = new DocInfo();
                doc.setId(id);
                doc.setFileName(id + ".pdf");
                return doc;
            }
        };
        setField(service, "docInfoDao", fakeDao);
        setField(service, "templates",
                new ArrayList<>(Collections.singletonList(MetadataService.builtinTemplate())));
        setField(service, "records", records);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private DocMetadata addRecord(String docId, Map<String, String> values) {
        existingIds.add(docId);
        DocMetadata r = new DocMetadata();
        r.docId = docId;
        r.fileName = docId + ".pdf";
        r.templateId = "builtin-archive";
        r.values = new LinkedHashMap<>(values);
        records.put(docId, r);
        return r;
    }

    private static Map<String, String> values(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static boolean hasIssue(List<Issue> issues, String docId, String fieldKey, String messagePart) {
        for (Issue issue : issues) {
            if (docId.equals(issue.docId) && fieldKey.equals(issue.fieldKey)
                    && issue.message != null && issue.message.contains(messagePart)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void validateFlagsMissingRequiredFields() {
        addRecord("doc1", values("title", "测试题名"));
        List<Issue> issues = service.validate("builtin-archive", null);
        // 内置模板必填：题名/档号/保管期限；只填了题名
        assertTrue(hasIssue(issues, "doc1", "danghao", "必填缺失"), issues.toString());
        assertTrue(hasIssue(issues, "doc1", "retention", "必填缺失"), issues.toString());
        assertTrue(!hasIssue(issues, "doc1", "title", "必填缺失"));
    }

    @Test
    void validateFlagsBadDateAndEnumValues() {
        addRecord("doc1", values("title", "题名", "danghao", "J001-0001",
                "retention", "定期5年", "docDate", "2024-02-31"));
        List<Issue> issues = service.validate("builtin-archive", null);
        assertTrue(hasIssue(issues, "doc1", "docDate", "日期格式"), issues.toString());
        assertTrue(hasIssue(issues, "doc1", "retention", "枚举"), issues.toString());
    }

    @Test
    void validateCompleteRecordHasNoIssues() {
        addRecord("doc1", values("title", "题名", "danghao", "J001-0001",
                "retention", "永久", "docDate", "2024-02-29", "pageCount", "12"));
        assertTrue(service.validate("builtin-archive", null).isEmpty());
    }

    @Test
    void validateFlagsDuplicateArchiveCodeOnBothDocs() {
        addRecord("doc1", values("title", "甲", "danghao", "J001-0001", "retention", "永久"));
        addRecord("doc2", values("title", "乙", "danghao", "J001-0001", "retention", "永久"));
        addRecord("doc3", values("title", "丙", "danghao", "J001-0002", "retention", "永久"));
        List<Issue> issues = service.validate("builtin-archive", null);
        assertTrue(hasIssue(issues, "doc1", "danghao", "档号重复"), issues.toString());
        assertTrue(hasIssue(issues, "doc2", "danghao", "档号重复"), issues.toString());
        assertTrue(!hasIssue(issues, "doc3", "danghao", "档号重复"));
    }

    @Test
    void validateIgnoresDeletedDocsForDuplicateCheck() {
        addRecord("doc1", values("title", "甲", "danghao", "J001-0001", "retention", "永久"));
        addRecord("doc2", values("title", "乙", "danghao", "J001-0001", "retention", "永久"));
        existingIds.remove("doc2"); // doc2 已删，残留记录不应触发重复
        List<Issue> issues = service.validate("builtin-archive", null);
        assertTrue(!hasIssue(issues, "doc1", "danghao", "档号重复"), issues.toString());
    }

    @Test
    void validateDocWithoutRecordReportsRequiredMissing() {
        existingIds.add("doc9");
        List<Issue> issues = service.validate("builtin-archive",
                Collections.singletonList("doc9"));
        assertTrue(hasIssue(issues, "doc9", "title", "必填缺失"), issues.toString());
        assertTrue(hasIssue(issues, "doc9", "danghao", "必填缺失"), issues.toString());
    }

    @Test
    void validateUnknownTemplateThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.validate("no-such-template", null));
    }
}
