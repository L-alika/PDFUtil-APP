package com.pdfutil.pdf.stats;

import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.domain.BatchTask;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.domain.PdfConvertRecord;
import com.pdfutil.pdf.service.BatchTaskService;
import com.pdfutil.pdf.utils.JsonRecordStorage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.*;

/**
 * 转换统计：聚合现有持久化数据，不新造埋点。
 * 来源：任务中心 tasks.json（文件级状态/耗时/错误/输出模式）+
 * records.json 转换记录（排除已被任务中心引用的 recordId，避免重复计数）+
 * 文档库（页数/OCR 完成页数）。
 */
@Service
public class ConvertStatsService {

    @Autowired private BatchTaskService batchTaskService;
    @Autowired private JsonRecordStorage recordStorage;
    @Autowired private DocInfoDao docInfoDao;

    static class Event {
        long at; // 完成时间 epoch ms，0=未知
        boolean success;
        boolean finished;
        long durationMs;
        String mode;
        String ext;
        String error;
    }

    List<Event> collectEvents() {
        List<Event> events = new ArrayList<>();
        Set<Long> referencedRecords = new HashSet<>();
        for (BatchTask task : batchTaskService.listTasks()) {
            if (task.getFiles() == null) continue;
            for (BatchTask.FileItem f : task.getFiles()) {
                if (f.getRecordId() != null) referencedRecords.add(f.getRecordId());
                if (!"SUCCESS".equals(f.getStatus()) && !"FAILED".equals(f.getStatus())) continue;
                Event e = new Event();
                e.success = "SUCCESS".equals(f.getStatus());
                e.finished = true;
                e.at = f.getFinishedAt() > 0 ? f.getFinishedAt() : f.getStartedAt();
                e.durationMs = f.getDurationMs();
                e.mode = task.getOutputMode() == null ? "unknown" : task.getOutputMode();
                e.ext = extOf(f.getName() != null ? f.getName() : f.getPath());
                e.error = f.getError();
                events.add(e);
            }
        }
        for (PdfConvertRecord r : recordStorage.loadAll()) {
            if (r.getId() != null && referencedRecords.contains(r.getId())) continue;
            if (!"2".equals(r.getStatus()) && !"3".equals(r.getStatus())) continue;
            Event e = new Event();
            e.success = "2".equals(r.getStatus());
            e.finished = true;
            // 趋势按完成时间落桶：updateTime 是状态落终态时写入的，回退 createTime。
            // 优先 createTime 会把跨天/周/月的长转换记到开始那一桶。
            Date t = r.getUpdateTime() != null ? r.getUpdateTime() : r.getCreateTime();
            e.at = t == null ? 0 : t.getTime();
            e.durationMs = r.getDuration() == null ? 0 : r.getDuration();
            e.mode = r.getConvertType() == null ? "unknown" : r.getConvertType();
            e.ext = extOf(r.getSourceFileName());
            e.error = r.getFailReason();
            events.add(e);
        }
        return events;
    }

    static String extOf(String name) {
        if (name == null) return "unknown";
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        int dot = base.lastIndexOf('.');
        return dot > 0 && dot < base.length() - 1
                ? base.substring(dot + 1).toLowerCase() : "unknown";
    }

    /** granularity: day(近30天) / week(近12周) / month(近12月) */
    public Map<String, Object> stats(String granularity) {
        String g = granularity == null ? "day" : granularity.trim().toLowerCase();
        if (!Arrays.asList("day", "week", "month").contains(g))
            throw new IllegalArgumentException("granularity 只能是 day/week/month");
        List<Event> events = collectEvents();

        long success = events.stream().filter(e -> e.success).count();
        long failed = events.size() - success;
        long durSum = 0, durCount = 0;
        for (Event e : events) if (e.durationMs > 0) { durSum += e.durationMs; durCount++; }

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("total", events.size());
        totals.put("success", success);
        totals.put("failed", failed);
        totals.put("successRate", events.isEmpty() ? null
                : Math.round(success * 1000.0 / events.size()) / 10.0);
        totals.put("avgDurationMs", durCount == 0 ? null : durSum / durCount);
        out.put("totals", totals);
        out.put("granularity", g);
        out.put("trend", trend(events, g));
        out.put("byMode", distribution(events, true));
        out.put("byExt", distribution(events, false));
        out.put("failureTop", failureTop(events));

        List<DocInfo> docs = docInfoDao.findAll();
        long totalPages = 0, ocrPages = 0;
        for (DocInfo d : docs) {
            if (d.getPageCount() != null) {
                totalPages += d.getPageCount();
                if ("DONE".equals(d.getOcrStatus())) ocrPages += d.getPageCount();
            }
        }
        Map<String, Object> docStats = new LinkedHashMap<>();
        docStats.put("documents", docs.size());
        docStats.put("totalPages", totalPages);
        docStats.put("ocrPages", ocrPages);
        out.put("documents", docStats);
        out.put("generatedAt", System.currentTimeMillis());
        return out;
    }

    static List<Map<String, Object>> trend(List<Event> events, String g) {
        int buckets = "day".equals(g) ? 30 : 12;
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        List<String> keys = new ArrayList<>();
        Map<String, long[]> agg = new LinkedHashMap<>(); // key -> [total, success, durSum, durCount]
        for (int i = buckets - 1; i >= 0; i--) {
            LocalDate d = "day".equals(g) ? today.minusDays(i)
                    : "week".equals(g) ? today.minusWeeks(i) : today.minusMonths(i);
            String key = bucketKey(d, g);
            if (!agg.containsKey(key)) { agg.put(key, new long[4]); keys.add(key); }
        }
        for (Event e : events) {
            if (e.at <= 0) continue;
            LocalDate d = Instant.ofEpochMilli(e.at).atZone(zone).toLocalDate();
            long[] a = agg.get(bucketKey(d, g));
            if (a == null) continue;
            a[0]++;
            if (e.success) a[1]++;
            if (e.durationMs > 0) { a[2] += e.durationMs; a[3]++; }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : keys) {
            long[] a = agg.get(key);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bucket", key);
            m.put("total", a[0]);
            m.put("success", a[1]);
            m.put("failed", a[0] - a[1]);
            m.put("successRate", a[0] == 0 ? null : Math.round(a[1] * 1000.0 / a[0]) / 10.0);
            m.put("avgDurationMs", a[3] == 0 ? null : a[2] / a[3]);
            out.add(m);
        }
        return out;
    }

    static String bucketKey(LocalDate d, String g) {
        if ("month".equals(g)) return d.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        if ("week".equals(g)) {
            WeekFields wf = WeekFields.ISO;
            return d.get(wf.weekBasedYear()) + "-W"
                    + String.format("%02d", d.get(wf.weekOfWeekBasedYear()));
        }
        return d.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    static List<Map<String, Object>> distribution(List<Event> events, boolean byMode) {
        Map<String, long[]> agg = new HashMap<>();
        for (Event e : events) {
            String key = byMode ? e.mode : e.ext;
            long[] a = agg.computeIfAbsent(key == null ? "unknown" : key, k -> new long[2]);
            a[0]++;
            if (e.success) a[1]++;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        agg.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .limit(20)
                .forEach(en -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", en.getKey());
                    m.put("total", en.getValue()[0]);
                    m.put("success", en.getValue()[1]);
                    m.put("failed", en.getValue()[0] - en.getValue()[1]);
                    out.add(m);
                });
        return out;
    }

    static List<Map<String, Object>> failureTop(List<Event> events) {
        Map<String, Long> agg = new HashMap<>();
        for (Event e : events) {
            if (e.success) continue;
            String reason = e.error == null || e.error.trim().isEmpty() ? "未知原因" : e.error.trim();
            if (reason.length() > 120) reason = reason.substring(0, 120) + "…";
            agg.merge(reason, 1L, Long::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        agg.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
                .limit(10)
                .forEach(en -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reason", en.getKey());
                    m.put("count", en.getValue());
                    out.add(m);
                });
        return out;
    }

    /** CSV（UTF-8 BOM，公式注入中和）：趋势 + 模式分布 + 类型分布 + 失败原因。 */
    public String exportCsv(String granularity) {
        Map<String, Object> s = stats(granularity);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("section,bucket_or_name,total,success,failed,success_rate_percent,avg_duration_ms\n");
        for (Object o : (List<?>) s.get("trend")) {
            Map<?, ?> m = (Map<?, ?>) o;
            sb.append("trend,").append(csv(m.get("bucket"))).append(',')
                    .append(m.get("total")).append(',').append(m.get("success")).append(',')
                    .append(m.get("failed")).append(',').append(csv(m.get("successRate")))
                    .append(',').append(csv(m.get("avgDurationMs"))).append('\n');
        }
        appendDist(sb, "by_mode", (List<?>) s.get("byMode"));
        appendDist(sb, "by_ext", (List<?>) s.get("byExt"));
        for (Object o : (List<?>) s.get("failureTop")) {
            Map<?, ?> m = (Map<?, ?>) o;
            sb.append("failure_top,").append(csv(m.get("reason"))).append(',')
                    .append(m.get("count")).append(",,,,\n");
        }
        return sb.toString();
    }

    private void appendDist(StringBuilder sb, String section, List<?> list) {
        for (Object o : list) {
            Map<?, ?> m = (Map<?, ?>) o;
            sb.append(section).append(',').append(csv(m.get("name"))).append(',')
                    .append(m.get("total")).append(',').append(m.get("success")).append(',')
                    .append(m.get("failed")).append(",,").append('\n');
        }
    }

    static String csv(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v);
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n"))
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }
}
