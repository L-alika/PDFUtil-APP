package com.pdfutil.pdf.search;

import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TermRangeQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全文搜索查询解析：空格/AND 与、OR 或组、引号短语只属所在或组、
 * 单个汉字走 uni 逐字字段、纯标点返回无命中、过滤器组装、高亮片段转义。
 * keywordQuery/buildQuery 为 private，经反射调用，避免为测试改生产代码可见性
 *（并行分支正在改相邻文件，零生产改动也便于合并）。
 */
class LocalFulltextIndexServiceTest {

    private LocalFulltextIndexService service;

    @BeforeEach
    void setUp() {
        service = new LocalFulltextIndexService();
    }

    private Query keywordQuery(String keyword) throws Exception {
        Method m = LocalFulltextIndexService.class.getDeclaredMethod("keywordQuery", String.class);
        m.setAccessible(true);
        try {
            return (Query) m.invoke(service, keyword);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private Query buildQuery(String keyword, Map<String, String> filters) throws Exception {
        Method m = LocalFulltextIndexService.class.getDeclaredMethod("buildQuery", String.class, Map.class);
        m.setAccessible(true);
        try {
            return (Query) m.invoke(service, keyword, filters);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    /** 递归收集查询树中所有 TermQuery 的 term（field:text）。 */
    private static List<String> collectTerms(Query query) {
        List<String> out = new ArrayList<>();
        collectTerms(query, out);
        return out;
    }

    private static void collectTerms(Query query, List<String> out) {
        if (query instanceof TermQuery) {
            Term term = ((TermQuery) query).getTerm();
            out.add(term.field() + ":" + term.text());
        } else if (query instanceof BooleanQuery) {
            for (BooleanClause clause : ((BooleanQuery) query).clauses()) {
                collectTerms(clause.getQuery(), out);
            }
        } else if (query instanceof BoostQuery) {
            collectTerms(((BoostQuery) query).getQuery(), out);
        } else if (query instanceof PhraseQuery) {
            for (Term term : ((PhraseQuery) query).getTerms()) {
                out.add(term.field() + ":" + term.text());
            }
        }
    }

    private static boolean containsPhrase(Query query) {
        if (query instanceof PhraseQuery) {
            return true;
        }
        if (query instanceof BooleanQuery) {
            for (BooleanClause clause : ((BooleanQuery) query).clauses()) {
                if (containsPhrase(clause.getQuery())) {
                    return true;
                }
            }
        }
        if (query instanceof BoostQuery) {
            return containsPhrase(((BoostQuery) query).getQuery());
        }
        return false;
    }

    // ---------- 分词 ----------

    @Test
    void tokenizeChineseProducesBigrams() throws Exception {
        List<String> tokens = service.tokenize("档案管理");
        assertTrue(tokens.contains("档案"), tokens.toString());
        assertTrue(tokens.contains("管理"), tokens.toString());
    }

    @Test
    void tokenizeLatinLowercasesAndSplits() throws Exception {
        List<String> tokens = service.tokenize("Hello World");
        assertTrue(tokens.contains("hello"), tokens.toString());
        assertTrue(tokens.contains("world"), tokens.toString());
    }

    @Test
    void tokenizeNullAndPunctuation() throws Exception {
        assertTrue(service.tokenize(null).isEmpty());
        assertTrue(service.tokenize("!!!").isEmpty());
    }

    // ---------- AND / OR ----------

    @Test
    void spaceSeparatedWordsAreAndedInOneGroup() throws Exception {
        Query query = keywordQuery("档案 管理");
        BooleanQuery top = (BooleanQuery) query;
        // 单个或组：顶层一条 MUST，组内两个词各一条 MUST
        assertEquals(1, top.clauses().size());
        assertEquals(BooleanClause.Occur.MUST, top.clauses().get(0).getOccur());
        BooleanQuery group = (BooleanQuery) top.clauses().get(0).getQuery();
        assertEquals(2, group.clauses().size());
        for (BooleanClause clause : group.clauses()) {
            assertEquals(BooleanClause.Occur.MUST, clause.getOccur());
        }
        List<String> terms = collectTerms(query);
        assertTrue(terms.contains("content:档案"), terms.toString());
        assertTrue(terms.contains("content:管理"), terms.toString());
        // 逐字段加权：标题字段也应出现
        assertTrue(terms.contains("title:档案"), terms.toString());
    }

    @Test
    void explicitAndKeywordIsIgnoredAsOperator() throws Exception {
        BooleanQuery top = (BooleanQuery) keywordQuery("档案 AND 管理");
        assertEquals(1, top.clauses().size());
        BooleanQuery group = (BooleanQuery) top.clauses().get(0).getQuery();
        assertEquals(2, group.clauses().size());
    }

    @Test
    void orSplitsIntoShouldGroups() throws Exception {
        BooleanQuery top = (BooleanQuery) keywordQuery("档案 OR 合同");
        assertEquals(2, top.clauses().size());
        for (BooleanClause clause : top.clauses()) {
            assertEquals(BooleanClause.Occur.SHOULD, clause.getOccur());
        }
        List<String> first = collectTerms(top.clauses().get(0).getQuery());
        List<String> second = collectTerms(top.clauses().get(1).getQuery());
        assertTrue(first.contains("content:档案"), first.toString());
        assertFalse(first.contains("content:合同"), first.toString());
        assertTrue(second.contains("content:合同"), second.toString());
    }

    @Test
    void lowercaseOrIsAlsoOperator() throws Exception {
        BooleanQuery top = (BooleanQuery) keywordQuery("档案 or 合同");
        assertEquals(2, top.clauses().size());
    }

    @Test
    void leadingTrailingAndRepeatedOrEmptyGroupsAreSkipped() throws Exception {
        BooleanQuery single = (BooleanQuery) keywordQuery("OR 档案 OR");
        assertEquals(1, single.clauses().size());
        assertEquals(BooleanClause.Occur.MUST, single.clauses().get(0).getOccur());

        BooleanQuery two = (BooleanQuery) keywordQuery("档案 OR OR 合同");
        assertEquals(2, two.clauses().size());
    }

    @Test
    void andBindsTighterThanOr() throws Exception {
        // “档案 管理 OR 合同” = (档案 AND 管理) OR 合同
        BooleanQuery top = (BooleanQuery) keywordQuery("档案 管理 OR 合同");
        assertEquals(2, top.clauses().size());
        BooleanQuery firstGroup = (BooleanQuery) top.clauses().get(0).getQuery();
        assertEquals(2, firstGroup.clauses().size());
        BooleanQuery secondGroup = (BooleanQuery) top.clauses().get(1).getQuery();
        assertEquals(1, secondGroup.clauses().size());
    }

    // ---------- 短语 ----------

    @Test
    void quotedPhraseBecomesPhraseQuery() throws Exception {
        Query query = keywordQuery("\"档案管理\"");
        assertTrue(containsPhrase(query));
        List<String> terms = collectTerms(query);
        assertTrue(terms.contains("content:档案"), terms.toString());
        assertTrue(terms.contains("content:管理"), terms.toString());
    }

    @Test
    void chineseQuotesAlsoMarkPhrase() throws Exception {
        assertTrue(containsPhrase(keywordQuery("“档案管理”")));
    }

    @Test
    void phraseBelongsOnlyToItsOrGroup() throws Exception {
        BooleanQuery top = (BooleanQuery) keywordQuery("\"档案管理\" OR 合同");
        assertEquals(2, top.clauses().size());
        assertTrue(containsPhrase(top.clauses().get(0).getQuery()));
        assertFalse(containsPhrase(top.clauses().get(1).getQuery()));
    }

    // ---------- 单字 / 无可检索词 ----------

    @Test
    void singleChineseCharUsesUniField() throws Exception {
        Query query = keywordQuery("档");
        assertEquals(Collections.singletonList("uni:档"), collectTerms(query));
    }

    @Test
    void punctuationOnlyKeywordMatchesNothing() throws Exception {
        assertTrue(keywordQuery("!!!") instanceof MatchNoDocsQuery);
        assertTrue(keywordQuery("OR") instanceof MatchNoDocsQuery);
        assertTrue(keywordQuery("AND") instanceof MatchNoDocsQuery);
    }

    // ---------- buildQuery 过滤器 ----------

    @Test
    void buildQueryWithoutKeywordOrFiltersMatchesAll() throws Exception {
        assertTrue(buildQuery(null, null) instanceof MatchAllDocsQuery);
        assertTrue(buildQuery("  ", Collections.emptyMap()) instanceof MatchAllDocsQuery);
    }

    @Test
    void buildQueryExactFiltersAndAllSentinel() throws Exception {
        Map<String, String> filters = new HashMap<>();
        filters.put("retention", "永久");
        filters.put("securityLevel", "ALL"); // ALL 表示不限，不加子句
        Query query = buildQuery(null, filters);
        assertEquals(Collections.singletonList("retention:永久"), collectTerms(query));
    }

    @Test
    void buildQueryDateRangeDefaultsLowerBound() throws Exception {
        Map<String, String> filters = new HashMap<>();
        filters.put("docDateTo", "2024-12-31");
        BooleanQuery top = (BooleanQuery) buildQuery(null, filters);
        assertEquals(1, top.clauses().size());
        TermRangeQuery range = (TermRangeQuery) top.clauses().get(0).getQuery();
        assertEquals("docDate", range.getField());
        // 下界缺省用 0000 排除无日期文档
        assertEquals("0000", range.getLowerTerm().utf8ToString());
        assertEquals("2024-12-31", range.getUpperTerm().utf8ToString());
    }

    @Test
    void buildQueryArchiveCodeFilterTokenizesAndAnds() throws Exception {
        Map<String, String> filters = new HashMap<>();
        filters.put("archiveCode", "J001");
        Query query = buildQuery(null, filters);
        List<String> terms = collectTerms(query);
        assertTrue(terms.contains("archiveCodeText:j001"), terms.toString());
    }

    // ---------- 高亮 ----------

    @Test
    void highlightTermsStripOperatorsAndSortLongFirst() {
        assertEquals(Collections.emptyList(), LocalFulltextIndexService.highlightTerms(null));
        List<String> terms = LocalFulltextIndexService.highlightTerms("\"档案管理\" OR 合同 AND 档案管理");
        assertEquals(2, terms.size());
        assertEquals("档案管理", terms.get(0));
        assertEquals("合同", terms.get(1));
    }

    @Test
    void snippetHtmlEscapesAndHighlights() {
        String html = LocalFulltextIndexService.snippetHtml(
                "<script>alert(1)</script> 档案管理办法",
                Collections.singletonList("档案"));
        assertTrue(html.contains("&lt;script&gt;"), html);
        assertFalse(html.contains("<script>"), html);
        assertTrue(html.contains("<em>档案</em>"), html);
    }

    @Test
    void snippetHtmlWithoutHitTruncates() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            sb.append('x');
        }
        String html = LocalFulltextIndexService.snippetHtml(sb.toString(),
                Collections.singletonList("档案"));
        assertEquals(120 + 3, html.length()); // 前 120 字符 + 省略号
        assertTrue(html.endsWith("..."));
        assertEquals("", LocalFulltextIndexService.snippetHtml(null,
                Collections.singletonList("档案")));
        assertEquals("", LocalFulltextIndexService.snippetHtml("",
                Collections.singletonList("档案")));
    }

    @Test
    void escapeHtmlCoversAllSpecialChars() {
        assertEquals("&amp;&lt;&gt;&quot;&#039;",
                LocalFulltextIndexService.escapeHtml("&<>\"'"));
    }
}
