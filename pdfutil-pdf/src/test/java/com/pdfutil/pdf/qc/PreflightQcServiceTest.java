package com.pdfutil.pdf.qc;

import com.pdfutil.pdf.config.QcProperties;
import com.pdfutil.pdf.qc.QcModels.CheckItem;
import com.pdfutil.pdf.qc.QcModels.FileResult;
import com.pdfutil.pdf.qc.QcModels.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 质检判定阈值：DPI 分档（默认 <150 不合格 / <200 警告）、空白/近空白占比、
 * 模糊拉普拉斯方差、文件头嗅探、CSV 公式注入中和。
 * dpiCheck/pageQualityChecks 为 private，经反射调用，不改生产代码可见性。
 */
class PreflightQcServiceTest {

    private PreflightQcService service;
    private QcProperties props;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        service = new PreflightQcService();
        props = new QcProperties();
        Field f = PreflightQcService.class.getDeclaredField("props");
        f.setAccessible(true);
        f.set(service, props);
    }

    private CheckItem dpiCheck(double dpi) throws Exception {
        Method m = PreflightQcService.class.getDeclaredMethod("dpiCheck", double.class, String.class);
        m.setAccessible(true);
        try {
            return (CheckItem) m.invoke(service, dpi, "元数据");
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private FileResult pageQuality(BufferedImage image) throws Exception {
        Method m = PreflightQcService.class.getDeclaredMethod(
                "pageQualityChecks", BufferedImage.class, String.class, FileResult.class);
        m.setAccessible(true);
        FileResult result = new FileResult();
        try {
            m.invoke(service, image, "", result);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
        return result;
    }

    private static CheckItem findCheck(FileResult result, String namePart) {
        for (CheckItem check : result.getChecks()) {
            if (check.getName().contains(namePart)) {
                return check;
            }
        }
        return null;
    }

    private static BufferedImage solidImage(int w, int h, Color color) {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return image;
    }

    // ---------- DPI 阈值 ----------

    @ParameterizedTest(name = "DPI {0} -> {1}（默认阈值 fail<150 warn<200）")
    @CsvSource({
            "72, FAIL",
            "149.9, FAIL",
            "150, WARN",
            "199.9, WARN",
            "200, PASS",
            "300, PASS"
    })
    void dpiThresholdsWithDefaults(double dpi, String expected) throws Exception {
        assertEquals(expected, dpiCheck(dpi).getStatus());
    }

    @Test
    void dpiThresholdsFollowCustomProperties() throws Exception {
        props.setDpiFail(100);
        props.setDpiWarn(120);
        assertEquals("FAIL", dpiCheck(99).getStatus());
        assertEquals("WARN", dpiCheck(100).getStatus());
        assertEquals("PASS", dpiCheck(120).getStatus());
    }

    // ---------- 空白 / 模糊 ----------

    @Test
    void allWhitePageIsBlankFailAndSkipsBlur() throws Exception {
        FileResult result = pageQuality(solidImage(200, 200, Color.WHITE));
        CheckItem blank = findCheck(result, "空白页");
        assertEquals("FAIL", blank.getStatus());
        // 空白页不做模糊判定，避免误报
        assertNull(findCheck(result, "模糊"));
    }

    @Test
    void nearBlankPageIsWarn() throws Exception {
        // 200x200 中 100 个黑像素，非白占比 0.25%，介于空白 0.1% 与近空白 1% 之间
        BufferedImage image = solidImage(200, 200, Color.WHITE);
        for (int i = 0; i < 100; i++) {
            image.setRGB(i, 0, Color.BLACK.getRGB());
        }
        FileResult result = pageQuality(image);
        CheckItem blank = findCheck(result, "空白页");
        assertEquals("WARN", blank.getStatus());
    }

    @Test
    void uniformGrayPageIsBlurFail() throws Exception {
        // 全灰：非白占比 100% 不判空白，拉普拉斯方差 0 < 100 判模糊不合格
        FileResult result = pageQuality(solidImage(200, 200, new Color(128, 128, 128)));
        assertNull(findCheck(result, "空白页"));
        CheckItem blur = findCheck(result, "模糊");
        assertEquals("FAIL", blur.getStatus());
    }

    @Test
    void sharpCheckerboardPassesBlankAndBlur() throws Exception {
        BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 200; y++) {
            for (int x = 0; x < 200; x++) {
                image.setRGB(x, y, ((x + y) % 2 == 0 ? Color.BLACK : Color.WHITE).getRGB());
            }
        }
        FileResult result = pageQuality(image);
        CheckItem pass = findCheck(result, "空白/模糊");
        assertEquals("PASS", pass.getStatus());
    }

    @Test
    void laplacianVarianceBasics() {
        int[][] uniform = new int[10][10];
        for (int[] row : uniform) {
            Arrays.fill(row, 128);
        }
        assertEquals(0.0, PreflightQcService.laplacianVariance(uniform), 0.001);
        // 小于 3x3 直接返回 0
        assertEquals(0.0, PreflightQcService.laplacianVariance(new int[][]{{0, 1}, {2, 3}}), 0.001);

        int[][] checker = new int[50][50];
        for (int y = 0; y < 50; y++) {
            for (int x = 0; x < 50; x++) {
                checker[y][x] = (x + y) % 2 == 0 ? 0 : 255;
            }
        }
        assertTrue(PreflightQcService.laplacianVariance(checker) > 500);
    }

    @Test
    void toGraySampleDownscalesKeepingAspect() {
        int[][] gray = PreflightQcService.toGraySample(solidImage(1600, 800, Color.WHITE), 800);
        assertEquals(400, gray.length);
        assertEquals(800, gray[0].length);
        int[][] small = PreflightQcService.toGraySample(solidImage(100, 50, Color.WHITE), 800);
        assertEquals(50, small.length);
        assertEquals(100, small[0].length);
    }

    @Test
    void estimateSkewNeedsEnoughDarkPoints() {
        int[][] white = new int[100][100];
        for (int[] row : white) {
            Arrays.fill(row, 255);
        }
        assertEquals(0.0, PreflightQcService.estimateSkew(white), 0.001);

        // 水平黑线条纹：投影方差在 0 度最大
        int[][] lines = new int[200][200];
        for (int y = 0; y < 200; y++) {
            Arrays.fill(lines[y], y % 10 < 2 ? 0 : 255);
        }
        assertEquals(0.0, PreflightQcService.estimateSkew(lines), 0.001);
    }

    // ---------- 文件头嗅探 / 扩展名 ----------

    private File writeBytes(String name, int... values) throws Exception {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        Path path = tempDir.resolve(name);
        Files.write(path, bytes);
        return path.toFile();
    }

    @Test
    void sniffRecognizesMagicBytes() throws Exception {
        assertEquals("pdf", PreflightQcService.sniff(
                writeBytes("a.pdf", (byte) '%', (byte) 'P', (byte) 'D', (byte) 'F', (byte) '-')));
        assertEquals("jpeg", PreflightQcService.sniff(
                writeBytes("a.jpg", (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0)));
        assertEquals("png", PreflightQcService.sniff(
                writeBytes("a.png", (byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G')));
        assertEquals("bmp", PreflightQcService.sniff(
                writeBytes("a.bmp", (byte) 'B', (byte) 'M', 0, 0)));
        assertEquals("gif", PreflightQcService.sniff(
                writeBytes("a.gif", (byte) 'G', (byte) 'I', (byte) 'F', (byte) '8')));
        assertEquals("tiff", PreflightQcService.sniff(
                writeBytes("a.tif", (byte) 'I', (byte) 'I', 42, 0)));
        assertEquals("tiff", PreflightQcService.sniff(
                writeBytes("b.tif", (byte) 'M', (byte) 'M', 0, 42)));
        assertEquals("webp", PreflightQcService.sniff(writeBytes("a.webp",
                (byte) 'R', (byte) 'I', (byte) 'F', (byte) 'F', 0, 0, 0, 0,
                (byte) 'W', (byte) 'E', (byte) 'B', (byte) 'P')));
    }

    @Test
    void sniffRejectsUnknownAndShortFiles() throws Exception {
        assertNull(PreflightQcService.sniff(writeBytes("a.bin", (byte) 1, (byte) 2, (byte) 3, (byte) 4)));
        assertNull(PreflightQcService.sniff(writeBytes("b.bin", (byte) '%', (byte) 'P')));
        assertNull(PreflightQcService.sniff(tempDir.resolve("missing.pdf").toFile()));
    }

    @Test
    void extExtraction() {
        assertEquals("pdf", PreflightQcService.ext(new File("A.PDF")));
        assertEquals("gz", PreflightQcService.ext(new File("a.tar.gz")));
        assertEquals("", PreflightQcService.ext(new File("noext")));
        assertEquals("", PreflightQcService.ext(new File("trailing.")));
    }

    // ---------- inspect 整体 ----------

    @Test
    void inspectZeroByteFileFails() throws Exception {
        FileResult result = service.inspect(writeBytes("empty.pdf"));
        assertEquals("FAIL", result.getStatus());
        assertEquals("FAIL", findCheck(result, "完整性").getStatus());
    }

    @Test
    void inspectUnknownMagicFails() throws Exception {
        FileResult result = service.inspect(writeBytes("x.pdf", (byte) 1, (byte) 2, (byte) 3, (byte) 4));
        assertEquals("FAIL", result.getStatus());
    }

    @Test
    void inspectExtensionMismatchFails() throws Exception {
        // PNG 文件头但扩展名 .pdf
        FileResult result = service.inspect(writeBytes("fake.pdf",
                (byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G', 0x0D, 0x0A, 0x1A, 0x0A));
        assertEquals("FAIL", result.getStatus());
        assertEquals("FAIL", findCheck(result, "格式一致性").getStatus());
    }

    @Test
    void inspectBlankPngFailsOverall() throws Exception {
        File png = tempDir.resolve("blank.png").toFile();
        ImageIO.write(solidImage(400, 400, Color.WHITE), "png", png);
        FileResult result = service.inspect(png);
        assertEquals("FAIL", result.getStatus());
        assertEquals("FAIL", findCheck(result, "空白页").getStatus());
    }

    // ---------- CSV ----------

    @Test
    void toCsvNeutralizesFormulaInjectionAndQuotes() {
        Job job = new Job();
        job.setId("job1");
        job.setStatus("COMPLETED");
        FileResult result = new FileResult();
        result.setFileName("=cmd.pdf");
        result.setPath("C:\\tmp\\\"quoted\".pdf");
        result.setStatus("FAIL");
        result.setSizeBytes(123);
        result.setChecks(Collections.singletonList(
                new CheckItem("完整性", "FAIL", "0 字节", "零字节")));
        job.setResults(Collections.singletonList(result));

        String csv = service.toCsv(job);
        assertTrue(csv.startsWith("\uFEFF"), "CSV 应带 BOM");
        // 以 = 开头的字段前置单引号中和公式注入
        assertTrue(csv.contains("\"'=cmd.pdf\""), csv);
        // 内部双引号翻倍
        assertTrue(csv.contains("\"\"quoted\"\""), csv);
        assertTrue(csv.contains("不合格"), csv);
    }

    @Test
    void supportedExtsIncludesPdfAndImages() {
        List<String> exts = service.supportedExts();
        assertTrue(exts.contains("pdf"));
        assertTrue(exts.contains("png"));
        assertFalse(exts.contains("txt"));
    }
}
