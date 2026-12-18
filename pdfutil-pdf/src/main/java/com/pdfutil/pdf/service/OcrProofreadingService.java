package com.pdfutil.pdf.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pdfutil.common.storage.MinioStorageService;
import com.pdfutil.pdf.dao.DocInfoDao;
import com.pdfutil.pdf.dao.DocPageDao;
import com.pdfutil.pdf.domain.DocPage;
import com.pdfutil.pdf.search.LocalFulltextIndexService;
import com.pdfutil.pdf.domain.DocInfo;
import com.pdfutil.pdf.utils.HocrTextLayerAdder;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * OCR 校对台服务。
 *
 * 数据模型：与双层 PDF 同目录的 sidecar 文件 {@code <pdf>.ocr.json}，
 * 转换时由 HocrTextLayerAdder 写入；老文档无 sidecar 时可重新 OCR 生成。
 * 结构：{version, sourceDpi, confidenceSource, updatedAt,
 *        pages:[{pageIndex,imageWidth,imageHeight,
 *                lines:[{id,text,originalText,confidence,bbox[4],checked}]}]}
 * bbox 为 OCR 渲染图片像素坐标（左上原点），换算见 ProofCoordinates。
 *
 * 置信度来源：rapidocr 识别模型对每行的真实 score；引擎未给出数值时存 null，
 * 前端标为「未知」，不造假填充。
 */
@Service
public class OcrProofreadingService {

    private static final Logger log = LoggerFactory.getLogger(OcrProofreadingService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    @Autowired
    private DocInfoDao docInfoDao;

    @Autowired
    private MinioStorageService minioStorageService;

    @Autowired(required = false)
    private DocPageDao docPageDao;

    @Autowired(required = false)
    private LocalFulltextIndexService localFulltextIndexService;

    /** 校对保存后把逐页文本同步到分页表并更新全文索引，避免搜到旧文。 */
    private void syncPagesAndIndex(String docId, ObjectNode stored) {
        try {
            if (docPageDao != null) {
                java.util.List<DocPage> pages = new ArrayList<>();
                for (JsonNode page : stored.path("pages")) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode line : page.path("lines")) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(line.path("text").asText(""));
                    }
                    DocPage dp = new DocPage();
                    dp.setDocId(docId);
                    dp.setPageNum(page.path("pageIndex").asInt(pages.size()) + 1);
                    dp.setTextContent(sb.toString());
                    dp.setIsOcr(true);
                    dp.setCharCount(sb.length());
                    pages.add(dp);
                }
                if (!pages.isEmpty()) {
                    docPageDao.deleteByDocId(docId);
                    docPageDao.batchInsert(pages);
                }
            }
            if (localFulltextIndexService != null) localFulltextIndexService.indexDocument(docId);
        } catch (Exception e) {
            log.warn("校对后同步全文索引失败 docId={}: {}", docId, e.getMessage());
        }
    }

    /** 重新 OCR / 页面渲染 DPI，与双层 PDF extractDpi 默认一致。 */
    @Value("${pdfutil.pdf.proofreading.dpi:${pdfutil.pdf.extractDpi:200}}")
    private int proofDpi;

    @Value("${pdfutil.pdf.pythonPath:python}")
    private String pythonPath;

    @Value("${pdfutil.pdf.rapidOcrScriptPath:./scripts/rapidocr_wrapper.py}")
    private String rapidOcrScriptPath;

    // ---------------- 文档与文件定位 ----------------

    /**
     * 文档 PDF 的存储定位：本地镜像文件 + 其对应的存储桶/对象名。
     * MinIO 部署下预览/下载读的是对象存储，本地文件只是镜像，
     * 重建等写操作必须按 bucket/objectName 同步回存储系统，
     * 只写本地会让用户仍拿到旧对象。
     */
    static final class ResolvedPdf {
        final DocInfo doc;
        final String bucket;
        final String objectName;
        final File file;

        ResolvedPdf(DocInfo doc, String bucket, String objectName, File file) {
            this.doc = doc;
            this.bucket = bucket;
            this.objectName = objectName;
            this.file = file;
        }
    }

    /** 重建结果：本地文件 + 产物所属文档（new 为新建文档，overwrite 为原文档）。 */
    public static final class RebuildResult {
        public final File file;
        public final String docId;
        public final String fileName;

        RebuildResult(File file, String docId, String fileName) {
            this.file = file;
            this.docId = docId;
            this.fileName = fileName;
        }
    }

    /** 定位文档 PDF（优先预览 PDF，其次原始 PDF），同时保留存储桶/对象名。 */
    ResolvedPdf resolvePdf(String docId) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在: " + docId);
        }
        if (doc.getPreviewPdfPath() != null && !doc.getPreviewPdfPath().isEmpty()) {
            String bucket = minioStorageService.getMinioProperties().getBucketPreview();
            File file = minioStorageService.getLocalFile(bucket, doc.getPreviewPdfPath());
            if (file.exists()) {
                return new ResolvedPdf(doc, bucket, doc.getPreviewPdfPath(), file);
            }
        }
        if ("pdf".equalsIgnoreCase(doc.getFileExt()) && doc.getRawStoragePath() != null) {
            String bucket = minioStorageService.getMinioProperties().getBucketRaw();
            File file = minioStorageService.getLocalFile(bucket, doc.getRawStoragePath());
            if (file.exists()) {
                return new ResolvedPdf(doc, bucket, doc.getRawStoragePath(), file);
            }
        }
        throw new IllegalStateException("未找到文档的本地 PDF 文件，请先完成转换/预览生成");
    }

    /** 文档对应的本地双层 PDF（优先预览 PDF，其次原始 PDF）。 */
    public File resolvePdfFile(String docId) {
        return resolvePdf(docId).file;
    }

    public static File sidecarFile(File pdfFile) {
        return new File(pdfFile.getParentFile(), pdfFile.getName() + ".ocr.json");
    }

    /**
     * sidecar 本地文件；本地缺失时尝试从文档存储拉取
     * （对象名 {@code <pdf对象名>.ocr.json}，保存/重 OCR/重建时同步上传），
     * 使 MinIO 部署下换节点或本地镜像清理后校对数据仍可恢复。
     */
    private File ensureLocalSidecar(ResolvedPdf resolved) {
        File sidecar = sidecarFile(resolved.file);
        if (!sidecar.exists()) {
            try (InputStream in = minioStorageService.getObjectStream(
                    resolved.bucket, resolved.objectName + ".ocr.json")) {
                if (in != null) {
                    Files.copy(in, sidecar.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    log.info("OCR 校对 sidecar 已从文档存储恢复: {}/{}",
                            resolved.bucket, resolved.objectName + ".ocr.json");
                }
            } catch (Exception e) {
                log.warn("从文档存储恢复 sidecar 失败: {}/{}, 原因: {}",
                        resolved.bucket, resolved.objectName + ".ocr.json", e.getMessage());
            }
        }
        return sidecar;
    }

    /** sidecar 同步上传到文档存储（尽力而为，失败只告警，本地副本仍为准）。 */
    private void syncSidecarToStorage(String bucket, String objectName, File sidecar) {
        if (sidecar == null || !sidecar.exists()) {
            return;
        }
        boolean ok = minioStorageService.uploadFile(
                bucket, objectName + ".ocr.json", sidecar, "application/json");
        if (!ok) {
            log.warn("OCR 校对 sidecar 同步到文档存储失败: {}/{}", bucket, objectName + ".ocr.json");
        }
    }

    // ---------------- 读取 / 保存校对数据 ----------------

    /** 读取 sidecar；不存在返回 null（前端提示重新 OCR）。 */
    public ObjectNode loadProofData(String docId) throws IOException {
        File sidecar = ensureLocalSidecar(resolvePdf(docId));
        if (!sidecar.exists()) {
            return null;
        }
        JsonNode node = MAPPER.readTree(sidecar);
        if (!node.isObject()) {
            throw new IOException("校对数据文件损坏: " + sidecar.getName());
        }
        return (ObjectNode) node;
    }

    /**
     * 保存修正：只接受每行 id/text/checked，其余字段以服务端存储为准，
     * 防止前端篡改坐标。baseUpdatedAt 与存储不一致时报冲突。
     */
    public synchronized ObjectNode saveCorrections(String docId, JsonNode body) throws IOException {
        ResolvedPdf resolved = resolvePdf(docId);
        File sidecar = ensureLocalSidecar(resolved);
        if (!sidecar.exists()) {
            throw new IllegalStateException("尚无 OCR 校对数据，请先重新 OCR");
        }
        ObjectNode stored = (ObjectNode) MAPPER.readTree(sidecar);
        String base = body.path("baseUpdatedAt").asText(null);
        String current = stored.path("updatedAt").asText(null);
        if (base != null && current != null && !base.equals(current)) {
            throw new IllegalStateException("校对数据已被更新（可能另一窗口保存过），请刷新后重试");
        }
        Map<String, JsonNode> edits = new HashMap<>();
        for (JsonNode page : body.path("pages")) {
            for (JsonNode line : page.path("lines")) {
                if (line.hasNonNull("id")) {
                    edits.put(line.get("id").asText(), line);
                }
            }
        }
        int changed = 0;
        for (JsonNode page : stored.path("pages")) {
            for (JsonNode lineNode : page.path("lines")) {
                ObjectNode line = (ObjectNode) lineNode;
                JsonNode edit = edits.get(line.path("id").asText());
                if (edit == null) {
                    continue;
                }
                if (edit.has("text")) {
                    String text = edit.get("text").asText("");
                    if (!text.equals(line.path("text").asText(""))) {
                        line.put("text", text);
                        changed++;
                    }
                }
                if (edit.has("checked")) {
                    line.put("checked", edit.get("checked").asBoolean(false));
                }
            }
        }
        stored.put("updatedAt", LocalDateTime.now().toString());
        writeAtomically(sidecar, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(stored));
        syncSidecarToStorage(resolved.bucket, resolved.objectName, sidecar);
        syncPagesAndIndex(docId, stored);
        log.info("OCR 校对保存 docId={} 修改行数={}", docId, changed);
        return stored;
    }

    // ---------------- 重新 OCR（老文档无 sidecar） ----------------

    /**
     * 对整档重新 OCR 生成校对数据。pageIndex >= 0 且已有 sidecar 时只重跑该页
     * 并合并进现有数据；无现有数据时直接整档生成。
     *
     * DPI 一致性：bbox 是渲染像素坐标，重建按 sidecar 的 sourceDpi 换算。
     * 单页重跑必须用 sidecar 存的 sourceDpi 渲染，否则新页坐标与 sourceDpi
     * 不匹配、文本层偏移缩放；整档（或无 sidecar）用配置 proofDpi 并写回。
     */
    public synchronized ObjectNode reOcr(String docId, int pageIndex) throws Exception {
        ResolvedPdf resolved = resolvePdf(docId);
        File pdf = resolved.file;
        File sidecar = ensureLocalSidecar(resolved);
        ObjectNode existing = null;
        if (pageIndex >= 0 && sidecar.exists()) {
            JsonNode node = MAPPER.readTree(sidecar);
            if (node.isObject()) {
                existing = (ObjectNode) node;
            }
        }
        boolean singlePage = existing != null;
        int storedDpi = singlePage ? existing.path("sourceDpi").asInt(0) : 0;
        int renderDpi = storedDpi > 0 ? storedDpi : proofDpi;
        File tempDir = Files.createTempDirectory("pdfutil-proof-ocr").toFile();
        try {
            List<File> images = new ArrayList<>();
            List<int[]> sizes = new ArrayList<>();
            try (PDDocument document = PDDocument.load(pdf)) {
                int pageCount = document.getNumberOfPages();
                if (pageCount == 0) {
                    throw new IllegalStateException("PDF 无页面");
                }
                if (pageIndex >= pageCount) {
                    throw new IllegalArgumentException("页码超出范围: " + (pageIndex + 1) + "/" + pageCount);
                }
                PDFRenderer renderer = new PDFRenderer(document);
                int from = singlePage ? pageIndex : 0;
                int to = singlePage ? pageIndex : pageCount - 1;
                for (int i = from; i <= to; i++) {
                    BufferedImage image = renderer.renderImageWithDPI(i, renderDpi, ImageType.RGB);
                    File png = new File(tempDir, "page-" + i + ".png");
                    ImageIO.write(image, "png", png);
                    images.add(png);
                    sizes.add(new int[]{image.getWidth(), image.getHeight()});
                    image.flush();
                }
            }
            JsonNode ocr = runRapidOcr(images);
            ObjectNode data;
            if (singlePage) {
                data = existing;
                // 坐标按 renderDpi 生成，sourceDpi 与之对齐（存量值缺失时补配置值）
                data.put("sourceDpi", renderDpi);
                ObjectNode page = buildPage(pageIndex, sizes.get(0), ocr.path("pages").path(0));
                JsonNode pagesNode = data.path("pages");
                ArrayNode pages = pagesNode.isArray() ? (ArrayNode) pagesNode : data.putArray("pages");
                boolean replaced = false;
                for (int i = 0; i < pages.size(); i++) {
                    if (pages.get(i).path("pageIndex").asInt(-1) == pageIndex) {
                        pages.set(i, page);
                        replaced = true;
                    }
                }
                if (!replaced) {
                    pages.add(page);
                }
            } else {
                data = MAPPER.createObjectNode();
                data.put("version", 1);
                data.put("sourceDpi", renderDpi);
                data.put("confidenceSource", "rapidocr 识别模型逐行 score；缺失为 null");
                ArrayNode pages = data.putArray("pages");
                for (int i = 0; i < images.size(); i++) {
                    pages.add(buildPage(i, sizes.get(i), ocr.path("pages").path(i)));
                }
            }
            data.put("updatedAt", LocalDateTime.now().toString());
            writeAtomically(sidecar, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            syncSidecarToStorage(resolved.bucket, resolved.objectName, sidecar);
            syncPagesAndIndex(docId, data);
            return data;
        } finally {
            deleteQuietly(tempDir);
        }
    }

    private ObjectNode buildPage(int pageIndex, int[] size, JsonNode ocrPage) {
        ObjectNode page = MAPPER.createObjectNode();
        page.put("pageIndex", pageIndex);
        page.put("imageWidth", size[0]);
        page.put("imageHeight", size[1]);
        ArrayNode lines = page.putArray("lines");
        if (ocrPage != null && ocrPage.isArray()) {
            int idx = 0;
            for (JsonNode item : ocrPage) {
                int[] bbox = bboxOf(item.path("text_region"));
                if (bbox == null) {
                    continue;
                }
                ObjectNode line = lines.addObject();
                line.put("id", "p" + pageIndex + "-l" + (idx++));
                String text = item.path("text").asText("");
                line.put("text", text);
                line.put("originalText", text);
                JsonNode conf = item.get("confidence");
                if (conf != null && conf.isNumber()) {
                    line.put("confidence", conf.asDouble());
                } else {
                    line.putNull("confidence");
                }
                ArrayNode box = line.putArray("bbox");
                for (int v : bbox) {
                    box.add(v);
                }
                line.put("checked", false);
            }
        }
        return page;
    }

    /** text_region 四点 -> [minX,minY,maxX,maxY]，与 HocrTextLayerAdder 一致。 */
    static int[] bboxOf(JsonNode region) {
        if (region == null || !region.isArray() || region.size() < 4) {
            return null;
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for (JsonNode point : region) {
            if (!point.isArray() || point.size() < 2) {
                return null;
            }
            minX = Math.min(minX, point.get(0).asInt());
            minY = Math.min(minY, point.get(1).asInt());
            maxX = Math.max(maxX, point.get(0).asInt());
            maxY = Math.max(maxY, point.get(1).asInt());
        }
        return new int[]{minX, minY, maxX, maxY};
    }

    private JsonNode runRapidOcr(List<File> images) throws Exception {
        File script = resolveScript();
        List<String> command = new ArrayList<>();
        command.add(pythonPath);
        command.add(script.getAbsolutePath());
        for (File image : images) {
            command.add(image.getAbsolutePath());
        }
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        // 输出必须并发排空：若先同步读到 EOF 再 waitFor，子进程挂死不关流时
        // 读循环永不返回，超时强杀永远走不到；反之不读流又会因管道写满死锁。
        StringBuilder output = new StringBuilder();
        Thread drainer = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (output) {
                        output.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
                // 进程被强杀时流关闭属正常，输出以已读部分为准
            }
        }, "rapidocr-output-drainer");
        drainer.setDaemon(true);
        drainer.start();
        int timeout = Math.max(300, images.size() * 30);
        boolean finished;
        try {
            finished = process.waitFor(timeout, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OCR 被中断");
        }
        if (!finished) {
            process.destroyForcibly();
            try {
                process.waitFor(10, TimeUnit.SECONDS);
                drainer.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("OCR 超时（" + timeout + " 秒）");
        }
        try {
            drainer.join(10000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 进度日志在 stderr（已合并），JSON 为最后一行以 { 开头的内容
        String drained;
        synchronized (output) {
            drained = output.toString();
        }
        String[] lines = drained.trim().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String candidate = lines[i].trim();
            if (candidate.startsWith("{")) {
                JsonNode node = MAPPER.readTree(candidate);
                if (node.has("pages")) {
                    return node;
                }
            }
        }
        throw new IllegalStateException("OCR 未返回有效结果，退出码=" + process.exitValue());
    }

    private File resolveScript() {
        String prop = System.getProperty("rapidocr.script.path");
        String[] candidates = {prop, rapidOcrScriptPath,
                System.getProperty("user.dir") + "/scripts/rapidocr_wrapper.py",
                "scripts/rapidocr_wrapper.py", "../scripts/rapidocr_wrapper.py"};
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isEmpty()) {
                File file = new File(candidate);
                if (file.exists()) {
                    return file;
                }
            }
        }
        throw new IllegalStateException("RapidOCR 脚本不存在: " + rapidOcrScriptPath);
    }

    // ---------------- 页面图渲染 ----------------

    /** 渲染指定页为 PNG 字节（校对台左图）。DPI 与校对数据 sourceDpi 对齐时框最准。 */
    public byte[] renderPageImage(String docId, int pageIndex, int dpi) throws IOException {
        File pdf = resolvePdfFile(docId);
        int useDpi = dpi > 0 ? Math.min(dpi, 400) : proofDpi;
        try (PDDocument document = PDDocument.load(pdf)) {
            if (pageIndex < 0 || pageIndex >= document.getNumberOfPages()) {
                throw new IllegalArgumentException("页码超出范围: " + (pageIndex + 1));
            }
            BufferedImage image = new PDFRenderer(document)
                    .renderImageWithDPI(pageIndex, useDpi, ImageType.RGB);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            image.flush();
            return out.toByteArray();
        }
    }

    // ---------------- 重建双层 PDF ----------------

    /**
     * 用修正文本按原坐标重建文本层。
     * 做法：按 sidecar sourceDpi 渲染现有 PDF 各页为图片层，再走
     * HocrTextLayerAdder 生成双层 PDF（坐标公式与初次转换完全一致）。
     * 注意图片层为重渲染结果，原始内嵌图若为高压缩 JPEG，画质以渲染 DPI 为准。
     *
     * 存储同步：本地文件只是文档存储的镜像，MinIO 部署下预览/下载读对象存储。
     * overwrite 把重建结果（及备份）上传回原文档的桶/对象名；new 按现有上传
     * 模式（raw + preview 双对象）存入文档存储并新建文档记录，产物可通过
     * 文档列表预览/下载/继续校对。本地存储模式下上传即写本地镜像，行为不变，
     * 且本地输出文件照常生成。同步失败时抛错，不报假成功。
     *
     * @param mode new=生成 {@code <name>-proofread.pdf} 并新建文档记录；
     *             overwrite=备份原文件后覆盖原文档对象
     * @return 重建结果（本地文件、产物文档 id、展示文件名）
     */
    public synchronized RebuildResult rebuildPdf(String docId, String mode) throws Exception {
        ResolvedPdf resolved = resolvePdf(docId);
        File pdf = resolved.file;
        ObjectNode data = loadProofData(docId);
        if (data == null) {
            throw new IllegalStateException("尚无 OCR 校对数据，请先重新 OCR");
        }
        int dpi = data.path("sourceDpi").asInt(proofDpi);
        File tempDir = Files.createTempDirectory("pdfutil-proof-rebuild").toFile();
        try {
            List<String> imagePaths = new ArrayList<>();
            List<Integer> widths = new ArrayList<>();
            List<Integer> heights = new ArrayList<>();
            try (PDDocument document = PDDocument.load(pdf)) {
                PDFRenderer renderer = new PDFRenderer(document);
                for (int i = 0; i < document.getNumberOfPages(); i++) {
                    BufferedImage image = renderer.renderImageWithDPI(i, dpi, ImageType.RGB);
                    File png = new File(tempDir, "page-" + i + ".png");
                    ImageIO.write(image, "png", png);
                    imagePaths.add(png.getAbsolutePath());
                    widths.add(image.getWidth());
                    heights.add(image.getHeight());
                    image.flush();
                }
            }
            String ocrJson = toOcrJson(data, imagePaths.size());
            File tempOut = new File(tempDir, "rebuilt.pdf");
            HocrTextLayerAdder.createDualLayerPdfFromOcr(
                    imagePaths.toArray(new String[0]), ocrJson,
                    widths.stream().mapToInt(Integer::intValue).toArray(),
                    heights.stream().mapToInt(Integer::intValue).toArray(),
                    tempOut.getAbsolutePath(), dpi);

            String baseName = pdf.getName().replaceFirst("(?i)\\.pdf$", "");
            if ("overwrite".equals(mode)) {
                File backup = new File(pdf.getParentFile(),
                        baseName + ".bak-" + LocalDateTime.now().format(TS) + ".pdf");
                Files.copy(pdf.toPath(), backup.toPath());
                // 备份先同步到文档存储（同目录对象名），同步失败则中止覆盖
                String backupObject = siblingObjectName(resolved.objectName, backup.getName());
                if (!minioStorageService.uploadFileStrict(
                        resolved.bucket, backupObject, backup, "application/pdf")) {
                    throw new IOException("备份同步到文档存储失败，已中止覆盖，本地备份保留: "
                            + backup.getName());
                }
                // 下载走 raw 对象：resolved 选中的是 preview 时，只覆盖 preview
                // 会让下载仍拿到校对前文件。raw 本身也是 PDF 且与 preview 不是
                // 同一对象时，raw 也要备份并同步重建结果；raw 是原始
                // docx/图片时绝不能覆盖（那是源文件）。
                DocInfo doc = resolved.doc;
                String bucketRaw = minioStorageService.getMinioProperties().getBucketRaw();
                String rawObject = doc.getRawStoragePath();
                boolean syncRaw = "pdf".equalsIgnoreCase(doc.getFileExt())
                        && rawObject != null && !rawObject.trim().isEmpty()
                        && rawObject.toLowerCase(Locale.ROOT).endsWith(".pdf")
                        && !(bucketRaw.equals(resolved.bucket)
                                && rawObject.equals(resolved.objectName));
                if (syncRaw) {
                    String rawBackupObject = siblingObjectName(rawObject, backup.getName());
                    File rawBackup = new File(tempDir, "raw-backup.pdf");
                    boolean rawExists = false;
                    try (InputStream in = minioStorageService.getObjectStream(bucketRaw, rawObject)) {
                        if (in != null) {
                            Files.copy(in, rawBackup.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            rawExists = rawBackup.length() > 0;
                        }
                    }
                    if (rawExists && !minioStorageService.uploadFileStrict(
                            bucketRaw, rawBackupObject, rawBackup, "application/pdf")) {
                        throw new IOException("原始 PDF 备份同步到文档存储失败，已中止覆盖，备份: "
                                + backup.getName());
                    }
                }
                try {
                    moveReplacing(tempOut, pdf);
                } catch (IOException e) {
                    throw new IOException("覆盖原文件失败（可能正被阅读器占用），备份已保留: "
                            + backup.getName() + "；原因: " + e.getMessage(), e);
                }
                // 重建结果上传回原对象，否则 MinIO 预览/下载仍是旧 PDF
                if (!minioStorageService.uploadFileStrict(
                        resolved.bucket, resolved.objectName, pdf, "application/pdf")) {
                    throw new IOException("重建文件已写入本地，但同步到文档存储失败，"
                            + "预览/下载可能仍为旧文件，请重试重建；备份: " + backup.getName());
                }
                if (syncRaw && !minioStorageService.uploadFileStrict(
                        bucketRaw, rawObject, pdf, "application/pdf")) {
                    throw new IOException("预览已更新，但重建文件同步到原始 PDF 对象失败，"
                            + "下载可能仍为旧文件，请重试重建；备份: " + backup.getName());
                }
                // sidecar 随新文件保留（坐标未变）并同步，备份文件不带 sidecar
                syncSidecarToStorage(resolved.bucket, resolved.objectName, sidecarFile(pdf));
                docInfoDao.update(resolved.doc);
                log.info("OCR 校对重建覆盖 docId={} backup={}", docId, backup.getName());
                return new RebuildResult(pdf, docId, pdf.getName());
            }
            File out = uniqueFile(pdf.getParentFile(), baseName + "-proofread.pdf");
            moveReplacing(tempOut, out);
            // 新文件复制一份 sidecar，后续可继续校对
            File sidecar = sidecarFile(pdf);
            if (sidecar.exists()) {
                Files.copy(sidecar.toPath(), sidecarFile(out).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            // 按现有上传模式存入文档存储并建文档记录，应用内可预览/下载/校对
            DocInfo source = resolved.doc;
            String newDocId = UUID.randomUUID().toString().replace("-", "");
            String displayName = proofreadDisplayName(source, baseName);
            String dateDir = new SimpleDateFormat("yyyy/MM/dd").format(new Date());
            String rawObject = "raw/" + dateDir + "/" + newDocId + "_" + displayName;
            String previewObject = "preview/" + newDocId + ".pdf";
            String bucketRaw = minioStorageService.getMinioProperties().getBucketRaw();
            String bucketPreview = minioStorageService.getMinioProperties().getBucketPreview();
            if (!minioStorageService.uploadFileStrict(bucketRaw, rawObject, out, "application/pdf")
                    || !minioStorageService.uploadFileStrict(
                            bucketPreview, previewObject, out, "application/pdf")) {
                throw new IOException("重建文件已生成本地文件 " + out.getName()
                        + "，但同步到文档存储失败，未创建文档记录，请重试");
            }
            // sidecar 放到新文档预览镜像旁并同步，校对台打开新文档即可继续校对
            File previewMirror = minioStorageService.getLocalFile(bucketPreview, previewObject);
            if (sidecar.exists()) {
                Files.copy(sidecar.toPath(), sidecarFile(previewMirror).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                syncSidecarToStorage(bucketPreview, previewObject, sidecarFile(previewMirror));
            }
            DocInfo created = new DocInfo();
            created.setId(newDocId);
            created.setFileName(displayName);
            created.setFileExt("pdf");
            created.setFileSize(out.length());
            created.setPageCount(imagePaths.size());
            created.setRawStoragePath(rawObject);
            created.setPreviewPdfPath(previewObject);
            created.setConvertType("PDF-DOUBLE");
            created.setStatus("SUCCESS");
            created.setOcrStatus("DONE");
            created.setDeptId(source.getDeptId());
            created.setFolderId(source.getFolderId());
            created.setCategory(source.getCategory());
            created.setSecurityLevel(source.getSecurityLevel());
            created.setTags(source.getTags());
            created.setCreateBy(source.getCreateBy());
            docInfoDao.insert(created);
            syncPagesAndIndex(newDocId, data);
            log.info("OCR 校对重建新文件 docId={} newDocId={} out={}", docId, newDocId, out.getName());
            return new RebuildResult(out, newDocId, displayName);
        } finally {
            deleteQuietly(tempDir);
        }
    }

    /** 同目录对象名：保留原对象名的目录前缀，换文件名。 */
    static String siblingObjectName(String objectName, String fileName) {
        int slash = objectName.lastIndexOf('/');
        return slash >= 0 ? objectName.substring(0, slash + 1) + fileName : fileName;
    }

    /** 新文档展示名：原文件名去扩展名 + -proofread.pdf（清洗为安全纯文件名）。 */
    static String proofreadDisplayName(DocInfo source, String fallbackBase) {
        String name = source.getFileName();
        String base = name != null && !name.trim().isEmpty()
                ? name.replaceFirst("(?i)\\.[^.]+$", "") : fallbackBase;
        return DocManagementService.sanitizeFileName(base + "-proofread.pdf", "pdf");
    }

    /** 校对数据 -> HocrTextLayerAdder 期望的 OCR JSON（pages[].{text,text_region}）。 */
    static String toOcrJson(ObjectNode data, int pageCount) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode pages = root.putArray("pages");
        Map<Integer, JsonNode> byIndex = new HashMap<>();
        for (JsonNode page : data.path("pages")) {
            byIndex.put(page.path("pageIndex").asInt(-1), page);
        }
        for (int i = 0; i < pageCount; i++) {
            ArrayNode pageArr = pages.addArray();
            JsonNode page = byIndex.get(i);
            if (page == null) {
                continue;
            }
            for (JsonNode line : page.path("lines")) {
                String text = line.path("text").asText("");
                JsonNode bbox = line.path("bbox");
                if (text.isEmpty() || !bbox.isArray() || bbox.size() < 4) {
                    continue;
                }
                int minX = bbox.get(0).asInt(), minY = bbox.get(1).asInt();
                int maxX = bbox.get(2).asInt(), maxY = bbox.get(3).asInt();
                ObjectNode item = pageArr.addObject();
                item.put("text", text);
                ArrayNode region = item.putArray("text_region");
                int[][] corners = {{minX, minY}, {maxX, minY}, {maxX, maxY}, {minX, maxY}};
                for (int[] corner : corners) {
                    ArrayNode point = region.addArray();
                    point.add(corner[0]);
                    point.add(corner[1]);
                }
                if (line.hasNonNull("confidence")) {
                    item.put("confidence", line.get("confidence").asDouble());
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    // ---------------- 工具 ----------------

    static void writeAtomically(File target, String content) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File temp = new File(parent, target.getName() + ".tmp-" + System.nanoTime());
        Files.write(temp.toPath(), content.getBytes(StandardCharsets.UTF_8));
        try {
            moveReplacing(temp, target);
        } catch (IOException e) {
            Files.deleteIfExists(temp.toPath());
            throw new IOException("保存失败（文件可能被占用）: " + target.getName()
                    + "；原因: " + e.getMessage(), e);
        }
    }

    private static void moveReplacing(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static File uniqueFile(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) {
            return file;
        }
        String base = name.replaceFirst("(?i)\\.pdf$", "");
        for (int i = 2; ; i++) {
            file = new File(dir, base + "-" + i + ".pdf");
            if (!file.exists()) {
                return file;
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteQuietly(child);
            }
        }
        file.delete();
    }
}
