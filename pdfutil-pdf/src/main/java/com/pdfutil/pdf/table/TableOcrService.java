package com.pdfutil.pdf.table;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 表格识别转 Excel：图片/PDF 页 OCR 行框 -> TableClusterer 聚类 -> 网格，
 * 前端预览校对后导出 xlsx/csv。OCR 复用 rapidocr_wrapper.py 链路（与校对台一致）。
 */
@Service
public class TableOcrService {

    private static final Logger log = LoggerFactory.getLogger(TableOcrService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> IMAGE_EXT = new HashSet<>(Arrays.asList(
            "png", "jpg", "jpeg", "bmp", "tif", "tiff", "webp"));
    private static final int MAX_FILES = 50;
    private static final int MAX_PAGES = 200;

    @Value("${pdfutil.pdf.pythonPath:python}")
    private String pythonPath;
    @Value("${pdfutil.pdf.rapidOcrScriptPath:./scripts/rapidocr_wrapper.py}")
    private String rapidOcrScriptPath;
    @Value("${pdfutil.pdf.proofreading.dpi:${pdfutil.pdf.extractDpi:200}}")
    private int renderDpi;

    public static class RecognizeRequest {
        public List<String> paths;
        public Integer dpi;
    }

    public static class ExportRequest {
        public String outputDir;
        public String fileName;
        public String format; // xlsx / csv
        public Boolean headerBold;
        public Boolean mergeSheets;
        public List<SheetData> sheets;
    }

    public static class SheetData {
        public String name;
        public List<List<String>> rows;
    }

    /** 批量识别，逐文件报告，单文件失败不中断。 */
    public Map<String, Object> recognize(RecognizeRequest req) {
        if (req == null || req.paths == null || req.paths.isEmpty()) {
            throw new IllegalArgumentException("请提供要识别的文件路径");
        }
        if (req.paths.size() > MAX_FILES) {
            throw new IllegalArgumentException("单批最多 " + MAX_FILES + " 个文件");
        }
        int dpi = req.dpi != null && req.dpi > 0 ? Math.min(req.dpi, 400) : renderDpi;
        List<Map<String, Object>> results = new ArrayList<>();
        for (String path : req.paths) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("path", path);
            try {
                File file = validateInput(path);
                r.put("name", file.getName());
                r.put("sheets", recognizeFile(file, dpi));
                r.put("success", true);
            } catch (Exception e) {
                r.put("success", false);
                r.put("error", e.getMessage());
                log.warn("表格识别失败 {}: {}", path, e.getMessage());
            }
            results.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("results", results);
        return out;
    }

    private List<Map<String, Object>> recognizeFile(File file, int dpi) throws Exception {
        String ext = ext(file.getName());
        File tempDir = Files.createTempDirectory("pdfutil-table-ocr").toFile();
        try {
            List<File> images = new ArrayList<>();
            List<Integer> widths = new ArrayList<>();
            if ("pdf".equals(ext)) {
                try (PDDocument doc = PDDocument.load(file)) {
                    if (doc.isEncrypted()) throw new IllegalArgumentException("PDF 已加密，无法识别");
                    int pages = doc.getNumberOfPages();
                    if (pages == 0) throw new IllegalArgumentException("PDF 无页面");
                    if (pages > MAX_PAGES) throw new IllegalArgumentException("页数超过上限 " + MAX_PAGES);
                    PDFRenderer renderer = new PDFRenderer(doc);
                    for (int i = 0; i < pages; i++) {
                        BufferedImage image = renderer.renderImageWithDPI(i, dpi, ImageType.RGB);
                        File png = new File(tempDir, "page-" + i + ".png");
                        ImageIO.write(image, "png", png);
                        images.add(png);
                        widths.add(image.getWidth());
                        image.flush();
                    }
                }
            } else if (IMAGE_EXT.contains(ext)) {
                // 逐帧读取（多页 TIFF 每帧一页），单帧图片即一页
                try (javax.imageio.stream.ImageInputStream iis = ImageIO.createImageInputStream(file)) {
                    java.util.Iterator<javax.imageio.ImageReader> readers = ImageIO.getImageReaders(iis);
                    if (!readers.hasNext()) throw new IllegalArgumentException("图片无法解码");
                    javax.imageio.ImageReader reader = readers.next();
                    try {
                        reader.setInput(iis);
                        int frames = reader.getNumImages(true);
                        if (frames > MAX_PAGES) throw new IllegalArgumentException("帧数超过上限 " + MAX_PAGES);
                        for (int i = 0; i < frames; i++) {
                            BufferedImage image = reader.read(i);
                            if (image == null) continue;
                            File png = new File(tempDir, "frame-" + i + ".png");
                            ImageIO.write(image, "png", png);
                            images.add(png);
                            widths.add(image.getWidth());
                            image.flush();
                        }
                    } finally {
                        reader.dispose();
                    }
                }
                if (images.isEmpty()) throw new IllegalArgumentException("图片无法解码");
            } else {
                throw new IllegalArgumentException("不支持的文件类型: " + ext);
            }
            JsonNode ocr = runRapidOcr(images);
            List<Map<String, Object>> sheets = new ArrayList<>();
            for (int i = 0; i < images.size(); i++) {
                List<TableClusterer.Item> items = parseItems(ocr.path("pages").path(i));
                Map<String, Object> sheet = new LinkedHashMap<>();
                sheet.put("name", stripExt(file.getName()) + "-p" + (i + 1));
                sheet.put("pageIndex", i);
                sheet.put("rows", TableClusterer.cluster(items, widths.get(i)));
                sheets.add(sheet);
            }
            return sheets;
        } finally {
            deleteQuietly(tempDir);
        }
    }

    private List<TableClusterer.Item> parseItems(JsonNode ocrPage) {
        List<TableClusterer.Item> items = new ArrayList<>();
        if (ocrPage == null || !ocrPage.isArray()) return items;
        for (JsonNode item : ocrPage) {
            JsonNode region = item.path("text_region");
            if (!region.isArray() || region.size() < 4) continue;
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
            boolean ok = true;
            for (JsonNode point : region) {
                if (!point.isArray() || point.size() < 2) { ok = false; break; }
                minX = Math.min(minX, point.get(0).asInt());
                minY = Math.min(minY, point.get(1).asInt());
                maxX = Math.max(maxX, point.get(0).asInt());
                maxY = Math.max(maxY, point.get(1).asInt());
            }
            if (!ok) continue;
            JsonNode conf = item.get("confidence");
            items.add(new TableClusterer.Item(item.path("text").asText(""),
                    minX, minY, maxX, maxY,
                    conf != null && conf.isNumber() ? conf.asDouble() : null));
        }
        return items;
    }

    /** 导出校对后的网格为 xlsx/csv，写到 outputDir，返回文件路径。 */
    public Map<String, Object> export(ExportRequest req) throws IOException {
        if (req == null || req.sheets == null || req.sheets.isEmpty()) {
            throw new IllegalArgumentException("没有可导出的数据");
        }
        if (req.outputDir == null || req.outputDir.trim().isEmpty()) {
            throw new IllegalArgumentException("请提供输出目录");
        }
        File dir = new File(req.outputDir.trim()).getCanonicalFile();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalArgumentException("输出目录不可用: " + dir);
        }
        if (req.sheets.size() > 500) throw new IllegalArgumentException("表数量超过上限 500");
        for (SheetData sd : req.sheets) {
            if (sd.rows != null && sd.rows.size() > 100000) {
                throw new IllegalArgumentException("单表行数超过上限 100000");
            }
            if (sd.rows != null) {
                for (List<String> row : sd.rows) {
                    if (row != null && row.size() > 1000) {
                        throw new IllegalArgumentException("单表列数超过上限 1000");
                    }
                }
            }
        }
        String format = req.format == null ? "xlsx" : req.format.trim().toLowerCase(Locale.ROOT);
        if (!"xlsx".equals(format) && !"csv".equals(format)) {
            throw new IllegalArgumentException("格式仅支持 xlsx/csv");
        }
        String base = sanitizeFileName(req.fileName);
        File out = uniqueFile(dir, base, format);
        boolean headerBold = req.headerBold == null || req.headerBold;
        if ("xlsx".equals(format)) {
            writeXlsx(out, req.sheets, headerBold, Boolean.TRUE.equals(req.mergeSheets));
        } else {
            writeCsv(out, req.sheets, Boolean.TRUE.equals(req.mergeSheets));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("outputPath", out.getAbsolutePath());
        result.put("size", out.length());
        return result;
    }

    private void writeXlsx(File out, List<SheetData> sheets, boolean headerBold, boolean merge) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             FileOutputStream fos = new FileOutputStream(out)) {
            CellStyle border = wb.createCellStyle();
            border.setBorderTop(BorderStyle.THIN);
            border.setBorderBottom(BorderStyle.THIN);
            border.setBorderLeft(BorderStyle.THIN);
            border.setBorderRight(BorderStyle.THIN);
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.cloneStyleFrom(border);
            if (headerBold) {
                Font font = wb.createFont();
                font.setBold(true);
                headerStyle.setFont(font);
            }
            List<SheetData> effective = merge ? mergeSheets(sheets) : sheets;
            Set<String> usedNames = new HashSet<>();
            for (SheetData data : effective) {
                Sheet sheet = wb.createSheet(uniqueSheetName(data.name, usedNames));
                List<List<String>> rows = data.rows == null ? new ArrayList<>() : data.rows;
                int maxCols = 0;
                for (List<String> row : rows) maxCols = Math.max(maxCols, row == null ? 0 : row.size());
                int[] widths = new int[maxCols];
                for (int r = 0; r < rows.size(); r++) {
                    Row excelRow = sheet.createRow(r);
                    List<String> row = rows.get(r) == null ? new ArrayList<>() : rows.get(r);
                    for (int c = 0; c < maxCols; c++) {
                        String value = c < row.size() && row.get(c) != null ? row.get(c) : "";
                        Cell cell = excelRow.createCell(c);
                        // 字符串单元格：以 = 开头也不会被当公式（POI 不解析）
                        cell.setCellValue(value);
                        cell.setCellStyle(r == 0 ? headerStyle : border);
                        widths[c] = Math.max(widths[c], displayWidth(value));
                    }
                }
                for (int c = 0; c < maxCols; c++) {
                    int w = Math.min(60, Math.max(10, widths[c] + 2));
                    sheet.setColumnWidth(c, w * 256);
                }
                if (!rows.isEmpty()) sheet.createFreezePane(0, 1);
            }
            wb.write(fos);
        }
    }

    private void writeCsv(File out, List<SheetData> sheets, boolean merge) throws IOException {
        List<SheetData> effective = merge ? mergeSheets(sheets) : sheets;
        try (Writer w = new OutputStreamWriter(new FileOutputStream(out), StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            boolean first = true;
            for (SheetData data : effective) {
                if (!first) w.write("\r\n");
                first = false;
                if (effective.size() > 1) {
                    w.write(csvCell("# " + (data.name == null ? "" : data.name)));
                    w.write("\r\n");
                }
                if (data.rows == null) continue;
                for (List<String> row : data.rows) {
                    if (row == null) { w.write("\r\n"); continue; }
                    for (int c = 0; c < row.size(); c++) {
                        if (c > 0) w.write(',');
                        w.write(csvCell(row.get(c)));
                    }
                    w.write("\r\n");
                }
            }
        }
    }

    private List<SheetData> mergeSheets(List<SheetData> sheets) {
        SheetData merged = new SheetData();
        merged.name = "表格";
        merged.rows = new ArrayList<>();
        for (SheetData s : sheets) {
            if (s.rows != null) merged.rows.addAll(s.rows);
        }
        return Arrays.asList(merged);
    }

    /** CSV 公式注入中和 + 引号包裹（与质检导出一致）。 */
    static String csvCell(String value) {
        String v = value == null ? "" : value;
        String stripped = v.replaceFirst("^[\\s\\t\\r]+", "");
        if (!stripped.isEmpty() && "=+-@\t\r".indexOf(stripped.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return '"' + v.replace("\"", "\"\"") + '"';
    }

    private int displayWidth(String value) {
        int w = 0;
        for (char ch : value.toCharArray()) w += ch > 127 ? 2 : 1;
        return w;
    }

    private String uniqueSheetName(String name, Set<String> used) {
        String base = name == null || name.trim().isEmpty() ? "表格" : name.trim();
        base = base.replaceAll("[\\\\/:*?\\[\\]]", "_");
        if (base.length() > 31) base = base.substring(0, 31);
        String candidate = base;
        int n = 2;
        while (!used.add(candidate)) {
            String suffix = "-" + n++;
            candidate = base.substring(0, Math.min(base.length(), 31 - suffix.length())) + suffix;
        }
        return candidate;
    }

    private String sanitizeFileName(String name) {
        String base = name == null ? "" : new File(name.trim()).getName();
        base = stripExt(base).replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return base.isEmpty() ? "table-ocr" : base;
    }

    private File uniqueFile(File dir, String base, String ext) {
        File f = new File(dir, base + "." + ext);
        int n = 1;
        while (f.exists()) f = new File(dir, base + "-" + (n++) + "." + ext);
        return f;
    }

    private File validateInput(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) throw new IllegalArgumentException("路径为空");
        File file = new File(path.trim()).getCanonicalFile();
        if (!file.isFile()) throw new IllegalArgumentException("文件不存在: " + path);
        return file;
    }

    private String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i <= 0 ? name : name.substring(0, i);
    }

    private JsonNode runRapidOcr(List<File> images) throws Exception {
        File script = resolveScript();
        List<String> command = new ArrayList<>();
        command.add(pythonPath);
        command.add(script.getAbsolutePath());
        for (File image : images) command.add(image.getAbsolutePath());
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        Thread drainer = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (output) { output.append(line).append('\n'); }
                }
            } catch (IOException ignored) {
            }
        }, "table-ocr-drainer");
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
            throw new IllegalStateException("OCR 超时（" + timeout + " 秒）");
        }
        drainer.join(10000);
        String drained;
        synchronized (output) { drained = output.toString(); }
        String[] lines = drained.trim().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String candidate = lines[i].trim();
            if (candidate.startsWith("{")) {
                JsonNode node = MAPPER.readTree(candidate);
                if (node.has("pages")) return node;
            }
        }
        throw new IllegalStateException("OCR 未返回有效结果，退出码=" + process.exitValue());
    }

    private File resolveScript() {
        String[] candidates = {System.getProperty("rapidocr.script.path"), rapidOcrScriptPath,
                System.getProperty("user.dir") + "/scripts/rapidocr_wrapper.py",
                "scripts/rapidocr_wrapper.py", "../scripts/rapidocr_wrapper.py"};
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isEmpty()) {
                File file = new File(candidate);
                if (file.exists()) return file;
            }
        }
        throw new IllegalStateException("RapidOCR 脚本不存在: " + rapidOcrScriptPath);
    }

    private void deleteQuietly(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteQuietly(child);
        file.delete();
    }
}
