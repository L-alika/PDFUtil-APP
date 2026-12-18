package com.pdfutil.pdf.utils;

/**
 * 大小写不敏感子串匹配，不分配中间字符串。
 * 替代 text.toLowerCase().contains(keyword.toLowerCase())：
 * 后者对每条记录（乃至每页正文）都拷贝整串，批量检索时分配量 O(总文本量)。
 * regionMatches 逐位比较，平均复杂度与 contains 相同量级但零拷贝。
 */
public final class TextMatch {

    private TextMatch() {
    }

    public static boolean containsIgnoreCase(String text, String keyword) {
        if (text == null || keyword == null) {
            return false;
        }
        int max = text.length() - keyword.length();
        for (int i = 0; i <= max; i++) {
            if (text.regionMatches(true, i, keyword, 0, keyword.length())) {
                return true;
            }
        }
        return false;
    }
}
