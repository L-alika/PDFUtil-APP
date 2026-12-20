package com.pdfutil.pdf.utils;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 档号口径集中定义后的语义钉住：三处用途宽严差异保持不变。 */
class ArchiveNumbersTest {

    @Test
    void partsSplitsAllSeparators() {
        assertEquals(Arrays.asList("WS", "2025", "D10", "A01", "0002"),
                ArchiveNumbers.parts("WS·2025*D10·A01-0002"));
        assertEquals(Collections.emptyList(), ArchiveNumbers.parts(null));
        assertEquals(Arrays.asList("A", "B"), ArchiveNumbers.parts("A--B-"));
    }

    @Test
    void looksLikeArchiveFileNameKeepsHyphenRule() {
        assertTrue(ArchiveNumbers.looksLikeArchiveFileName("J001-2013-Y-03-006"));
        assertTrue(ArchiveNumbers.looksLikeArchiveFileName("A-B"));
        // 纯 ·/* 分隔不认（沿用转换入口原口径）
        assertFalse(ArchiveNumbers.looksLikeArchiveFileName("WS·2025"));
        assertFalse(ArchiveNumbers.looksLikeArchiveFileName("scan001"));
        assertFalse(ArchiveNumbers.looksLikeArchiveFileName(null));
        assertFalse(ArchiveNumbers.looksLikeArchiveFileName("-"));
    }

    @Test
    void prefixAndSequenceForSorting() {
        assertArrayEquals(new String[]{"WS·2025*D10·A01-", "0002"},
                ArchiveNumbers.prefixAndSequence("WS·2025*D10·A01-0002.jpg"));
        assertArrayEquals(new String[]{"档号", "1"},
                ArchiveNumbers.prefixAndSequence("档号1.png"));
        assertNull(ArchiveNumbers.prefixAndSequence("scan.jpg"));
        assertNull(ArchiveNumbers.prefixAndSequence(null));
    }
}
