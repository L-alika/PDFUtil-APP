package com.pdfutil.pdf.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 转换前质检阈值配置（pdfutil.qc.*），默认值与项目 DPI 配置对齐：
 * 项目 extractDpi/imageForceDpi 为 200，故低于 200 警告、低于 150 不合格。
 */
@Component
@ConfigurationProperties(prefix = "pdfutil.qc")
public class QcProperties {
    private int dpiWarn = 200;
    private int dpiFail = 150;
    /** 非白像素占比低于此值判空白页（0-1） */
    private double blankNonWhiteRatio = 0.001;
    /** 非白像素占比低于此值判近空白警告 */
    private double nearBlankNonWhiteRatio = 0.01;
    /** 拉普拉斯方差低于此值判模糊不合格 */
    private double blurFailVariance = 100;
    /** 拉普拉斯方差低于此值判模糊警告 */
    private double blurWarnVariance = 500;
    /** 倾斜检测（实验性，投影法），默认关 */
    private boolean skewEnabled = false;
    private double skewWarnDegrees = 1.0;
    private double skewFailDegrees = 3.0;
    /** 单个 PDF 最多逐页检测页数，超出只查前 N 页并警告 */
    private int maxPagesPerPdf = 100;
    /** 页数超过此值警告（疑似合并件/异常） */
    private int pdfPageWarn = 1000;
    /** 文件数不超过此值同步返回，超过异步轮询 */
    private int syncThreshold = 20;
    /** 单批最多文件数 */
    private int maxFiles = 5000;

    public int getDpiWarn() { return dpiWarn; }
    public void setDpiWarn(int v) { this.dpiWarn = v; }
    public int getDpiFail() { return dpiFail; }
    public void setDpiFail(int v) { this.dpiFail = v; }
    public double getBlankNonWhiteRatio() { return blankNonWhiteRatio; }
    public void setBlankNonWhiteRatio(double v) { this.blankNonWhiteRatio = v; }
    public double getNearBlankNonWhiteRatio() { return nearBlankNonWhiteRatio; }
    public void setNearBlankNonWhiteRatio(double v) { this.nearBlankNonWhiteRatio = v; }
    public double getBlurFailVariance() { return blurFailVariance; }
    public void setBlurFailVariance(double v) { this.blurFailVariance = v; }
    public double getBlurWarnVariance() { return blurWarnVariance; }
    public void setBlurWarnVariance(double v) { this.blurWarnVariance = v; }
    public boolean isSkewEnabled() { return skewEnabled; }
    public void setSkewEnabled(boolean v) { this.skewEnabled = v; }
    public double getSkewWarnDegrees() { return skewWarnDegrees; }
    public void setSkewWarnDegrees(double v) { this.skewWarnDegrees = v; }
    public double getSkewFailDegrees() { return skewFailDegrees; }
    public void setSkewFailDegrees(double v) { this.skewFailDegrees = v; }
    public int getMaxPagesPerPdf() { return maxPagesPerPdf; }
    public void setMaxPagesPerPdf(int v) { this.maxPagesPerPdf = v; }
    public int getPdfPageWarn() { return pdfPageWarn; }
    public void setPdfPageWarn(int v) { this.pdfPageWarn = v; }
    public int getSyncThreshold() { return syncThreshold; }
    public void setSyncThreshold(int v) { this.syncThreshold = v; }
    public int getMaxFiles() { return maxFiles; }
    public void setMaxFiles(int v) { this.maxFiles = v; }
}
