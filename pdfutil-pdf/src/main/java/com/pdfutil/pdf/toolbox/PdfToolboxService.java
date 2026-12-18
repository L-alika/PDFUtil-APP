package com.pdfutil.pdf.toolbox;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * PDF 工具箱：压缩/加密/解密/水印/页码/书签/页面操作，PDFBox 实现。
 * 输出永不覆盖源文件（后缀区分，重名自动加序号）；密码不落盘不记日志；
 * 批量逐文件处理，单文件失败记录原因不中断整批。
 */
@Service
public class PdfToolboxService {

    private static final Logger log = LoggerFactory.getLogger(PdfToolboxService.class);
    private static final int MAX_FILES = 500;

    public ToolboxModels.Response execute(ToolboxModels.Request req) {
        if (req == null || req.operation == null) throw new IllegalArgumentException("operation 不能为空");
        String op = req.operation.trim().toLowerCase(Locale.ROOT);
        List<File> files = collect(req);
        if (files.isEmpty()) throw new IllegalArgumentException("没有可处理的 PDF 文件");
        if (files.size() > MAX_FILES) throw new IllegalArgumentException("单批最多 " + MAX_FILES + " 个文件");
        ToolboxModels.Response resp = new ToolboxModels.Response();
        resp.operation = op;
        resp.results = new ArrayList<>();
        for (File f : files) {
            ToolboxModels.FileResult r = new ToolboxModels.FileResult();
            r.inputPath = f.getAbsolutePath();
            r.fileName = f.getName();
            r.inputSize = f.length();
            try {
                File out = processOne(op, req, f, r);
                r.outputPath = out.getAbsolutePath();
                r.outputSize = out.length();
                r.success = true;
                resp.succeeded++;
            } catch (Exception e) {
                r.success = false;
                r.message = friendly(e);
                resp.failed++;
                log.warn("工具箱 {} 处理失败 {}: {}", op, f.getName(), r.message);
            }
            resp.results.add(r);
        }
        resp.total = files.size();
        return resp;
    }

    private String friendly(Exception e) {
        if (e instanceof InvalidPasswordException) return "密码错误或该 PDF 已加密需提供密码";
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private List<File> collect(ToolboxModels.Request req) {
        List<File> files = new ArrayList<>();
        if (req.files != null) {
            for (String p : req.files) {
                if (p == null || p.trim().isEmpty()) continue;
                File f = new File(p.trim());
                if (!f.isFile()) throw new IllegalArgumentException("文件不存在: " + p);
                if (!f.getName().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    throw new IllegalArgumentException("仅支持 PDF: " + f.getName());
                files.add(f);
            }
        }
        if (req.inputDir != null && !req.inputDir.trim().isEmpty()) {
            File dir = new File(req.inputDir.trim());
            if (!dir.isDirectory()) throw new IllegalArgumentException("输入目录不存在: " + req.inputDir);
            collectPdf(dir, files);
            files.sort(Comparator.comparing(File::getAbsolutePath));
        }
        return files;
    }

    private void collectPdf(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory()) collectPdf(c, out);
            else if (c.getName().toLowerCase(Locale.ROOT).endsWith(".pdf")) out.add(c);
        }
    }

    private File outputFile(ToolboxModels.Request req, File src, String suffix) throws IOException {
        File dir = (req.outputDir != null && !req.outputDir.trim().isEmpty())
                ? new File(req.outputDir.trim()) : src.getParentFile();
        if (dir == null) dir = new File(".");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("输出目录无法创建: " + dir);
        if (!dir.isDirectory()) throw new IOException("输出路径不是目录: " + dir);
        String name = src.getName();
        String base = name.substring(0, name.length() - 4);
        File out = new File(dir, base + suffix + ".pdf");
        int i = 1;
        while (out.exists() || sameFile(out, src)) {
            out = new File(dir, base + suffix + "-" + (++i) + ".pdf");
        }
        return out;
    }

    private boolean sameFile(File a, File b) {
        try { return a.getCanonicalPath().equals(b.getCanonicalPath()); }
        catch (IOException e) { return a.getAbsolutePath().equals(b.getAbsolutePath()); }
    }

    private PDDocument load(ToolboxModels.Request req, File f) throws IOException {
        String pw = req.password == null ? "" : req.password;
        return PDDocument.load(f, pw);
    }

    private File processOne(String op, ToolboxModels.Request req, File src,
                            ToolboxModels.FileResult r) throws Exception {
        switch (op) {
            case "compress": return compress(req, src, r);
            case "encrypt": return encrypt(req, src, r);
            case "decrypt": return decrypt(req, src, r);
            case "watermark": return watermark(req, src, r);
            case "pagenumber": return pageNumber(req, src, r);
            case "bookmarks": return bookmarks(req, src, r);
            case "rotate": return rotate(req, src, r);
            case "delete-pages": return deletePages(req, src, r);
            case "extract-pages": return extractPages(req, src, r);
            case "reorder": return reorder(req, src, r);
            default: throw new IllegalArgumentException("未知操作: " + op);
        }
    }

    // ---------- 压缩：图片按目标 DPI 重采样 + JPEG 重编码；只替换图片 XObject，文本层保留 ----------
    private File compress(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        int targetDpi = req.targetDpi == null ? 150 : clamp(req.targetDpi, 50, 600);
        float quality = req.jpegQuality == null ? 0.75f : Math.max(0.1f, Math.min(1f, req.jpegQuality));
        try (PDDocument doc = load(req, src)) {
            r.pageCount = doc.getNumberOfPages();
            int replaced = 0;
            for (PDPage page : doc.getPages()) {
                PDResources res = page.getResources();
                if (res == null) continue;
                float pageW = page.getMediaBox().getWidth();
                int maxPx = Math.max(1, Math.round(pageW / 72f * targetDpi));
                for (COSName name : res.getXObjectNames()) {
                    PDXObject xo = res.getXObject(name);
                    if (!(xo instanceof PDImageXObject)) continue;
                    PDImageXObject img = (PDImageXObject) xo;
                    BufferedImage bi = img.getImage();
                    if (bi == null) continue;
                    BufferedImage scaled = bi;
                    if (bi.getWidth() > maxPx) {
                        int h = Math.max(1, Math.round(bi.getHeight() * (float) maxPx / bi.getWidth()));
                        scaled = new BufferedImage(maxPx, h, BufferedImage.TYPE_INT_RGB);
                        Graphics2D g = scaled.createGraphics();
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                        g.setColor(Color.WHITE);
                        g.fillRect(0, 0, maxPx, h);
                        g.drawImage(bi, 0, 0, maxPx, h, null);
                        g.dispose();
                    } else if (bi.getType() != BufferedImage.TYPE_INT_RGB) {
                        BufferedImage rgb = new BufferedImage(bi.getWidth(), bi.getHeight(),
                                BufferedImage.TYPE_INT_RGB);
                        Graphics2D g = rgb.createGraphics();
                        g.setColor(Color.WHITE);
                        g.fillRect(0, 0, bi.getWidth(), bi.getHeight());
                        g.drawImage(bi, 0, 0, null);
                        g.dispose();
                        scaled = rgb;
                    }
                    PDImageXObject jpg = JPEGFactory.createFromImage(doc, scaled, quality);
                    res.put(name, jpg);
                    replaced++;
                }
            }
            File out = outputFile(req, src, "-compressed");
            doc.save(out);
            r.message = "重编码图片 " + replaced + " 张，目标 " + targetDpi + " DPI";
            return out;
        }
    }

    private File encrypt(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        if (req.userPassword == null || req.userPassword.isEmpty())
            throw new IllegalArgumentException("加密需设置打开密码");
        String owner = (req.ownerPassword == null || req.ownerPassword.isEmpty())
                ? req.userPassword : req.ownerPassword;
        try (PDDocument doc = load(req, src)) {
            r.pageCount = doc.getNumberOfPages();
            AccessPermission ap = new AccessPermission();
            ap.setCanPrint(req.allowPrint == null || req.allowPrint);
            ap.setCanExtractContent(req.allowCopy != null && req.allowCopy);
            ap.setCanModify(req.allowModify != null && req.allowModify);
            ap.setCanModifyAnnotations(req.allowModify != null && req.allowModify);
            ap.setCanFillInForm(true);
            StandardProtectionPolicy policy = new StandardProtectionPolicy(owner, req.userPassword, ap);
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            File out = outputFile(req, src, "-encrypted");
            doc.save(out);
            r.message = "已加密（AES-128）";
            return out;
        }
    }

    private File decrypt(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        if (req.password == null || req.password.isEmpty())
            throw new IllegalArgumentException("解密需提供原密码");
        try (PDDocument doc = load(req, src)) {
            r.pageCount = doc.getNumberOfPages();
            if (!doc.isEncrypted()) throw new IllegalArgumentException("该 PDF 未加密，无需解密");
            doc.setAllSecurityToBeRemoved(true);
            File out = outputFile(req, src, "-decrypted");
            doc.save(out);
            r.message = "已解密";
            return out;
        }
    }

    private PDFont loadFont(PDDocument doc) {
        for (String p : new String[]{"fonts/simhei.ttf", "fonts/simsunb.ttf"}) {
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(p)) {
                if (in != null) return PDType0Font.load(doc, in, true);
            } catch (Exception ignored) { }
        }
        return PDType1Font.HELVETICA;
    }

    private Color parseColor(String s, Color def) {
        if (s == null) return def;
        try { return Color.decode(s.trim()); } catch (Exception e) { return def; }
    }

    private File watermark(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        if (req.watermarkText == null || req.watermarkText.trim().isEmpty())
            throw new IllegalArgumentException("水印文字不能为空");
        String text = req.watermarkText.trim();
        float size = req.watermarkFontSize == null ? 36f : Math.max(6f, Math.min(200f, req.watermarkFontSize));
        float opacity = req.watermarkOpacity == null ? 0.25f : Math.max(0.05f, Math.min(1f, req.watermarkOpacity));
        float angle = req.watermarkAngle == null ? 45f : req.watermarkAngle;
        boolean tile = req.watermarkTile != null && req.watermarkTile;
        Color color = parseColor(req.watermarkColor, new Color(0x88, 0x88, 0x88));
        try (PDDocument doc = load(req, src)) {
            r.pageCount = doc.getNumberOfPages();
            PDFont font = loadFont(doc);
            float textW = font.getStringWidth(text) / 1000f * size;
            for (PDPage page : doc.getPages()) {
                PDRectangle box = page.getMediaBox();
                try (PDPageContentStream cs = new PDPageContentStream(doc, page,
                        PDPageContentStream.AppendMode.APPEND, true, true)) {
                    PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
                    gs.setNonStrokingAlphaConstant(opacity);
                    cs.setGraphicsStateParameters(gs);
                    cs.setNonStrokingColor(color);
                    List<float[]> centers = new ArrayList<>();
                    if (tile) {
                        float stepX = textW + 120, stepY = size * 4;
                        for (float y = stepY / 2; y < box.getHeight() + stepY; y += stepY)
                            for (float x = stepX / 2; x < box.getWidth() + stepX; x += stepX)
                                centers.add(new float[]{x, y});
                    } else {
                        centers.add(new float[]{box.getWidth() / 2, box.getHeight() / 2});
                    }
                    double rad = Math.toRadians(angle);
                    for (float[] c : centers) {
                        cs.saveGraphicsState();
                        cs.transform(new org.apache.pdfbox.util.Matrix(
                                (float) Math.cos(rad), (float) Math.sin(rad),
                                (float) -Math.sin(rad), (float) Math.cos(rad), c[0], c[1]));
                        cs.beginText();
                        cs.setFont(font, size);
                        cs.newLineAtOffset(-textW / 2, -size / 3);
                        cs.showText(text);
                        cs.endText();
                        cs.restoreGraphicsState();
                    }
                }
            }
            File out = outputFile(req, src, "-watermarked");
            doc.save(out);
            r.message = tile ? "已加平铺水印" : "已加居中水印";
            return out;
        }
    }

    private File pageNumber(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        String pos = req.pageNumberPosition == null ? "bottom-center" : req.pageNumberPosition;
        int start = req.pageNumberStart == null ? 1 : Math.max(0, req.pageNumberStart);
        String fmt = (req.pageNumberFormat == null || req.pageNumberFormat.isEmpty())
                ? "第{X}页/共{Y}页" : req.pageNumberFormat;
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            r.pageCount = total;
            PDFont font = loadFont(doc);
            float size = 10f;
            for (int i = 0; i < total; i++) {
                PDPage page = doc.getPage(i);
                PDRectangle box = page.getMediaBox();
                String label = fmt.replace("{X}", String.valueOf(start + i))
                        .replace("{Y}", String.valueOf(start + total - 1));
                float w = font.getStringWidth(label) / 1000f * size;
                float x, y;
                boolean top = pos.startsWith("top");
                y = top ? box.getHeight() - 24 : 24;
                if (pos.endsWith("left")) x = 36;
                else if (pos.endsWith("right")) x = box.getWidth() - 36 - w;
                else x = (box.getWidth() - w) / 2;
                try (PDPageContentStream cs = new PDPageContentStream(doc, page,
                        PDPageContentStream.AppendMode.APPEND, true, true)) {
                    cs.beginText();
                    cs.setFont(font, size);
                    cs.setNonStrokingColor(Color.DARK_GRAY);
                    cs.newLineAtOffset(x, y);
                    cs.showText(label);
                    cs.endText();
                }
            }
            File out = outputFile(req, src, "-pagenum");
            doc.save(out);
            r.message = "已加页码";
            return out;
        }
    }

    private File bookmarks(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            r.pageCount = total;
            boolean clear = req.clearBookmarks != null && req.clearBookmarks;
            boolean keep = req.keepExistingBookmarks != null && req.keepExistingBookmarks;
            PDDocumentOutline outline = doc.getDocumentCatalog().getDocumentOutline();
            if (clear || outline == null || !keep) {
                outline = new PDDocumentOutline();
                doc.getDocumentCatalog().setDocumentOutline(outline);
            }
            int added = 0;
            if (!clear) {
                List<ToolboxModels.BookmarkItem> items = new ArrayList<>();
                if (req.bookmarks != null) items.addAll(req.bookmarks);
                if (req.bookmarksFromFilename != null && req.bookmarksFromFilename && items.isEmpty()) {
                    ToolboxModels.BookmarkItem it = new ToolboxModels.BookmarkItem();
                    String n = src.getName();
                    it.title = n.substring(0, n.length() - 4);
                    it.page = 1;
                    items.add(it);
                }
                if (items.isEmpty()) throw new IllegalArgumentException("未提供书签条目");
                for (ToolboxModels.BookmarkItem it : items) {
                    if (it.title == null || it.title.trim().isEmpty()) continue;
                    int p = Math.max(1, Math.min(total, it.page));
                    PDOutlineItem item = new PDOutlineItem();
                    item.setTitle(it.title.trim());
                    PDPageFitDestination dest = new PDPageFitDestination();
                    dest.setPage(doc.getPage(p - 1));
                    PDActionGoTo action = new PDActionGoTo();
                    action.setDestination(dest);
                    item.setAction(action);
                    outline.addLast(item);
                    added++;
                }
            }
            File out = outputFile(req, src, "-bookmarked");
            doc.save(out);
            r.message = clear ? "已删除全部书签" : "已添加书签 " + added + " 条";
            return out;
        }
    }

    /** 解析页码表达式 "1,3,5-8"（1 起始），返回 0 起始有序去重列表；reorder 允许 "4-" 表示到末尾。 */
    static List<Integer> parsePages(String expr, int total, boolean allowOpenEnd) {
        if (expr == null || expr.trim().isEmpty()) throw new IllegalArgumentException("页码不能为空");
        List<Integer> out = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (String part : expr.split("[,，]")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-', 1);
            if (dash > 0) {
                int from = parsePageNum(part.substring(0, dash), total);
                String toStr = part.substring(dash + 1).trim();
                int to = toStr.isEmpty() && allowOpenEnd ? total : parsePageNum(toStr, total);
                if (to < from) throw new IllegalArgumentException("页码范围无效: " + part);
                for (int p = from; p <= to; p++) if (seen.add(p)) out.add(p - 1);
            } else {
                int p = parsePageNum(part, total);
                if (seen.add(p)) out.add(p - 1);
            }
        }
        if (out.isEmpty()) throw new IllegalArgumentException("页码为空");
        return out;
    }

    private static int parsePageNum(String s, int total) {
        int p;
        try { p = Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("页码不是数字: " + s); }
        if (p < 1 || p > total) throw new IllegalArgumentException("页码超出范围 1-" + total + ": " + p);
        return p;
    }

    private File rotate(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        int deg = req.rotateDegrees == null ? 90 : req.rotateDegrees;
        if (deg % 90 != 0) throw new IllegalArgumentException("旋转角度须为 90 的倍数");
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            r.pageCount = total;
            List<Integer> pages = (req.pages == null || req.pages.trim().isEmpty())
                    ? allPages(total) : parsePages(req.pages, total, false);
            for (int i : pages) {
                PDPage page = doc.getPage(i);
                page.setRotation(((page.getRotation() + deg) % 360 + 360) % 360);
            }
            File out = outputFile(req, src, "-rotated");
            doc.save(out);
            r.message = "已旋转 " + pages.size() + " 页 " + deg + "°";
            return out;
        }
    }

    private File deletePages(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            List<Integer> pages = parsePages(req.pages, total, false);
            if (pages.size() >= total) throw new IllegalArgumentException("不能删除全部页面");
            pages.sort(Comparator.reverseOrder());
            for (int i : pages) doc.removePage(i);
            r.pageCount = doc.getNumberOfPages();
            File out = outputFile(req, src, "-pages-deleted");
            doc.save(out);
            r.message = "已删除 " + pages.size() + " 页，剩 " + r.pageCount + " 页";
            return out;
        }
    }

    private File extractPages(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            List<Integer> pages = parsePages(req.pages, total, false);
            try (PDDocument out = new PDDocument()) {
                for (int i : pages) out.importPage(doc.getPage(i));
                r.pageCount = out.getNumberOfPages();
                File f = outputFile(req, src, "-extracted");
                out.save(f);
                r.message = "已提取 " + pages.size() + " 页";
                return f;
            }
        }
    }

    private File reorder(ToolboxModels.Request req, File src, ToolboxModels.FileResult r) throws Exception {
        try (PDDocument doc = load(req, src)) {
            int total = doc.getNumberOfPages();
            List<Integer> order = parsePages(req.pages, total, true);
            // 未列出的页按原顺序追加到末尾，避免丢页
            for (int i = 0; i < total; i++) if (!order.contains(i)) order.add(i);
            try (PDDocument out = new PDDocument()) {
                for (int i : order) out.importPage(doc.getPage(i));
                r.pageCount = out.getNumberOfPages();
                File f = outputFile(req, src, "-reordered");
                out.save(f);
                r.message = "已按新顺序排列 " + total + " 页";
                return f;
            }
        }
    }

    private List<Integer> allPages(int total) {
        List<Integer> l = new ArrayList<>();
        for (int i = 0; i < total; i++) l.add(i);
        return l;
    }

    private int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
