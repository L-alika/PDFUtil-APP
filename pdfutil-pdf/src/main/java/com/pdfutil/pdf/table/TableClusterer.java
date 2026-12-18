package com.pdfutil.pdf.table;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * OCR 行框 -> 表格网格聚类（纯逻辑，无 IO）。
 *
 * 行聚类：按中心 y 排序，与当前行 y 区间重叠超过较小高度一半、
 * 或中心距小于平均行高 0.6 倍的归同一行（容忍轻微倾斜/错位）。
 * 列切分：全部行框的 x 区间按重叠合并（重叠超过较小宽度 30% 视为同列），
 * 无框线表格靠列间空白自然分离；超宽标题行（宽 > 页宽 60%）不参与列形成，
 * 避免把所有列并成一列，标题文本落在第一列。
 * 同行同列多框按 x 顺序空格拼接；缺格补空字符串。
 *
 * 限制：合并单元格会被拆到首列、跨页表格逐页独立、严重倾斜需先校正。
 */
public final class TableClusterer {

    public static class Item {
        public String text;
        public int minX, minY, maxX, maxY;
        public Double confidence;
        public Item(String text, int minX, int minY, int maxX, int maxY, Double confidence) {
            this.text = text; this.minX = minX; this.minY = minY;
            this.maxX = maxX; this.maxY = maxY; this.confidence = confidence;
        }
        int width() { return Math.max(1, maxX - minX); }
        int height() { return Math.max(1, maxY - minY); }
        double centerY() { return (minY + maxY) / 2.0; }
    }

    private TableClusterer() {}

    public static List<List<String>> cluster(List<Item> items, int pageWidth) {
        List<List<String>> grid = new ArrayList<>();
        if (items == null || items.isEmpty()) return grid;
        List<Item> sorted = new ArrayList<>();
        for (Item it : items) {
            if (it != null && it.text != null && !it.text.trim().isEmpty()) sorted.add(it);
        }
        if (sorted.isEmpty()) return grid;

        // ---- 列形成 ----
        int wideThreshold = pageWidth > 0 ? (int) (pageWidth * 0.6) : Integer.MAX_VALUE;
        List<int[]> columns = new ArrayList<>(); // [minX,maxX]
        List<Item> byX = new ArrayList<>(sorted);
        byX.sort(Comparator.comparingInt(a -> a.minX));
        for (Item it : byX) {
            if (it.width() > wideThreshold) continue;
            boolean merged = false;
            for (int[] col : columns) {
                int overlap = Math.min(col[1], it.maxX) - Math.max(col[0], it.minX);
                int smaller = Math.min(col[1] - col[0], it.width());
                if (overlap > smaller * 0.3) {
                    col[0] = Math.min(col[0], it.minX);
                    col[1] = Math.max(col[1], it.maxX);
                    merged = true;
                    break;
                }
            }
            if (!merged) columns.add(new int[]{it.minX, it.maxX});
        }
        if (columns.isEmpty()) columns.add(new int[]{0, Math.max(1, pageWidth)});
        columns.sort(Comparator.comparingInt(c -> c[0]));
        // 合并后可能相邻重叠，再扫一遍合并
        List<int[]> mergedCols = new ArrayList<>();
        for (int[] col : columns) {
            if (!mergedCols.isEmpty()) {
                int[] last = mergedCols.get(mergedCols.size() - 1);
                int overlap = Math.min(last[1], col[1]) - Math.max(last[0], col[0]);
                int smaller = Math.min(last[1] - last[0], col[1] - col[0]);
                if (overlap > smaller * 0.3) {
                    last[1] = Math.max(last[1], col[1]);
                    continue;
                }
            }
            mergedCols.add(new int[]{col[0], col[1]});
        }
        columns = mergedCols;

        // ---- 行聚类 ----
        sorted.sort(Comparator.comparingDouble(Item::centerY).thenComparingInt(a -> a.minX));
        List<List<Item>> rows = new ArrayList<>();
        List<int[]> rowSpans = new ArrayList<>(); // [minY,maxY]
        for (Item it : sorted) {
            boolean placed = false;
            if (!rows.isEmpty()) {
                int[] span = rowSpans.get(rowSpans.size() - 1);
                int overlap = Math.min(span[1], it.maxY) - Math.max(span[0], it.minY);
                int smallerH = Math.min(span[1] - span[0], it.height());
                double centerDist = Math.abs(it.centerY() - (span[0] + span[1]) / 2.0);
                double avgH = ((span[1] - span[0]) + it.height()) / 2.0;
                if (overlap > smallerH * 0.5 || centerDist < avgH * 0.6) {
                    rows.get(rows.size() - 1).add(it);
                    span[0] = Math.min(span[0], it.minY);
                    span[1] = Math.max(span[1], it.maxY);
                    placed = true;
                }
            }
            if (!placed) {
                List<Item> row = new ArrayList<>();
                row.add(it);
                rows.add(row);
                rowSpans.add(new int[]{it.minY, it.maxY});
            }
        }

        // ---- 填格 ----
        for (List<Item> row : rows) {
            List<List<Item>> cells = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) cells.add(new ArrayList<>());
            for (Item it : row) {
                // 超宽标题行不参与列形成，填格时固定落第一列：按最大重叠分配的话，
                // 标题从后面列上方开始时会落到第 2 列之后，预览/导出错位。
                if (it.width() > wideThreshold) {
                    cells.get(0).add(it);
                    continue;
                }
                int best = 0, bestOverlap = Integer.MIN_VALUE;
                for (int i = 0; i < columns.size(); i++) {
                    int[] col = columns.get(i);
                    int overlap = Math.min(col[1], it.maxX) - Math.max(col[0], it.minX);
                    if (overlap > bestOverlap) { bestOverlap = overlap; best = i; }
                }
                cells.get(best).add(it);
            }
            List<String> outRow = new ArrayList<>();
            for (List<Item> cell : cells) {
                cell.sort(Comparator.comparingInt(a -> a.minX));
                StringBuilder sb = new StringBuilder();
                for (Item it : cell) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(it.text.trim());
                }
                outRow.add(sb.toString());
            }
            grid.add(outRow);
        }
        return grid;
    }
}
