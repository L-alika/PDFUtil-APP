package com.pdfutil.pdf.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pdfutil.common.storage.MinioStorageService;
import com.pdfutil.pdf.dao.DocInfoDao;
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
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /** 重新 OCR / 页面渲染 DPI，与双层 PDF extractDpi 默认一致。 */
    @Value("${pdfutil.pdf.proofreading.dpi:${pdfutil.pdf.extractDpi:200}}")
    private int proofDpi;

    @Value("${pdfutil.pdf.pythonPath:python}")
    private String pythonPath;

    @Value("${pdfutil.pdf.rapidOcrScriptPath:./scripts/rapidocr_wrapper.py}")
    private String rapidOcrScriptPath;

    // ---------------- 文档与文件定位 ----------------

    /** 文档对应的本地双层 PDF（优先预览 PDF，其次原始 PDF）。 */
    public File resolvePdfFile(String docId) {
        DocInfo doc = docInfoDao.findById(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在: " + docId);
        }
        File file = null;
        if (doc.getPreviewPdfPath() != null && !doc.getPreviewPdfPath().isEmpty()) {
            file = minioStorageService.getLocalFile(
                    minioStorageService.getMinioProperties().getBucketPreview(), doc.getPreviewPdfPath());
        }
        if ((file == null || !file.exists()) && "pdf".equalsIgnoreCase(doc.getFileExt())
                && doc.getRawStoragePath() != null) {
            file = minioStorageService.getLocalFile(
                    minioStorageService.getMinioProperties().getBucketRaw(), doc.getRawStoragePath());
        }
        if (file == null || !file.exists()) {
            throw new IllegalStateException("未找到文档的本地 PDF 文件，请先完成转换/预览生成");
        }
        return file;
    }

    public static File sidecarFile(File pdfFile) {
        return new File(pdfFile.getParentFile(), pdfFile.getName() + ".ocr.json");
    }

    // ---------------- 读取 / 保存校对数据 ----------------

    /** 读取 sidecar；不存在返回 null（前端提示重新 OCR）。 */
    public ObjectNode loadProofData(String docId) throws IOException {
        File sidecar = sidecarFile(resolvePdfFile(docId));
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
        File pdf = resolvePdfFile(docId);
        File sidecar = sidecarFile(pdf);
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
        log.info("OCR 校对保存 docId={} 修改行数={}", docId, changed);
        return stored;
    }

    // ---------------- 重新 OCR（老文档无 sidecar） ----------------

    /**
     * 对整档重新 OCR 生成校对数据。pageIndex >= 0 时只重跑该页并合并进现有数据
     * （无现有数据时先整档生成再替换该页不成立，直接整档）。
     */
    public synchronized ObjectNode reOcr(String docId, int pageIndex) throws Exception {
        File pdf = resolvePdfFile(docId);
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
                int from = pageIndex >= 0 ? pageIndex : 0;
                int to = pageIndex >= 0 ? pageIndex : pageCount - 1;
                for (int i = from; i <= to; i++) {
                    BufferedImage image = renderer.renderImageWithDPI(i, proofDpi, ImageType.RGB);
                    File png = new File(tempDir, "page-" + i + ".png");
                    ImageIO.write(image, "png", png);
                    images.add(png);
                    sizes.add(new int[]{image.getWidth(), image.getHeight()});
                    image.flush();
                }
            }
            JsonNode ocr = runRapidOcr(images);
            ObjectNode data;
            File sidecar = sidecarFile(pdf);
            if (pageIndex >= 0 && sidecar.exists()) {
                data = (ObjectNode) MAPPER.readTree(sidecar);
                ObjectNode page = buildPage(pageIndex, sizes.get(0), ocr.path("pages").path(0));
                ArrayNode pages = (ArrayNode) data.path("pages");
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
                data.put("sourceDpi", proofDpi);
                data.put("confidenceSource", "rapidocr 识别模型逐行 score；缺失为 null");
                ArrayNode pages = data.putArray("pages");
                for (int i = 0; i < images.size(); i++) {
                    pages.add(buildPage(i, sizes.get(i), ocr.path("pages").path(i)));
                }
            }
            data.put("updatedAt", LocalDateTime.now().toString());
            writeAtomically(sidecar, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data));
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
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append('\n');
            }
        }
        int timeout = Math.max(300, images.size() * 30);
        if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("OCR 超时（" + timeout + " 秒）");
        }
        // 进度日志在 stderr（已合并），JSON 为最后一行以 { 开头的内容
        String[] lines = output.toString().trim().split("\n");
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
     * @param mode new=生成 {@code <name>-proofread.pdf}；overwrite=备份原文件后覆盖
     * @return 输出文件
     */
    public synchronized File rebuildPdf(String docId, String mode) throws Exception {
        File pdf = resolvePdfFile(docId);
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
                try {
                    moveReplacing(tempOut, pdf);
                } catch (IOException e) {
                    throw new IOException("覆盖原文件失败（可能正被阅读器占用），备份已保留: "
                            + backup.getName() + "；原因: " + e.getMessage(), e);
                }
                // sidecar 随新文件保留（坐标未变），备份文件不带 sidecar
                log.info("OCR 校对重建覆盖 docId={} backup={}", docId, backup.getName());
                return pdf;
            }
            File out = uniqueFile(pdf.getParentFile(), baseName + "-proofread.pdf");
            moveReplacing(tempOut, out);
            // 新文件复制一份 sidecar，后续可继续校对
            File sidecar = sidecarFile(pdf);
            if (sidecar.exists()) {
                Files.copy(sidecar.toPath(), sidecarFile(out).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("OCR 校对重建新文件 docId={} out={}", docId, out.getName());
            return out;
        } finally {
            deleteQuietly(tempDir);
        }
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
