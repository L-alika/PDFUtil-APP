package com.pdfutil.pdf.search;

import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.dao.DocPageDao;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.domain.DocPage;
import com.pdfutil.pdf.metadata.MetadataService;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地全文索引（Lucene，桌面单机默认后端，不依赖 Elasticsearch）。
 *
 * 索引单位为「页」：每页一个 Lucene 文档，含文件名/档号/元数据/正文，
 * 命中可定位页码。中文用 CJKAnalyzer 二元分词（bigram），对档案正文的
 * 子串检索友好、零词典依赖；代价是索引体积大于词典分词，单机可接受。
 * SmartChineseAnalyzer 分词更准但需额外词典包且对生僻档号词切分不稳定，
 * 故不采用。ES 保留为可选后端（pdfutil.search.backend=es），默认 local。
 *
 * 索引存数据目录 fulltext-index/；损坏时搜索自动降级并提示重建，
 * 重建走 rebuildAll() 全量重写，单文档失败跳过不中断。
 */
@Service
public class LocalFulltextIndexService {

    private static final Logger log = LoggerFactory.getLogger(LocalFulltextIndexService.class);
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"|“([^”]+)”");

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    @Autowired
    private DocInfoDao docInfoDao;

    @Autowired
    private DocPageDao docPageDao;

    @Autowired(required = false)
    private MetadataService metadataService;

    // content 等字段 CJK 二元分词；uni 字段标准分词（汉字逐字），补单字查询召回
    private final Analyzer analyzer = new PerFieldAnalyzerWrapper(new CJKAnalyzer(),
            Collections.singletonMap("uni", new StandardAnalyzer()));
    /** 重建期间的增量变更排队，重建完成后重放，避免重复页/已删文档被重建复活。value=true 表示删除。 */
    private final Map<String, Boolean> pendingDuringRebuild = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    private Directory directory;
    private IndexWriter writer;
    private volatile boolean available;
    private final AtomicBoolean rebuilding = new AtomicBoolean(false);
    private volatile Map<String, Object> rebuildProgress = new ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        synchronized (lock) {
            try {
                openLocked();
                available = true;
                log.info("本地全文索引就绪: {}", indexPath());
            } catch (Exception e) {
                available = false;
                log.warn("本地全文索引打开失败（可重建恢复）: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    public void close() {
        synchronized (lock) {
            closeLocked();
        }
    }

    private Path indexPath() {
        return Paths.get(dataDir, "fulltext-index");
    }

    private void openLocked() throws IOException {
        Files.createDirectories(indexPath());
        directory = FSDirectory.open(indexPath());
        IndexWriterConfig cfg = new IndexWriterConfig(analyzer);
        cfg.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
        writer = new IndexWriter(directory, cfg);
        writer.commit();
    }

    private void closeLocked() {
        try { if (writer != null) writer.close(); } catch (Exception ignored) {}
        try { if (directory != null) directory.close(); } catch (Exception ignored) {}
        writer = null;
        directory = null;
    }

    public boolean isAvailable() {
        return available;
    }

    public boolean isRebuilding() {
        return rebuilding.get();
    }

    public Map<String, Object> rebuildProgress() {
        return new LinkedHashMap<>(rebuildProgress);
    }

    /** 索引单个文档（先删旧页再写，幂等）。失败只记日志，不阻断主流程。 */
    public void indexDocument(String docId) {
        if (docId == null) return;
        if (rebuilding.get()) { pendingDuringRebuild.put(docId, false); return; }
        try {
            DocInfo doc = docInfoDao.findById(docId);
            if (doc == null) {
                deleteDocument(docId);
                return;
            }
            List<DocPage> pages = docPageDao.findByDocId(docId);
            Map<String, String> values = metadataValues(docId);
            synchronized (lock) {
                ensureOpenLocked();
                writer.deleteDocuments(new Term("docId", docId));
                for (Document d : buildDocuments(doc, pages, values)) {
                    writer.addDocument(d);
                }
                writer.commit();
            }
        } catch (Exception e) {
            log.warn("全文索引更新失败 docId={}: {}", docId, e.getMessage());
            synchronized (lock) { closeLocked(); available = false; }
        }
    }

    /** 批量索引，单次 commit（元数据批量著录避免逐文档 fsync）。 */
    public void indexDocuments(java.util.Collection<String> docIds) {
        if (docIds == null || docIds.isEmpty()) return;
        if (rebuilding.get()) {
            for (String id : docIds) if (id != null) pendingDuringRebuild.put(id, false);
            return;
        }
        try {
            synchronized (lock) {
                ensureOpenLocked();
                for (String docId : docIds) {
                    if (docId == null) continue;
                    DocInfo doc = docInfoDao.findById(docId);
                    writer.deleteDocuments(new Term("docId", docId));
                    if (doc != null) {
                        for (Document d : buildDocuments(doc, docPageDao.findByDocId(docId), metadataValues(docId))) {
                            writer.addDocument(d);
                        }
                    }
                }
                writer.commit();
            }
        } catch (Exception e) {
            log.warn("全文索引批量更新失败: {}", e.getMessage());
            synchronized (lock) { closeLocked(); available = false; }
        }
    }

    public void deleteDocument(String docId) {
        if (docId == null) return;
        if (rebuilding.get()) { pendingDuringRebuild.put(docId, true); return; }
        try {
            synchronized (lock) {
                ensureOpenLocked();
                writer.deleteDocuments(new Term("docId", docId));
                writer.commit();
            }
        } catch (Exception e) {
            log.warn("全文索引删除失败 docId={}: {}", docId, e.getMessage());
            synchronized (lock) { closeLocked(); available = false; }
        }
    }

    /** 全量重建：清空索引后逐文档写入，进度可查，单文档失败跳过。 */
    public Map<String, Object> rebuildAll() {
        if (!rebuilding.compareAndSet(false, true)) {
            Map<String, Object> r = new LinkedHashMap<>(rebuildProgress);
            r.put("alreadyRunning", true);
            return r;
        }
        Map<String, Object> progress = new ConcurrentHashMap<>();
        progress.put("status", "RUNNING");
        progress.put("total", 0);
        progress.put("done", 0);
        progress.put("failed", 0);
        rebuildProgress = progress;
        Thread t = new Thread(() -> {
            int done = 0, failed = 0;
            try {
                List<DocInfo> docs = docInfoDao.findAll();
                progress.put("total", docs.size());
                synchronized (lock) {
                    closeLocked();
                    deleteIndexFiles();
                    openLocked();
                    available = true;
                }
                for (DocInfo doc : docs) {
                    try {
                        List<DocPage> pages = docPageDao.findByDocId(doc.getId());
                        Map<String, String> values = metadataValues(doc.getId());
                        synchronized (lock) {
                            writer.deleteDocuments(new Term("docId", doc.getId()));
                            for (Document d : buildDocuments(doc, pages, values)) {
                                writer.addDocument(d);
                            }
                        }
                        done++;
                    } catch (Exception e) {
                        failed++;
                        log.warn("重建索引跳过文档 {}: {}", doc.getId(), e.getMessage());
                    }
                    progress.put("done", done);
                    progress.put("failed", failed);
                }
                synchronized (lock) {
                    if (writer != null) writer.commit();
                }
                // 重放重建期间排队的增量变更（此时 rebuilding 仍为 true 需直接执行）
                Map<String, Boolean> pending = new HashMap<>(pendingDuringRebuild);
                pendingDuringRebuild.clear();
                for (Map.Entry<String, Boolean> e : pending.entrySet()) {
                    if (Boolean.TRUE.equals(e.getValue())) {
                        synchronized (lock) {
                            ensureOpenLocked();
                            writer.deleteDocuments(new Term("docId", e.getKey()));
                            writer.commit();
                        }
                    } else {
                        DocInfo doc = docInfoDao.findById(e.getKey());
                        synchronized (lock) {
                            ensureOpenLocked();
                            writer.deleteDocuments(new Term("docId", e.getKey()));
                            if (doc != null) {
                                for (Document d : buildDocuments(doc, docPageDao.findByDocId(e.getKey()), metadataValues(e.getKey()))) {
                                    writer.addDocument(d);
                                }
                            }
                            writer.commit();
                        }
                    }
                }
                progress.put("status", "DONE");
            } catch (Exception e) {
                progress.put("status", "FAILED");
                progress.put("error", e.getMessage());
                log.error("全文索引重建失败", e);
            } finally {
                rebuilding.set(false);
            }
        }, "FulltextRebuild");
        t.setDaemon(true);
        t.start();
        return new LinkedHashMap<>(progress);
    }

    private void deleteIndexFiles() throws IOException {
        Path p = indexPath();
        if (!Files.exists(p)) return;
        try (java.util.stream.Stream<Path> s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try { Files.deleteIfExists(f); } catch (IOException ignored) {}
            });
        }
    }

    private void ensureOpenLocked() throws IOException {
        if (writer == null) {
            openLocked();
            available = true;
        }
    }

    private Map<String, String> metadataValues(String docId) {
        if (metadataService == null) return Collections.emptyMap();
        try {
            Map<String, String> v = metadataService.valuesByDocIds(Collections.singletonList(docId)).get(docId);
            return v != null ? v : Collections.emptyMap();
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private List<Document> buildDocuments(DocInfo doc, List<DocPage> pages, Map<String, String> values) {
        List<Document> out = new ArrayList<>();
        String title = firstNonBlank(values.get("title"), doc.getFileName());
        String danghao = firstNonBlank(values.get("danghao"), doc.getArchiveCode());
        StringBuilder metaText = new StringBuilder();
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (e.getValue() != null && !e.getValue().trim().isEmpty()) {
                metaText.append(e.getValue()).append(' ');
            }
        }
        List<DocPage> effective = (pages == null || pages.isEmpty())
                ? Collections.singletonList(null) : pages;
        for (DocPage page : effective) {
            Document d = new Document();
            d.add(new StringField("docId", doc.getId(), Field.Store.YES));
            int pageNum = page != null && page.getPageNum() != null ? page.getPageNum() : 1;
            d.add(new IntPoint("pageNum", pageNum));
            d.add(new StoredField("pageNum", pageNum));
            d.add(new TextField("fileName", nullToEmpty(doc.getFileName()), Field.Store.YES));
            d.add(new TextField("title", nullToEmpty(title), Field.Store.YES));
            d.add(new StringField("archiveCode", nullToEmpty(danghao), Field.Store.YES));
            d.add(new TextField("archiveCodeText", nullToEmpty(danghao), Field.Store.NO));
            d.add(new StringField("folderId", nullToEmpty(doc.getFolderId()), Field.Store.YES));
            d.add(new StringField("retention", nullToEmpty(values.get("retention")), Field.Store.YES));
            d.add(new StringField("securityLevel", nullToEmpty(values.get("securityLevel")), Field.Store.YES));
            d.add(new StringField("docDate", nullToEmpty(values.get("docDate")), Field.Store.YES));
            d.add(new TextField("meta", metaText.toString(), Field.Store.NO));
            d.add(new TextField("content", page != null ? nullToEmpty(page.getTextContent()) : "", Field.Store.YES));
            d.add(new TextField("uni", nullToEmpty(title) + " " + nullToEmpty(doc.getFileName()) + " "
                    + metaText + " " + (page != null ? nullToEmpty(page.getTextContent()) : ""), Field.Store.NO));
            out.add(d);
        }
        return out;
    }

    /**
     * 搜索：keyword 支持空格分词 AND、OR 连接、"引号短语"；
     * 过滤 archiveCode（包含）、retention/securityLevel（精确）、
     * docDateFrom/docDateTo（yyyy-MM-dd 字符串范围）、folderId。
     * 返回按文档聚合：total 为命中文档数，items 每项含命中页码与高亮片段。
     */
    public Map<String, Object> search(String keyword, Map<String, String> filters, int pageNum, int pageSize) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", 0);
        result.put("items", new ArrayList<>());
        result.put("backend", "lucene");
        boolean hasKeyword = keyword != null && !keyword.trim().isEmpty();
        boolean hasFilter = filters != null && filters.values().stream()
                .anyMatch(v -> v != null && !v.trim().isEmpty() && !"ALL".equalsIgnoreCase(v.trim()));
        if (!hasKeyword && !hasFilter) {
            return result;
        }
        if (rebuilding.get()) {
            // 重建中索引不完整，抛错让上层降级正文扫描，避免静默返回部分结果
            throw new IOException("全文索引重建中");
        }
        pageNum = Math.min(Math.max(pageNum, 1), 100000);
        pageSize = Math.min(Math.max(pageSize, 1), 200);
        Query query = buildQuery(keyword, filters);
        long want = (long) pageNum * pageSize * 20L;
        int fetch = (int) Math.min(Math.max(want, 200L), 50000L);
        synchronized (lock) {
            ensureOpenLocked();
            try (DirectoryReader reader = DirectoryReader.open(directory)) {
                IndexSearcher searcher = new IndexSearcher(reader);
                TopDocs top = searcher.search(query, fetch);
                result.put("indexedPages", reader.numDocs());
                if (top.totalHits.value > fetch) result.put("truncated", true);
                Map<String, Map<String, Object>> byDoc = new LinkedHashMap<>();
                List<String> terms = highlightTerms(keyword);
                for (ScoreDoc sd : top.scoreDocs) {
                    Document d = searcher.doc(sd.doc);
                    String docId = d.get("docId");
                    Map<String, Object> item = byDoc.get(docId);
                    if (item == null) {
                        item = new LinkedHashMap<>();
                        item.put("docId", docId);
                        item.put("fileName", d.get("fileName"));
                        item.put("title", d.get("title"));
                        item.put("archiveCode", d.get("archiveCode"));
                        item.put("folderId", d.get("folderId"));
                        item.put("retention", d.get("retention"));
                        item.put("securityLevel", d.get("securityLevel"));
                        item.put("docDate", d.get("docDate"));
                        item.put("hitPages", new ArrayList<Integer>());
                        item.put("snippets", new ArrayList<Map<String, Object>>());
                        byDoc.put(docId, item);
                    }
                    int pn = d.getField("pageNum").numericValue().intValue();
                    @SuppressWarnings("unchecked")
                    List<Integer> hitPages = (List<Integer>) item.get("hitPages");
                    if (!hitPages.contains(pn)) hitPages.add(pn);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> snippets = (List<Map<String, Object>>) item.get("snippets");
                    if (snippets.size() < 3) {
                        Map<String, Object> sn = new LinkedHashMap<>();
                        sn.put("pageNum", pn);
                        sn.put("html", snippetHtml(d.get("content"), terms));
                        snippets.add(sn);
                    }
                }
                List<Map<String, Object>> all = new ArrayList<>(byDoc.values());
                for (Map<String, Object> item : all) {
                    @SuppressWarnings("unchecked")
                    List<Integer> hp = (List<Integer>) item.get("hitPages");
                    Collections.sort(hp);
                    item.put("pageNum", hp.isEmpty() ? 1 : hp.get(0));
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> sn = (List<Map<String, Object>>) item.get("snippets");
                    item.put("snippet", sn.isEmpty() ? "" : sn.get(0).get("html"));
                }
                result.put("total", all.size());
                int from = (Math.max(pageNum, 1) - 1) * Math.max(pageSize, 1);
                if (from < all.size()) {
                    result.put("items", all.subList(from, Math.min(from + Math.max(pageSize, 1), all.size())));
                }
                return result;
            }
        }
    }

    private Query buildQuery(String keyword, Map<String, String> filters) throws IOException {
        BooleanQuery.Builder root = new BooleanQuery.Builder();
        boolean anyClause = false;
        if (keyword != null && !keyword.trim().isEmpty()) {
            root.add(keywordQuery(keyword.trim()), BooleanClause.Occur.MUST);
            anyClause = true;
        }
        if (filters != null) {
            String archiveCode = trim(filters.get("archiveCode"));
            if (archiveCode != null) {
                // 档号包含匹配：对 archiveCodeText 做分词 AND（档号含分隔符时逐段命中）
                List<String> toks = tokenize(archiveCode);
                if (!toks.isEmpty()) {
                    BooleanQuery.Builder b = new BooleanQuery.Builder();
                    for (String tok : toks) {
                        b.add(new TermQuery(new Term("archiveCodeText", tok)), BooleanClause.Occur.MUST);
                    }
                    root.add(b.build(), BooleanClause.Occur.MUST);
                    anyClause = true;
                }
            }
            anyClause |= addExact(root, "retention", filters.get("retention"));
            anyClause |= addExact(root, "securityLevel", filters.get("securityLevel"));
            anyClause |= addExact(root, "folderId", filters.get("folderId"));
            String from = trim(filters.get("docDateFrom"));
            String to = trim(filters.get("docDateTo"));
            if (from != null || to != null) {
                // 下界缺省用 "0000" 排除无日期文档（空字符串项），与降级路径口径一致
                root.add(org.apache.lucene.search.TermRangeQuery.newStringRange(
                        "docDate", from != null ? from : "0000", to, true, true), BooleanClause.Occur.MUST);
                anyClause = true;
            }
        }
        if (!anyClause) {
            return new MatchAllDocsQuery();
        }
        return root.build();
    }

    private boolean addExact(BooleanQuery.Builder root, String field, String value) {
        String v = trim(value);
        if (v == null || "ALL".equalsIgnoreCase(v)) return false;
        root.add(new TermQuery(new Term(field, v)), BooleanClause.Occur.MUST);
        return true;
    }

    /** 关键词：引号内短语只属所在 OR 组；OR 分隔或组；其余空格分词 AND。逐字段加权。 */
    private Query keywordQuery(String keyword) throws IOException {
        // 顺序扫描：短语/词/OR 依次处理，连续 OR、首尾 OR 的空组跳过
        List<List<Query>> groups = new ArrayList<>();
        List<Query> current = new ArrayList<>();
        groups.add(current);
        Matcher m = QUOTED.matcher(keyword);
        int pos = 0;
        while (m.find()) {
            current = addWords(current, keyword.substring(pos, m.start()), groups);
            String phrase = m.group(1) != null ? m.group(1) : m.group(2);
            Query pq = fieldPhraseQuery(phrase);
            if (pq != null) current.add(pq);
            pos = m.end();
        }
        addWords(current, keyword.substring(pos), groups);
        BooleanQuery.Builder orBuilder = new BooleanQuery.Builder();
        int nonEmpty = 0;
        for (List<Query> g : groups) if (!g.isEmpty()) nonEmpty++;
        if (nonEmpty == 0) {
            // 关键词全是标点/运算符：无可检索词，返回无命中而非全量
            return new MatchNoDocsQuery();
        }
        for (List<Query> g : groups) {
            if (g.isEmpty()) continue;
            BooleanQuery.Builder andBuilder = new BooleanQuery.Builder();
            for (Query q : g) andBuilder.add(q, BooleanClause.Occur.MUST);
            orBuilder.add(andBuilder.build(),
                    nonEmpty > 1 ? BooleanClause.Occur.SHOULD : BooleanClause.Occur.MUST);
        }
        return orBuilder.build();
    }

    private List<Query> addWords(List<Query> current, String text, List<List<Query>> groups) throws IOException {
        for (String word : text.trim().split("\\s+")) {
            if (word.isEmpty() || "AND".equalsIgnoreCase(word)) continue;
            if ("OR".equalsIgnoreCase(word)) {
                List<Query> next = new ArrayList<>();
                groups.add(next);
                current = next;
                continue;
            }
            Query q = fieldTermQuery(word);
            if (q != null) current.add(q);
        }
        return current;
    }

    private Query fieldTermQuery(String word) throws IOException {
        // 单个汉字走 uni 逐字字段（二元分词索引里没有单字项）
        if (word.length() == 1 && word.charAt(0) >= 0x4E00 && word.charAt(0) <= 0x9FFF) {
            return new TermQuery(new Term("uni", word));
        }
        List<String> toks = tokenize(word);
        if (toks.isEmpty()) return null;
        BooleanQuery.Builder b = new BooleanQuery.Builder();
        String[] fields = {"content", "title", "fileName", "meta", "archiveCodeText"};
        float[] boosts = {1.0f, 3.0f, 2.0f, 2.0f, 2.0f};
        for (int i = 0; i < fields.length; i++) {
            BooleanQuery.Builder fb = new BooleanQuery.Builder();
            for (String tok : toks) {
                fb.add(new TermQuery(new Term(fields[i], tok)), BooleanClause.Occur.MUST);
            }
            b.add(new org.apache.lucene.search.BoostQuery(fb.build(), boosts[i]),
                    BooleanClause.Occur.SHOULD);
        }
        return b.build();
    }

    private Query fieldPhraseQuery(String phrase) throws IOException {
        List<String> toks = tokenize(phrase);
        if (toks.isEmpty()) return null;
        BooleanQuery.Builder b = new BooleanQuery.Builder();
        for (String field : new String[]{"content", "title", "meta"}) {
            PhraseQuery.Builder pb = new PhraseQuery.Builder();
            pb.setSlop(2);
            for (String tok : toks) {
                pb.add(new Term(field, tok));
            }
            b.add(pb.build(), BooleanClause.Occur.SHOULD);
        }
        return b.build();
    }

    public List<String> tokenize(String text) throws IOException {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        try (TokenStream ts = analyzer.tokenStream("content", new StringReader(text))) {
            CharTermAttribute attr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                out.add(attr.toString());
            }
            ts.end();
        }
        return out;
    }

    /** 高亮词：去掉引号/OR/AND 后的原始词，长词优先。 */
    static List<String> highlightTerms(String keyword) {
        if (keyword == null) return Collections.emptyList();
        String cleaned = keyword.replaceAll("[\"“”]", " ");
        Set<String> terms = new LinkedHashSet<>();
        for (String w : cleaned.split("\\s+")) {
            if (!w.isEmpty() && !"AND".equalsIgnoreCase(w) && !"OR".equalsIgnoreCase(w)) {
                terms.add(w);
            }
        }
        List<String> list = new ArrayList<>(terms);
        list.sort((a, b) -> b.length() - a.length());
        return list;
    }

    /** 片段高亮：按原文扫描命中段逐段转义后包 <em>，防 XSS 且不嵌套/不损坏标签。 */
    static String snippetHtml(String content, List<String> terms) {
        if (content == null || content.isEmpty()) return "";
        String lower = content.toLowerCase();
        int idx = -1;
        String hit = null;
        for (String t : terms) {
            int i = lower.indexOf(t.toLowerCase());
            if (i >= 0 && (idx < 0 || i < idx)) {
                idx = i;
                hit = t;
            }
        }
        int start, end;
        if (idx < 0) {
            start = 0;
            end = Math.min(content.length(), 120);
        } else {
            start = Math.max(0, idx - 40);
            end = Math.min(content.length(), idx + hit.length() + 80);
        }
        String slice = content.substring(start, end);
        String sliceLower = slice.toLowerCase();
        StringBuilder out = new StringBuilder();
        int pos = 0;
        while (pos < slice.length()) {
            int bestIdx = -1;
            String best = null;
            for (String t : terms) {
                if (t.isEmpty()) continue;
                int i = sliceLower.indexOf(t.toLowerCase(), pos);
                if (i >= 0 && (bestIdx < 0 || i < bestIdx
                        || (i == bestIdx && t.length() > best.length()))) {
                    bestIdx = i;
                    best = t;
                }
            }
            if (bestIdx < 0) {
                out.append(escapeHtml(slice.substring(pos)));
                break;
            }
            out.append(escapeHtml(slice.substring(pos, bestIdx)));
            out.append("<em>").append(escapeHtml(slice.substring(bestIdx, bestIdx + best.length()))).append("</em>");
            pos = bestIdx + best.length();
        }
        return (start > 0 ? "..." : "") + out + (end < content.length() ? "..." : "");
    }

    public static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#039;");
    }

    private static String trim(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        return s.trim();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.trim().isEmpty() ? a : b;
    }
}
