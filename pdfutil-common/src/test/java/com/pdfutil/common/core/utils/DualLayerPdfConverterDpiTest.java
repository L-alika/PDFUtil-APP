package com.pdfutil.common.core.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DPI 解析边界：强制 DPI（image.force.dpi）的合法区间 72-600，
 * 以及无元数据时按像素尺寸推断 DPI 的 A4 匹配与宽度分档。
 * 强制值不合法时走 detectImageDpi，文件不存在固定回退 300，
 * 因此用不存在的路径隔离 Python/PIL 检测，不依赖本机环境。
 */
class DualLayerPdfConverterDpiTest {

    private String originalForced;

    @TempDir
    Path tempDir;

    @BeforeEach
    void saveProperty() {
        originalForced = System.getProperty("image.force.dpi");
    }

    @AfterEach
    void restoreProperty() {
        if (originalForced == null) {
            System.clearProperty("image.force.dpi");
        } else {
            System.setProperty("image.force.dpi", originalForced);
        }
    }

    private String missingImage() {
        return tempDir.resolve("not-exists.png").toString();
    }

    // ---------- inferDpiFromImageSize ----------

    @ParameterizedTest(name = "A4 {0}x{1} -> {2} DPI")
    @CsvSource({
            "2480, 3508, 300",   // A4 竖版 300
            "3508, 2480, 300",   // A4 横版 300
            "1240, 1754, 150",
            "1754, 1240, 150",
            "595, 842, 72",
            "842, 595, 72"
    })
    void inferMatchesA4Sizes(int width, int height, float expected) {
        assertEquals(expected, DualLayerPdfConverter.inferDpiFromImageSize(width, height), 0.001f);
    }

    @Test
    void inferA4ToleranceIsStrictlyLessThanTenPercent() {
        // 595 的 10% 是 59.5：偏差 59 仍匹配 A4@72，偏差 60 不匹配、落到宽度分档 96
        assertEquals(72f, DualLayerPdfConverter.inferDpiFromImageSize(654, 842), 0.001f);
        assertEquals(96f, DualLayerPdfConverter.inferDpiFromImageSize(655, 842), 0.001f);
    }

    @ParameterizedTest(name = "maxDim 分档 {0}x{1} -> {2} DPI")
    @CsvSource({
            "2000, 1000, 300",   // >=2000
            "1999, 1000, 150",
            "1200, 800, 150",    // >=1200
            "1199, 800, 96",
            "600, 400, 96",      // >=600
            "599, 400, 72",
            "0, 0, 72",
            "-100, -50, 72"
    })
    void inferFallsBackToWidthBands(int width, int height, float expected) {
        assertEquals(expected, DualLayerPdfConverter.inferDpiFromImageSize(width, height), 0.001f);
    }

    // ---------- resolveSourceDpi：强制值 ----------

    @ParameterizedTest(name = "强制 DPI {0} 被接受")
    @ValueSource(strings = {"72", "600", "300", "150.5", " 200 "})
    void forcedDpiWithinRangeIsUsed(String forced) {
        System.setProperty("image.force.dpi", forced);
        assertEquals(Float.parseFloat(forced.trim()),
                DualLayerPdfConverter.resolveSourceDpi(missingImage(), 100, 100), 0.001f);
    }

    @ParameterizedTest(name = "强制 DPI [{0}] 不合法，回退自动检测（文件不存在=300）")
    @ValueSource(strings = {"71.9", "600.1", "0", "-300", "auto", "AUTO", "abc", "NaN", "Infinity", "1e3", " "})
    void forcedDpiOutsideRangeFallsBack(String forced) {
        System.setProperty("image.force.dpi", forced);
        assertEquals(300f,
                DualLayerPdfConverter.resolveSourceDpi(missingImage(), 100, 100), 0.001f);
    }

    @Test
    void noForcedDpiFallsBackToDetection() {
        System.clearProperty("image.force.dpi");
        assertEquals(300f,
                DualLayerPdfConverter.resolveSourceDpi(missingImage(), 2480, 3508), 0.001f);
    }

    @Test
    void detectMissingFileReturns300RegardlessOfSize() {
        // 注意：文件不存在时固定 300，不按尺寸推断（与无法读元数据时的推断路径不同）
        assertEquals(300f, DualLayerPdfConverter.detectImageDpi(missingImage(), 595, 842), 0.001f);
    }
}
