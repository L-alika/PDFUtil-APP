package com.pdfutil.pdf.utils;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 档号口径的单一定义处。此前三处各写一份、口径并存：
 * 排序提取（DesktopApiController）、路径分段（PdfOutputPathBuilder）、
 * 文件名档号判定（PdfConvertSimpleService）。三者用途不同、判定宽严不同，
 * 这里集中定义并注明差异，调用方不再各自维护正则/分隔符规则：
 *
 * - {@link #parts(String)}：按 -、·、* 全部分段（路径构建用，最细）；
 * - {@link #looksLikeArchiveFileName(String)}：文件名含 - 且至少两段
 *   才认作档号（转换入口判定，沿用原口径：纯 ·/* 分隔不认）；
 * - {@link #prefixAndSequence(String)}：排序用，末尾序号提取，
 *   带分隔符优先、无分隔符容错（最宽，普通文件名带尾号也命中）。
 */
public final class ArchiveNumbers {

    /** 档号末尾序号（带分隔符）：如 WS·2025*D10·A01-0002 中的 0002 */
    private static final Pattern SEQ_WITH_SEPARATOR = Pattern.compile("[-*·_](\\d+)$");

    /** 档号末尾序号（不带分隔符的容错匹配）：如 档号1 中的 1 */
    private static final Pattern SEQ_AT_END = Pattern.compile("(\\d+)$");

    private ArchiveNumbers() {
    }

    /** 按 -、·、* 全部分段，丢弃空段。null/空返回空列表。 */
    public static List<String> parts(String archiveNumber) {
        List<String> parts = new ArrayList<>();
        if (archiveNumber == null || archiveNumber.isEmpty()) {
            return parts;
        }
        for (String part : archiveNumber.split("-")) {
            for (String sub : part.replace("·", "*").split("\\*")) {
                if (!sub.isEmpty()) {
                    parts.add(sub);
                }
            }
        }
        return parts;
    }

    /**
     * 文件名（不含扩展名）是否像档号：含 - 且 - 分段至少两段。
     * 沿用转换入口原口径，不放宽到纯 ·/* 分隔，避免普通文件名被误认档号。
     */
    public static boolean looksLikeArchiveFileName(String nameWithoutExt) {
        return nameWithoutExt != null
                && nameWithoutExt.contains("-")
                && nameWithoutExt.split("-").length >= 2;
    }

    /**
     * 从文件名提取 [前缀, 末尾序号数字串] 供排序；无尾号返回 null。
     * 前缀保留分隔符（如 "WS·2025*D10·A01-"），同前缀视为同一系列。
     */
    public static String[] prefixAndSequence(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        String name = fileName;
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex > 0) {
            name = fileName.substring(0, dotIndex);
        }
        Matcher matcher = SEQ_WITH_SEPARATOR.matcher(name);
        if (matcher.find()) {
            return new String[]{name.substring(0, matcher.start(1)), matcher.group(1)};
        }
        matcher = SEQ_AT_END.matcher(name);
        if (matcher.find()) {
            return new String[]{name.substring(0, matcher.start(1)), matcher.group(1)};
        }
        return null;
    }
}
