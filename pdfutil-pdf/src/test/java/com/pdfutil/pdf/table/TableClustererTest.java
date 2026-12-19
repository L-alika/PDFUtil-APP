package com.pdfutil.pdf.table;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OCR 行框表格聚类：行/列重叠阈值、超宽标题行、缺格补空、同格拼接。
 * 坐标均为构造数据，页宽统一 1000（超宽阈值 600）。
 */
class TableClustererTest {

    private static TableClusterer.Item item(String text, int minX, int minY, int maxX, int maxY) {
        return new TableClusterer.Item(text, minX, minY, maxX, maxY, 0.99);
    }

    @Test
    void nullAndEmptyInputYieldEmptyGrid() {
        assertTrue(TableClusterer.cluster(null, 1000).isEmpty());
        assertTrue(TableClusterer.cluster(Collections.emptyList(), 1000).isEmpty());
    }

    @Test
    void blankAndNullItemsAreFiltered() {
        List<TableClusterer.Item> items = new ArrayList<>();
        items.add(null);
        items.add(item("   ", 0, 0, 100, 20));
        items.add(item(null, 200, 0, 300, 20));
        items.add(item("a", 0, 0, 100, 20));
        assertEquals(Collections.singletonList(Collections.singletonList("a")),
                TableClusterer.cluster(items, 1000));
    }

    @Test
    void simpleTwoByTwoGrid() {
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("a", 0, 0, 100, 20), item("b", 200, 0, 300, 20),
                item("c", 0, 40, 100, 60), item("d", 200, 40, 300, 60)), 1000);
        assertEquals(Arrays.asList(
                Arrays.asList("a", "b"),
                Arrays.asList("c", "d")), grid);
    }

    @Test
    void inputOrderDoesNotMatter() {
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("d", 200, 40, 300, 60), item("b", 200, 0, 300, 20),
                item("c", 0, 40, 100, 60), item("a", 0, 0, 100, 20)), 1000);
        assertEquals(Arrays.asList(
                Arrays.asList("a", "b"),
                Arrays.asList("c", "d")), grid);
    }

    @Test
    void missingCellIsFilledWithEmptyString() {
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("a", 0, 0, 100, 20), item("b", 200, 0, 300, 20),
                item("c", 0, 40, 100, 60)), 1000);
        assertEquals(Arrays.asList(
                Arrays.asList("a", "b"),
                Arrays.asList("c", "")), grid);
    }

    @Test
    void slightVerticalOffsetStaysInSameRow() {
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("a", 0, 0, 100, 20), item("b", 200, 5, 300, 25)), 1000);
        assertEquals(Collections.singletonList(Arrays.asList("a", "b")), grid);
    }

    @Test
    void separatedRowsAreNotMerged() {
        // y 区间不重叠且中心距 25 >= 平均行高 20*0.6=12，应分两行
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("a", 0, 0, 100, 20), item("b", 0, 25, 100, 45)), 1000);
        assertEquals(Arrays.asList(
                Collections.singletonList("a"),
                Collections.singletonList("b")), grid);
    }

    @Test
    void sameCellItemsJoinInXOrderWithSpace() {
        // hello/world x 重叠 40 > 较小宽度 100*0.3=30，同列同格；按 x 顺序拼接并 trim
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item(" world ", 60, 0, 160, 20),
                item("hello", 0, 0, 100, 20),
                item("x", 300, 0, 400, 20)), 1000);
        assertEquals(Collections.singletonList(Arrays.asList("hello world", "x")), grid);
    }

    @Test
    void columnOverlapThresholdIsStrictlyOverThirtyPercent() {
        // 重叠恰好 30（=较小宽度 100 的 30%）不合并，分两列
        assertEquals(Collections.singletonList(Arrays.asList("a", "b")),
                TableClusterer.cluster(Arrays.asList(
                        item("a", 0, 0, 100, 20), item("b", 70, 0, 170, 20)), 1000));
        // 重叠 31 > 30，合并为一列
        assertEquals(Collections.singletonList(Collections.singletonList("a b")),
                TableClusterer.cluster(Arrays.asList(
                        item("a", 0, 0, 100, 20), item("b", 69, 0, 169, 20)), 1000));
    }

    @Test
    void wideTitleDoesNotMergeColumnsAndLandsInFirstColumn() {
        // 标题宽 900 > 页宽 60%，不参与列形成；正文两列保持分离，标题落在第一列
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("TITLE", 0, 0, 900, 30),
                item("a", 0, 50, 100, 70), item("b", 200, 50, 300, 70)), 1000);
        assertEquals(Arrays.asList(
                Arrays.asList("TITLE", ""),
                Arrays.asList("a", "b")), grid);
    }

    @Test
    void onlyWideTitleYieldsSingleColumn() {
        assertEquals(Collections.singletonList(Collections.singletonList("TITLE")),
                TableClusterer.cluster(
                        Collections.singletonList(item("TITLE", 0, 0, 900, 30)), 1000));
    }

    @Test
    void zeroPageWidthDisablesWideTitleExclusion() {
        // pageWidth<=0 时超宽阈值为无穷，标题参与列形成并把正文并成一列（现状特征化）
        List<List<String>> grid = TableClusterer.cluster(Arrays.asList(
                item("TITLE", 0, 0, 900, 30),
                item("a", 0, 50, 100, 70), item("b", 200, 50, 300, 70)), 0);
        assertEquals(Arrays.asList(
                Collections.singletonList("TITLE"),
                Collections.singletonList("a b")), grid);
    }
}
