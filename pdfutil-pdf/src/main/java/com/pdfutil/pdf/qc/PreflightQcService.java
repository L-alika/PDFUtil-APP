package com.pdfutil.pdf.qc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pdfutil.pdf.config.QcProperties;
import com.pdfutil.pdf.qc.QcModels.CheckItem;
import com.pdfutil.pdf.qc.QcModels.FileResult;
import com.pdfutil.pdf.qc.QcModels.Job;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.util.Matrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * 转换前质检：对图片/PDF 做完整性、DPI、空白页、模糊、（实验性）倾斜、
 * PDF 页数/加密检测。单文件失败不中断整批。报告持久化到数据目录 qc-reports.json。
 */
@Service
public class PreflightQcService {
    private static final Logger log = LoggerFactory.getLogger(PreflightQcService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> IMAGE_EXT = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "bmp", "tif", "tiff", "gif", "webp"));
    private static final int MAX_JOBS_KEPT = 50;

    @Autowired
    private QcProperties props;

    @Value("${pdfutil.pdf.dataDir:${user.home}/.pdfutil/data}")
    private String dataDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "preflight-qc");
        t.setDaemon(true);
        return t;
    });

    @PostConstruct
    public synchronized void load() {
        File f = storeFile();
        if (!f.isFile()) return;
        try {
            List<Job> list = mapper.readValue(f, new TypeReference<List<Job>>() {});
            for (Job j : list) {
                if ("RUNNING".equals(j.getStatus())) {
                    j.setStatus("FAILED");
                    j.setError("应用重启，质检中断，请重新提交");
                }
                jobs.put(j.getId(), j);
            }
        } catch (Exception e) {
            log.warn("读取质检报告失败，忽略历史报告: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() { executor.shutdownNow(); }

    private File storeFile() { return new File(dataDir, "qc-reports.json"); }

    private synchronized void persist() {
        try {
            File dir = new File(dataDir);
            if (!dir.exists()) dir.mkdirs();
            File tmp = new File(dataDir, "qc-reports.json.tmp");
            mapper.writeValue(tmp, new ArrayList<>(jobs.values()));
            Files.move(tmp.toPath(), storeFile().toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("保存质检报告失败: {}", e.getMessage());
        }
    }

    /** 收集待检文件；目录不存在/为空时抛 IllegalArgumentException。 */
    public List<File> collect(QcModels.CreateRequest req) {
        List<File> files = new ArrayList<>();
        boolean recursive = req.getRecursive() == null || req.getRecursive();
        List<String> inputs = new ArrayList<>();
        if (req.getPath() != null && !req.getPath().trim().isEmpty()) inputs.add(req.getPath().trim());
        if (req.getPaths() != null) {
            for (String p : req.getPaths()) if (p != null && !p.trim().isEmpty()) inputs.add(p.trim());
        }
        if (inputs.isEmpty()) throw new IllegalArgumentException("请提供目录或文件路径");
        for (String input : inputs) {
            File f = new File(input);
            if (!f.exists()) throw new IllegalArgumentException("路径不存在: " + input);
            if (f.isFile()) {
                files.add(f);
            } else if (f.isDirectory()) {
                try (Stream<java.nio.file.Path> walk = recursive
                        ? Files.walk(f.toPath()) : Files.list(f.toPath())) {
                    walk.filter(Files::isRegularFile)
                            .map(java.nio.file.Path::toFile)
                            .filter(x -> isSupported(ext(x)))
                            .sorted(Comparator.comparing(File::getAbsolutePath))
                            .forEach(files::add);
                } catch (IOException e) {
                    throw new IllegalArgumentException("目录不可读: " + input + "（" + e.getMessage() + "）");
                }
            }
        }
        if (files.isEmpty()) throw new IllegalArgumentException("未找到可质检的图片/PDF 文件");
        if (files.size() > props.getMaxFiles()) {
            throw new IllegalArgumentException("文件数 " + files.size() + " 超过单批上限 " + props.getMaxFiles());
        }
        return files;
    }

    public Job submit(List<File> files) {
        Job job = new Job();
        job.setId(UUID.randomUUID().toString().substring(0, 8));
        job.setStatus("RUNNING");
        job.setCreatedAt(LocalDateTime.now().format(TS));
        job.getSummary().setTotal(files.size());
        synchronized (this) {
            jobs.put(job.getId(), job);
            while (jobs.size() > MAX_JOBS_KEPT) {
                Iterator<String> it = jobs.keySet().iterator();
                it.next(); it.remove();
            }
            persist();
        }
        if (files.size() <= props.getSyncThreshold()) {
            run(job, files);
        } else {
            executor.submit(() -> run(job, files));
        }
        // 返回快照而非可变 Job 本体：异步 worker 还在追加 results，
        // 调用方做 JSON 序列化时不持锁，直接返回本体可能序列化失败/进度不一致。
        return snapshot(job);
    }

    private void run(Job job, List<File> files) {
        try {
            for (File f : files) {
                FileResult r;
                try {
                    r = inspect(f);
                } catch (Exception e) {
                    r = new FileResult();
                    r.setPath(f.getAbsolutePath());
                    r.setFileName(f.getName());
                    r.setSizeBytes(f.length());
                    r.getChecks().add(new CheckItem("完整性", "FAIL", "-", "检测异常: " + e.getMessage()));
                    r.setStatus("FAIL");
                }
                synchronized (this) {
                    job.getResults().add(r);
                    recount(job, r);
                }
            }
            synchronized (this) {
                job.setStatus("COMPLETED");
                job.setFinishedAt(LocalDateTime.now().format(TS));
            }
        } catch (Exception e) {
            synchronized (this) {
                job.setStatus("FAILED");
                job.setError(e.getMessage());
                job.setFinishedAt(LocalDateTime.now().format(TS));
            }
        }
        synchronized (this) { persist(); }
    }

    /**
     * 增量计数：此前每检完一个文件就全量重扫 results 重算 summary，
     * 单批 N 个文件 O(N^2)；现每文件 O(1) 累加（summary 初始为 0，
     * 且 results 只追加不修改，结果等价）。
     */
    private void recount(Job job, FileResult r) {
        if ("FAIL".equals(r.getStatus())) {
            job.getSummary().setFail(job.getSummary().getFail() + 1);
        } else if ("WARN".equals(r.getStatus())) {
            job.getSummary().setWarn(job.getSummary().getWarn() + 1);
        } else {
            job.getSummary().setPass(job.getSummary().getPass() + 1);
        }
    }

    public synchronized Job get(String id) { return snapshot(jobs.get(id)); }

    public synchronized List<Job> list() {
        List<Job> list = new ArrayList<>();
        for (Job job : jobs.values()) list.add(snapshot(job));
        list.sort(Comparator.comparing(Job::getCreatedAt, Comparator.nullsFirst(String::compareTo)).reversed());
        return list;
    }

    /**
     * 深拷贝快照（summary/results/checks 均拷贝）。异步 worker 在锁内追加
     * results 并更新 summary/status，读取方（JSON 序列化、CSV 导出）不持锁，
     * 故对外一律返回快照，避免并发修改导致序列化失败或读到不一致进度。
     */
    private synchronized Job snapshot(Job job) {
        if (job == null) return null;
        Job copy = new Job();
        copy.setId(job.getId());
        copy.setStatus(job.getStatus());
        copy.setCreatedAt(job.getCreatedAt());
        copy.setFinishedAt(job.getFinishedAt());
        copy.setError(job.getError());
        QcModels.Summary summary = new QcModels.Summary();
        if (job.getSummary() != null) {
            summary.setTotal(job.getSummary().getTotal());
            summary.setPass(job.getSummary().getPass());
            summary.setWarn(job.getSummary().getWarn());
            summary.setFail(job.getSummary().getFail());
        }
        copy.setSummary(summary);
        List<FileResult> results = new ArrayList<>();
        if (job.getResults() != null) {
            for (FileResult r : job.getResults()) {
                FileResult fr = new FileResult();
                fr.setPath(r.getPath());
                fr.setFileName(r.getFileName());
                fr.setStatus(r.getStatus());
                fr.setSizeBytes(r.getSizeBytes());
                fr.setPageCount(r.getPageCount());
                List<CheckItem> checks = new ArrayList<>();
                if (r.getChecks() != null) {
                    for (CheckItem c : r.getChecks()) {
                        checks.add(new CheckItem(c.getName(), c.getStatus(),
                                c.getMeasured(), c.getMessage()));
                    }
                }
                fr.setChecks(checks);
                results.add(fr);
            }
        }
        copy.setResults(results);
        return copy;
    }

    public String toCsv(Job job) {
        job = snapshot(job);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("文件,路径,大小字节,页数,总体结论,检测项,结论,实测值,说明\r\n");
        for (FileResult r : job.getResults()) {
            for (CheckItem c : r.getChecks()) {
                sb.append(csv(r.getFileName())).append(',')
                        .append(csv(r.getPath())).append(',')
                        .append(r.getSizeBytes()).append(',')
                        .append(r.getPageCount() == null ? "" : r.getPageCount()).append(',')
                        .append(csv(statusCn(r.getStatus()))).append(',')
                        .append(csv(c.getName())).append(',')
                        .append(csv(statusCn(c.getStatus()))).append(',')
                        .append(csv(c.getMeasured())).append(',')
                        .append(csv(c.getMessage())).append("\r\n");
            }
        }
        return sb.toString();
    }

    private static String statusCn(String s) {
        if ("FAIL".equals(s)) return "不合格";
        if ("WARN".equals(s)) return "警告";
        return "通过";
    }

    private static String csv(String v) {
        if (v == null) return "";
        // 公式注入防护：Excel/WPS 会把以 = + - @（或制表符/回车）开头的
        // 单元格当公式执行，引号包裹挡不住。文件名等外部字段可被构造，
        // 故对这类字段前置单引号中和（OWASP CSV Injection 建议做法）。
        String stripped = v.replaceFirst("^[ \\t\\r\\n]+", "");
        if (!stripped.isEmpty() && "=+-@\\t\\r".indexOf(stripped.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    // ---------- 单文件检测 ----------

    public FileResult inspect(File f) {
        FileResult r = new FileResult();
        r.setPath(f.getAbsolutePath());
        r.setFileName(f.getName());
        r.setSizeBytes(f.length());
        String ext = ext(f);
        if (f.length() == 0) {
            r.getChecks().add(new CheckItem("完整性", "FAIL", "0 字节", "零字节文件，需重新扫描/导出"));
            return finish(r);
        }
        String magic = sniff(f);
        if (magic == null) {
            r.getChecks().add(new CheckItem("完整性", "FAIL", "无法识别", "文件头无法识别，疑似损坏"));
            return finish(r);
        }
        if (!magicMatchesExt(magic, ext)) {
            r.getChecks().add(new CheckItem("格式一致性", "FAIL",
                    "实际 " + magic + " / 扩展名 ." + ext, "格式与扩展名不符，转换可能失败"));
        } else {
            r.getChecks().add(new CheckItem("格式一致性", "PASS", magic, ""));
        }
        if ("pdf".equals(magic)) {
            inspectPdf(f, r);
        } else {
            inspectImage(f, r);
        }
        return finish(r);
    }

    private FileResult finish(FileResult r) {
        String worst = "PASS";
        for (CheckItem c : r.getChecks()) {
            if ("FAIL".equals(c.getStatus())) { worst = "FAIL"; break; }
            if ("WARN".equals(c.getStatus())) worst = "WARN";
        }
        r.setStatus(worst);
        return r;
    }

    private void inspectImage(File f, FileResult r) {
        // 多帧图片（多页 TIFF 等）逐帧检测：ImageIO.read 只解第一帧，
        // 后续帧的低分辨率/空白/模糊会漏检。帧数上限与 PDF 逐页一致。
        try (ImageInputStream iis = ImageIO.createImageInputStream(f)) {
            Iterator<ImageReader> readers = iis == null ? null : ImageIO.getImageReaders(iis);
            if (readers == null || !readers.hasNext()) {
                r.getChecks().add(new CheckItem("完整性", "FAIL", "-",
                        "图片无法解码，疑似损坏（TIFF/WebP 需确认解码器）"));
                return;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis);
                int frames;
                try {
                    frames = reader.getNumImages(true);
                } catch (Exception e) {
                    frames = 1;
                }
                if (frames <= 0) frames = 1;
                int checked = Math.min(frames, props.getMaxPagesPerPdf());
                if (frames > 1) {
                    r.setPageCount(frames);
                }
                boolean anyDecoded = false;
                for (int i = 0; i < checked; i++) {
                    String label = frames > 1 ? "第" + (i + 1) + "帧" : "";
                    BufferedImage img;
                    try {
                        img = reader.read(i);
                    } catch (Exception e) {
                        img = null;
                    }
                    if (img == null) {
                        r.getChecks().add(new CheckItem(
                                (label.isEmpty() ? "" : label + " ") + "完整性", "FAIL", "-",
                                "该帧无法解码，疑似损坏"));
                        continue;
                    }
                    anyDecoded = true;
                    if (i == 0) {
                        r.getChecks().add(new CheckItem("完整性", "PASS",
                                img.getWidth() + "x" + img.getHeight()
                                        + (frames > 1 ? "，共 " + frames + " 帧" : ""), ""));
                    }
                    Double dpi = readDpiMetadata(f, i);
                    CheckItem dpiItem;
                    if (dpi != null && dpi > 0) {
                        dpiItem = dpiCheck(dpi, "元数据");
                    } else {
                        // 无 DPI 元数据时按 A4 长边 297mm 估算，仅作参考
                        double est = Math.max(img.getWidth(), img.getHeight()) / (297.0 / 25.4);
                        dpiItem = dpiCheck(est, "按A4估算");
                        if ("PASS".equals(dpiItem.getStatus())) {
                            dpiItem.setStatus("WARN");
                            dpiItem.setMessage("无 DPI 元数据，按 A4 估算达标，请人工确认扫描分辨率");
                        } else {
                            dpiItem.setMessage(dpiItem.getMessage() + "（无 DPI 元数据，按 A4 估算）");
                        }
                    }
                    if (!label.isEmpty()) {
                        dpiItem.setName(label + " " + dpiItem.getName());
                    }
                    // 多帧时只记录非 PASS 的分辨率项，避免报告膨胀
                    if (frames == 1 || !"PASS".equals(dpiItem.getStatus())) {
                        r.getChecks().add(dpiItem);
                    }
                    pageQualityChecks(img, label, r);
                    img.flush();
                }
                if (!anyDecoded && checked > 0 && r.getChecks().stream()
                        .noneMatch(c -> c.getName().contains("完整性"))) {
                    r.getChecks().add(new CheckItem("完整性", "FAIL", "-", "图片无法解码，疑似损坏"));
                }
                if (frames > checked) {
                    r.getChecks().add(new CheckItem("逐帧检测范围", "WARN",
                            "前 " + checked + "/" + frames + " 帧", "超出逐帧检测上限，其余帧未检"));
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            r.getChecks().add(new CheckItem("完整性", "FAIL", "-",
                    "图片读取失败: " + e.getMessage()));
        }
    }

    private CheckItem dpiCheck(double dpi, String source) {
        String measured = String.format(Locale.ROOT, "%.0f DPI（%s）", dpi, source);
        if (dpi < props.getDpiFail()) {
            return new CheckItem("分辨率", "FAIL", measured,
                    "低于 " + props.getDpiFail() + " DPI，建议重扫");
        }
        if (dpi < props.getDpiWarn()) {
            return new CheckItem("分辨率", "WARN", measured,
                    "低于 " + props.getDpiWarn() + " DPI，OCR 精度可能受影响");
        }
        return new CheckItem("分辨率", "PASS", measured, "");
    }

    private void inspectPdf(File f, FileResult r) {
        PDDocument doc;
        try {
            doc = PDDocument.load(f);
        } catch (InvalidPasswordException e) {
            r.getChecks().add(new CheckItem("加密", "FAIL", "已加密", "PDF 已加密且无口令，无法转换"));
            return;
        } catch (Exception e) {
            r.getChecks().add(new CheckItem("完整性", "FAIL", "-", "PDF 无法打开: " + e.getMessage()));
            return;
        }
        try {
            int pages = doc.getNumberOfPages();
            r.setPageCount(pages);
            if (pages == 0) {
                r.getChecks().add(new CheckItem("页数", "FAIL", "0 页", "PDF 无页面"));
                return;
            }
            if (doc.isEncrypted()) {
                r.getChecks().add(new CheckItem("加密", "WARN", "已加密（可打开）", "带权限限制，转换前建议解密"));
            }
            if (pages > props.getPdfPageWarn()) {
                r.getChecks().add(new CheckItem("页数", "WARN", pages + " 页",
                        "页数异常多，确认是否为合并件"));
            } else {
                r.getChecks().add(new CheckItem("页数", "PASS", pages + " 页", ""));
            }
            // 内嵌图片有效 DPI：按图片在页面上的实际放置尺寸计算（见
            // ImageDpiCollector），取全部已绘制图片中最低值。不能用像素宽除以
            // 整页宽——小尺寸放置的高清图（如 logo）会被严重低估而误判不合格。
            Double minDpi = null;
            int checked = Math.min(pages, props.getMaxPagesPerPdf());
            for (int i = 0; i < checked; i++) {
                PDPage page = doc.getPage(i);
                ImageDpiCollector collector = new ImageDpiCollector(page);
                try {
                    collector.processPage(page);
                } catch (Exception e) {
                    // 单页内容流解析失败不中断整份质检，已收集的图仍计入
                    log.debug("质检解析第{}页图片放置尺寸失败: {}", i + 1, e.getMessage());
                }
                for (double dpi : collector.effectiveDpis) {
                    if (minDpi == null || dpi < minDpi) minDpi = dpi;
                }
            }
            if (minDpi == null) {
                r.getChecks().add(new CheckItem("分辨率", "WARN", "无已绘制内嵌图片",
                        "未检出内嵌扫描图，可能是原生电子 PDF"));
            } else {
                r.getChecks().add(dpiCheck(minDpi, "内嵌图最低有效DPI（按放置尺寸）"));
            }
            if (pages > checked) {
                r.getChecks().add(new CheckItem("逐页检测范围", "WARN",
                        "前 " + checked + "/" + pages + " 页", "超出逐页检测上限，其余页未检"));
            }
            PDFRenderer renderer = new PDFRenderer(doc);
            for (int i = 0; i < checked; i++) {
                BufferedImage img = renderer.renderImageWithDPI(i, 100, ImageType.GRAY);
                pageQualityChecks(img, "第" + (i + 1) + "页", r);
            }
        } catch (Exception e) {
            r.getChecks().add(new CheckItem("完整性", "FAIL", "-", "PDF 检测异常: " + e.getMessage()));
        } finally {
            try { doc.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * 遍历页面内容流（含 Form XObject 内嵌图与内联图），按放置矩阵算有效 DPI。
     * 图片绘制时占满单位正方形，当前变换矩阵（CTM）的缩放因子即放置宽/高
     * （单位 pt，模长已含旋转/剪切），有效 DPI = 像素数 / (放置尺寸pt / 72)，
     * 取横/纵较小者。未被绘制的资源图不计；1 位掩模（stencil）不代表扫描
     * 清晰度，跳过。取舍：不处理页面 UserUnit（扫描件罕见，默认 1）。
     */
    private static class ImageDpiCollector extends PDFGraphicsStreamEngine {
        private final List<Double> effectiveDpis = new ArrayList<>();

        ImageDpiCollector(PDPage page) { super(page); }

        @Override
        public void drawImage(PDImage pdImage) throws IOException {
            if (pdImage.isStencil()) return;
            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
            double placedWidthPt = Math.abs(ctm.getScalingFactorX());
            double placedHeightPt = Math.abs(ctm.getScalingFactorY());
            if (placedWidthPt <= 0 || placedHeightPt <= 0) return;
            double dpiX = pdImage.getWidth() / (placedWidthPt / 72.0);
            double dpiY = pdImage.getHeight() / (placedHeightPt / 72.0);
            effectiveDpis.add(Math.min(dpiX, dpiY));
        }

        // 其余图形操作与 DPI 无关，空实现
        @Override public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {}
        @Override public void clip(int windingRule) {}
        @Override public void moveTo(float x, float y) {}
        @Override public void lineTo(float x, float y) {}
        @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
        @Override public Point2D getCurrentPoint() { return new Point2D.Float(0, 0); }
        @Override public void closePath() {}
        @Override public void endPath() {}
        @Override public void strokePath() {}
        @Override public void fillPath(int windingRule) {}
        @Override public void fillAndStrokePath(int windingRule) {}
        @Override public void shadingFill(COSName shadingName) {}
    }

    /** 空白/模糊/倾斜：只记录非 PASS 项，全部通过时记一条汇总 PASS，避免报告膨胀。 */
    private void pageQualityChecks(BufferedImage src, String pageLabel, FileResult r) {
        int[][] gray = toGraySample(src, 800);
        int h = gray.length, w = gray[0].length;
        long nonWhite = 0, total = (long) w * h;
        for (int[] row : gray) for (int v : row) if (v < 200) nonWhite++;
        double ratio = total == 0 ? 0 : (double) nonWhite / total;
        String prefix = pageLabel.isEmpty() ? "" : pageLabel + " ";
        boolean anyIssue = false;
        if (ratio < props.getBlankNonWhiteRatio()) {
            r.getChecks().add(new CheckItem(prefix + "空白页", "FAIL",
                    String.format(Locale.ROOT, "非白占比 %.3f%%", ratio * 100), "疑似空白页，确认是否漏扫"));
            anyIssue = true;
        } else if (ratio < props.getNearBlankNonWhiteRatio()) {
            r.getChecks().add(new CheckItem(prefix + "空白页", "WARN",
                    String.format(Locale.ROOT, "非白占比 %.3f%%", ratio * 100), "近空白，确认内容完整"));
            anyIssue = true;
        }
        // 空白页不做模糊/倾斜判定，避免误报
        if (ratio >= props.getBlankNonWhiteRatio()) {
            double lapVar = laplacianVariance(gray);
            if (lapVar < props.getBlurFailVariance()) {
                r.getChecks().add(new CheckItem(prefix + "模糊", "FAIL",
                        String.format(Locale.ROOT, "拉普拉斯方差 %.1f", lapVar), "图像模糊，建议重扫"));
                anyIssue = true;
            } else if (lapVar < props.getBlurWarnVariance()) {
                r.getChecks().add(new CheckItem(prefix + "模糊", "WARN",
                        String.format(Locale.ROOT, "拉普拉斯方差 %.1f", lapVar), "清晰度偏低"));
                anyIssue = true;
            }
            if (props.isSkewEnabled()) {
                double angle = estimateSkew(gray);
                double abs = Math.abs(angle);
                if (abs >= props.getSkewFailDegrees()) {
                    r.getChecks().add(new CheckItem(prefix + "倾斜（实验性）", "FAIL",
                            String.format(Locale.ROOT, "%.1f°", angle), "倾斜明显，建议重扫或纠偏"));
                    anyIssue = true;
                } else if (abs >= props.getSkewWarnDegrees()) {
                    r.getChecks().add(new CheckItem(prefix + "倾斜（实验性）", "WARN",
                            String.format(Locale.ROOT, "%.1f°", angle), "轻微倾斜"));
                    anyIssue = true;
                }
            }
        }
        if (!anyIssue && pageLabel.isEmpty()) {
            r.getChecks().add(new CheckItem("空白/模糊", "PASS",
                    String.format(Locale.ROOT, "非白占比 %.2f%%", ratio * 100), ""));
        }
    }

    static int[][] toGraySample(BufferedImage src, int maxDim) {
        int w = src.getWidth(), h = src.getHeight();
        double scale = Math.min(1.0, (double) maxDim / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage small = new BufferedImage(nw, nh, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = small.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        int[][] gray = new int[nh][nw];
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                gray[y][x] = small.getRaster().getSample(x, y, 0);
            }
        }
        return gray;
    }

    static double laplacianVariance(int[][] g) {
        int h = g.length, w = g[0].length;
        if (h < 3 || w < 3) return 0;
        double sum = 0, sumSq = 0;
        long n = 0;
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int lap = g[y - 1][x] + g[y + 1][x] + g[y][x - 1] + g[y][x + 1] - 4 * g[y][x];
                sum += lap;
                sumSq += (double) lap * lap;
                n++;
            }
        }
        double mean = sum / n;
        return sumSq / n - mean * mean;
    }

    /** 投影法估倾斜角：在 -5..5 度内找行投影方差最大角度。实验性。 */
    static double estimateSkew(int[][] g) {
        int h = g.length, w = g[0].length;
        List<int[]> pts = new ArrayList<>();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if (g[y][x] < 160) pts.add(new int[]{x, y});
            }
        }
        if (pts.size() < 200) return 0;
        double bestAngle = 0, bestScore = -1;
        for (double deg = -5; deg <= 5.001; deg += 0.5) {
            double tan = Math.tan(Math.toRadians(deg));
            Map<Integer, Integer> rows = new LinkedHashMap<>();
            for (int[] p : pts) {
                int row = (int) Math.round(p[1] - tan * p[0]);
                rows.merge(row, 1, Integer::sum);
            }
            double score = 0;
            for (int c : rows.values()) score += (double) c * c;
            if (score > bestScore) { bestScore = score; bestAngle = deg; }
        }
        return bestAngle;
    }

    /** 读 PNG pHYs / JPEG JFIF 密度等标准元数据中的 DPI。 */
    static Double readDpiMetadata(File f, int imageIndex) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(f)) {
            if (iis == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis);
                IIOMetadata meta = reader.getImageMetadata(imageIndex);
                if (meta == null) return null;
                Node root = meta.getAsTree("javax_imageio_1.0");
                NodeList dims = findNodes(root, "HorizontalPixelSize");
                if (dims.getLength() > 0) {
                    String v = dims.item(0).getAttributes().getNamedItem("value").getNodeValue();
                    double mmPerPixel = Double.parseDouble(v);
                    if (mmPerPixel > 0) return 25.4 / mmPerPixel;
                }
            } finally {
                reader.dispose();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static NodeList findNodes(Node node, String name) {
        // 简单递归收集
        List<Node> found = new ArrayList<>();
        collect(node, name, found);
        return new NodeList() {
            public Node item(int i) { return found.get(i); }
            public int getLength() { return found.size(); }
        };
    }

    private static void collect(Node node, String name, List<Node> out) {
        if (node == null) return;
        if (name.equals(node.getNodeName())) out.add(node);
        NodeList children = node.getChildNodes();
        if (children != null) {
            for (int i = 0; i < children.getLength(); i++) collect(children.item(i), name, out);
        }
    }

    static String sniff(File f) {
        byte[] head = new byte[16];
        int n;
        try (InputStream in = new FileInputStream(f)) {
            n = in.read(head);
        } catch (IOException e) {
            return null;
        }
        if (n < 4) return null;
        if (head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F') return "pdf";
        if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8) return "jpeg";
        if ((head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') return "png";
        if (head[0] == 'B' && head[1] == 'M') return "bmp";
        if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F') return "gif";
        if ((head[0] == 'I' && head[1] == 'I' && head[2] == 42) || (head[0] == 'M' && head[1] == 'M' && head[3] == 42)) return "tiff";
        if (n >= 12 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') return "webp";
        return null;
    }

    private static boolean magicMatchesExt(String magic, String ext) {
        if ("jpeg".equals(magic)) return "jpg".equals(ext) || "jpeg".equals(ext);
        if ("tiff".equals(magic)) return "tif".equals(ext) || "tiff".equals(ext);
        return magic.equals(ext);
    }

    private static boolean isSupported(String ext) {
        return "pdf".equals(ext) || IMAGE_EXT.contains(ext);
    }

    static String ext(File f) {
        String name = f.getName().toLowerCase(Locale.ROOT);
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1);
    }

    // 供测试/复用
    List<String> supportedExts() {
        return Stream.concat(Stream.of("pdf"), IMAGE_EXT.stream()).collect(Collectors.toList());
    }
}
