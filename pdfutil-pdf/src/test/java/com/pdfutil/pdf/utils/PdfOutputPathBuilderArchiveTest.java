package com.pdfutil.pdf.utils;

import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 档号格式检测/解析/拆分与 PDF 命名来源规则。档号均为构造数据。
 */
class PdfOutputPathBuilderArchiveTest {

    @Test
    void detectFormatByMiddleDot() {
        assertEquals(PdfOutputPathBuilder.ArchiveFormat.FORMAT_1,
                PdfOutputPathBuilder.detectFormat("J001-2013-Y-03-006"));
        assertEquals(PdfOutputPathBuilder.ArchiveFormat.FORMAT_2,
                PdfOutputPathBuilder.detectFormat("J001-WS·2016-Y-BGS-0005"));
        assertEquals(PdfOutputPathBuilder.ArchiveFormat.FORMAT_1,
                PdfOutputPathBuilder.detectFormat(null));
        assertEquals(PdfOutputPathBuilder.ArchiveFormat.FORMAT_1,
                PdfOutputPathBuilder.detectFormat(""));
    }

    @Test
    void parseFormat1() {
        Map<String, String> parts = PdfOutputPathBuilder.parseArchiveNumber("J001-2013-Y-03-006");
        assertEquals("J001", parts.get("quanzongHao"));
        assertEquals("2013", parts.get("niandu"));
        assertEquals("Y", parts.get("yeWuLeiBie"));
        assertEquals("03", parts.get("anJuanHao"));
        assertEquals("006", parts.get("jianHao"));
    }

    @Test
    void parseFormat2() {
        Map<String, String> parts = PdfOutputPathBuilder.parseArchiveNumber("J001-WS·2016-Y-BGS-0005");
        assertEquals("J001", parts.get("quanzongHao"));
        assertEquals("WS", parts.get("menLeiDaiMa"));
        assertEquals("2016", parts.get("niandu"));
        assertEquals("Y", parts.get("baoGuanQiXian"));
        assertEquals("BGS", parts.get("jiGouDaiMa"));
        assertEquals("0005", parts.get("jianHao"));
    }

    @Test
    void parsePartialAndEmpty() {
        assertTrue(PdfOutputPathBuilder.parseArchiveNumber(null).isEmpty());
        assertTrue(PdfOutputPathBuilder.parseArchiveNumber("").isEmpty());
        Map<String, String> parts = PdfOutputPathBuilder.parseArchiveNumber("J001-2013");
        assertEquals("J001", parts.get("quanzongHao"));
        assertEquals("2013", parts.get("niandu"));
        assertEquals(2, parts.size());
    }

    @Test
    void parseExtraSegmentsBeyondFifthAreIgnored() {
        Map<String, String> parts =
                PdfOutputPathBuilder.parseArchiveNumber("J001-2013-Y-03-006-EXTRA");
        assertEquals("006", parts.get("jianHao"));
        assertEquals(5, parts.size());
    }

    @Test
    void getArchivePartsSplitsAllSeparators() {
        assertEquals(Arrays.asList("J001", "2013", "Y", "03", "006"),
                PdfOutputPathBuilder.getArchiveParts("J001-2013-Y-03-006"));
        assertEquals(Arrays.asList("J001", "WS", "2016", "Y", "BGS", "0005"),
                PdfOutputPathBuilder.getArchiveParts("J001-WS·2016-Y-BGS-0005"));
        // 格式3：门类·年度*机构·期限-件号
        assertEquals(Arrays.asList("WS", "2025", "D10", "A01", "0002"),
                PdfOutputPathBuilder.getArchiveParts("WS·2025*D10·A01-0002"));
    }

    @Test
    void getArchivePartsDropsEmptySegments() {
        assertEquals(Collections.emptyList(), PdfOutputPathBuilder.getArchiveParts(null));
        assertEquals(Collections.emptyList(), PdfOutputPathBuilder.getArchiveParts(""));
        assertEquals(Arrays.asList("A", "B"), PdfOutputPathBuilder.getArchiveParts("A--B-"));
        assertEquals(Collections.emptyList(), PdfOutputPathBuilder.getArchiveParts("·"));
    }

    @Test
    void pdfBaseNameFromSourceFile() {
        String source = Paths.get("in", "scan001.jpg").toString();
        String outputDir = Paths.get("out", "J001-2013").toString();
        assertEquals("scan001", PdfOutputPathBuilder.getPdfBaseName(outputDir, source, 2));
    }

    @Test
    void pdfBaseNameFromArchiveLikeFolder() {
        String source = Paths.get("in", "scan001.jpg").toString();
        // 文件夹名含 - 且像档号时用文件夹名
        assertEquals("J001-2013", PdfOutputPathBuilder.getPdfBaseName(
                Paths.get("out", "J001-2013").toString(), source, 1));
        // 文件夹名含数字也视为档号特征
        assertEquals("archive2024", PdfOutputPathBuilder.getPdfBaseName(
                Paths.get("out", "archive2024").toString(), source, 1));
    }

    @Test
    void pdfBaseNameFallsBackToSourceForGenericFolder() {
        String source = Paths.get("in", "scan001.jpg").toString();
        assertEquals("scan001", PdfOutputPathBuilder.getPdfBaseName(
                Paths.get("out", "output").toString(), source, 1));
        // 过短文件夹名（如盘符残段）同样回退源文件名
        assertEquals("scan001", PdfOutputPathBuilder.getPdfBaseName(
                Paths.get("out", "cs").toString(), source, 1));
    }

    @Test
    void pdfBaseNameInvalidSourceRuleDefaultsToFolderRule() {
        String source = Paths.get("in", "scan001.jpg").toString();
        String outputDir = Paths.get("out", "J001-2013").toString();
        assertEquals("J001-2013", PdfOutputPathBuilder.getPdfBaseName(outputDir, source, 99));
        assertEquals("J001-2013", PdfOutputPathBuilder.getPdfBaseName(outputDir, source, 0));
    }
}
