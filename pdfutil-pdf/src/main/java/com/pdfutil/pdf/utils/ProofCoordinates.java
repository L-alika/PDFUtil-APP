package com.pdfutil.pdf.utils;

/**
 * OCR 校对台坐标换算（纯函数，无状态）。
 *
 * 三套坐标系：
 * 1. OCR 像素坐标：原点左上，单位为渲染图片像素。rapidocr_wrapper 输出的
 *    text_region 四点坐标即此系，bbox 取四点 min/max（与 HocrTextLayerAdder
 *    .parseBoundingBox 一致）。
 * 2. PDF 页面坐标：原点左下，单位 point（1/72 英寸）。双层 PDF 页面尺寸
 *    pdfW = imageW / dpi * 72，pdfH = imageH / dpi * 72
 *    （HocrTextLayerAdder.addOcrPageToDocument）。
 * 3. 前端渲染坐标：图片在浏览器中按 CSS 像素缩放显示，行框用百分比定位
 *    （left = x / imageW * 100%），与显示缩放无关，无需知道实际渲染尺寸。
 *
 * 像素 -> PDF：scale = 72 / dpi；pdfX = x * scale；
 * pdfYBottom = pdfH - yMax * scale（Y 轴翻转，取框底边）。
 */
public final class ProofCoordinates {

    private ProofCoordinates() {
    }

    /** 像素长度 -> PDF point 长度。 */
    public static float pixelToPdf(float pixels, float dpi) {
        return pixels * 72.0f / dpi;
    }

    /** PDF point 长度 -> 像素长度（pixelToPdf 的逆运算）。 */
    public static float pdfToPixel(float points, float dpi) {
        return points * dpi / 72.0f;
    }

    /** 图片像素尺寸 -> PDF 页面尺寸（point）。 */
    public static float pageSizePt(int imagePixels, float dpi) {
        return imagePixels / dpi * 72.0f;
    }

    /**
     * OCR bbox（像素，左上原点 [minX,minY,maxX,maxY]）-> PDF 矩形
     * [x, yBottom, width, height]（point，左下原点）。
     * 与 HocrTextLayerAdder 中 pdfX/pdfYBottom/actualTextWidth/Height 公式一致。
     */
    public static float[] bboxPixelToPdfRect(int[] bbox, int imageHeight, float dpi) {
        float scale = 72.0f / dpi;
        float pdfHeight = pageSizePt(imageHeight, dpi);
        float x = bbox[0] * scale;
        float yBottom = pdfHeight - bbox[3] * scale;
        float width = (bbox[2] - bbox[0]) * scale;
        float height = (bbox[3] - bbox[1]) * scale;
        return new float[]{x, yBottom, width, height};
    }

    /**
     * OCR bbox（像素）-> 前端百分比定位 [left%, top%, width%, height%]。
     * top 以图片顶部为基准（与像素系同向，不翻转），配合 position:absolute 使用。
     */
    public static double[] bboxToPercent(int[] bbox, int imageWidth, int imageHeight) {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return new double[]{0, 0, 0, 0};
        }
        return new double[]{
                bbox[0] * 100.0 / imageWidth,
                bbox[1] * 100.0 / imageHeight,
                (bbox[2] - bbox[0]) * 100.0 / imageWidth,
                (bbox[3] - bbox[1]) * 100.0 / imageHeight
        };
    }
}
