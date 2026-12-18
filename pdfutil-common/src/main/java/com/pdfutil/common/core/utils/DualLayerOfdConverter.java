package com.pdfutil.common.core.utils;

import org.ofdrw.converter.export.ImageExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 双层 OFD 转换工具 - OFDRW 方案
 *
 * @author Alika
 * @date 2026-06-09
 */
public class DualLayerOfdConverter {
    private static final Logger log = LoggerFactory.getLogger(DualLayerOfdConverter.class);

    static {
        try {
            javax.imageio.ImageIO.scanForPlugins();
        } catch (Throwable e) {
            log.warn("Failed to scan ImageIO plugins in DualLayerOfdConverter: {}", e.getMessage());
        }
    }

    private static final int OFD_EXTRACT_DPI = 200; // 使用 200 DPI 平衡质量与性能
    private static final int PDF_EXTRACT_DPI = 200; // PDF 转 OFD 时也使用 200 DPI

    /**
     * 单次 OFD 转换（含合并）页数上限。当前实现把全部页面图片路径与 OCR 结果
     * 驻留内存、逐页合成，超大文档有 OOM 风险；超限明确报错并提示拆分，
     * 不静默截断。可通过 -Dpdfutil.ofd.maxPages 调整（1..10000）。
     */
    static int maxPages() {
        int v = Integer.getInteger("pdfutil.ofd.maxPages", 2000);
        return Math.max(1, Math.min(10000, v));
    }

    /** 单张图片像素上限（宽*高），防异常大图撑爆内存 */
    private static final long MAX_IMAGE_PIXELS = 150_000_000L;

    /**
     * 将 OFD 或图片转换为单层 OFD（无OCR文字层）
     *
     * @param inputPath  输入文件路径
     * @param outputPath 输出单层 OFD 路径
     */
    public static void convertToSingleLayerOfd(String inputPath, String outputPath) throws Exception {
        log.info("开始单层OFD转换: {} -> {}", inputPath, outputPath);

        if (inputPath == null || inputPath.trim().isEmpty()) {
            throw new IllegalArgumentException("输入文件路径不能为空");
        }
        if (outputPath == null || outputPath.trim().isEmpty()) {
            throw new IllegalArgumentException("输出文件路径不能为空");
        }

        File inputFile = new File(inputPath);
        int expectedPages = preflightInput(inputFile);
        Path tempOutput = prepareTempOutput(inputFile, outputPath);

        // 创建唯一的临时目录存放拆分出的图片（使用UUID确保唯一性）
        String uniqueId = java.util.UUID.randomUUID().toString().replace("-", "");
        String tempDir = System.getProperty("java.io.tmpdir") + "/ofd_single_" + uniqueId;
        new File(tempDir).mkdirs();

        try {
            List<String> imagePaths = new ArrayList<>();
            String ext = getFileExtension(inputPath).toLowerCase();
            boolean isOfd = "ofd".equals(ext);
            boolean isPdf = "pdf".equals(ext);

            float sourceDpi = OFD_EXTRACT_DPI; // 默认使用 OFD 拆图 DPI

            if (isPdf) {
                log.info("输入为 PDF，开始拆分为图片, DPI={}", PDF_EXTRACT_DPI);
                sourceDpi = PDF_EXTRACT_DPI;
                // 使用 pdf2image 将 PDF 转换为图片
                convertPdfToImages(inputPath, tempDir, imagePaths, expectedPages);
                log.info("PDF 拆分完成，共得到 {} 页图片", imagePaths.size());
            } else if (isOfd) {
                log.info("输入为 OFD，开始拆分为图片, DPI={}", OFD_EXTRACT_DPI);
                // 拆分页面为图片
                double ppm = OFD_EXTRACT_DPI / 25.4;
                try (ImageExporter exporter = new ImageExporter(inputFile.toPath(), Paths.get(tempDir), "PNG", ppm)) {
                    exporter.export();
                }

                // 按页号顺序收集并与源页数核对，缺页明确报错而非静默截断
                imagePaths.addAll(collectOfdPageImages(new File(tempDir), expectedPages));
                log.info("OFD 拆分完成，共得到 {} 页图片", imagePaths.size());
            } else if (isImageFile(inputPath)) {
                log.info("输入为图片，直接使用进行单层 OFD 转化");
                // 多页 TIFF 逐帧拆出（顺序即帧序），单帧图片原样使用
                imagePaths.addAll(extractImagePages(inputFile, tempDir, expectedPages));

                // 读取图片以获取像素宽高，用于推断 DPI
                int imgW = 0;
                int imgH = 0;
                try {
                    java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new File(inputPath));
                    if (img != null) {
                        imgW = img.getWidth();
                        imgH = img.getHeight();
                    }
                } catch (Exception e) {
                    log.warn("无法读取图片尺寸进行 DPI 推断: {}", inputPath, e);
                }

                // 检测/推断 DPI
                sourceDpi = DualLayerPdfConverter.detectImageDpi(inputPath, imgW, imgH);
                log.info("图片输入，检测/推断出的 DPI 为: {}", sourceDpi);
            } else {
                throw new IllegalArgumentException("不支持的输入文件类型: " + ext + "。仅支持 PDF、OFD 和图片文件");
            }

            if (imagePaths.isEmpty()) {
                throw new RuntimeException("无可用页面图片进行转换");
            }
            if (imagePaths.size() != expectedPages) {
                throw new RuntimeException("页面图片数与源文件页数不一致: 图片 "
                        + imagePaths.size() + " 页，源文件 " + expectedPages + " 页");
            }

            // 调用 OfdTextLayerAdder 合成单层 OFD（无文字层）
            log.info("调用 OfdTextLayerAdder 生成单层OFD, sourceDpi=" + sourceDpi);
            try {
                OfdTextLayerAdder.createSingleLayerOfdFromImages(
                    imagePaths.toArray(new String[0]),
                    tempOutput.toString(),
                    sourceDpi
                );
            } catch (Exception e) {
                log.error("调用 OfdTextLayerAdder 失败", e);
                String errorMessage = e.getMessage();
                if (errorMessage == null || errorMessage.isEmpty()) {
                    errorMessage = e.toString();
                }
                Throwable cause = e.getCause();
                if (cause != null && cause.getMessage() != null && !cause.getMessage().isEmpty()) {
                    errorMessage = cause.getMessage();
                }
                throw new RuntimeException("单层OFD合成过程失败：" + errorMessage, e);
            }

            // 产物校验（结构/页数）通过后才落到正式输出路径，失败删半成品
            validateAndPublish(tempOutput, outputPath, expectedPages);
            log.info("单层 OFD 转换成功: {}", outputPath);

        } catch (Exception e) {
            deleteQuietly(tempOutput);
            throw e;
        } finally {
            // 清理临时目录
            DualLayerPdfConverter.deleteDirectory(new File(tempDir));
        }
    }

    /**
     * 将 OFD 或图片转换为双层 OFD
     *
     * @param inputPath  输入文件路径
     * @param outputPath 输出双层 OFD 路径
     */
    public static void convertToDualLayerOfd(String inputPath, String outputPath) throws Exception {
        log.info("开始双层OFD转换: {} -> {}", inputPath, outputPath);

        if (inputPath == null || inputPath.trim().isEmpty()) {
            throw new IllegalArgumentException("输入文件路径不能为空");
        }
        if (outputPath == null || outputPath.trim().isEmpty()) {
            throw new IllegalArgumentException("输出文件路径不能为空");
        }

        File inputFile = new File(inputPath);
        int expectedPages = preflightInput(inputFile);
        Path tempOutput = prepareTempOutput(inputFile, outputPath);

        // 创建唯一的临时目录存放拆分出的图片（使用UUID确保唯一性）
        String uniqueId = java.util.UUID.randomUUID().toString().replace("-", "");
        String tempDir = System.getProperty("java.io.tmpdir") + "/ofd_convert_" + uniqueId;
        new File(tempDir).mkdirs();

        try {
            List<String> imagePaths = new ArrayList<>();
            String ext = getFileExtension(inputPath).toLowerCase();
            boolean isOfd = "ofd".equals(ext);
            boolean isPdf = "pdf".equals(ext);

            float sourceDpi = OFD_EXTRACT_DPI; // 默认使用 OFD 拆图 DPI
            boolean hasExistingText = false;
            String ocrResultStr = null;

            if (isPdf) {
                log.info("输入为 PDF，开始拆分为图片, DPI={}", PDF_EXTRACT_DPI);
                sourceDpi = PDF_EXTRACT_DPI;
                // 使用 pdf2image 将 PDF 转换为图片
                convertPdfToImages(inputPath, tempDir, imagePaths, expectedPages);
                log.info("PDF 拆分完成，共得到 {} 页图片", imagePaths.size());

                // 检查并提取已有文本层，避免 OCR
                hasExistingText = checkPdfHasTextLayer(inputPath);
                if (hasExistingText) {
                    log.info("检测到 PDF 原本含有可搜索文本层，跳过 OCR 识别，直接提取文本层坐标");
                    try {
                        ocrResultStr = extractPdfTextLayerToJson(inputPath, sourceDpi);
                        log.info("文本层坐标提取成功");
                    } catch (Exception e) {
                        log.error("直接提取 PDF 文本层坐标失败，将降级为 OCR 识别", e);
                        hasExistingText = false;
                    }
                }
            } else if (isOfd) {
                log.info("输入为 OFD，开始拆分为图片, DPI={}", OFD_EXTRACT_DPI);
                // 1. 拆分页面为图片
                double ppm = OFD_EXTRACT_DPI / 25.4;
                try (ImageExporter exporter = new ImageExporter(inputFile.toPath(), Paths.get(tempDir), "PNG", ppm)) {
                    exporter.export();
                }

                // 按页号顺序收集并与源页数核对，缺页明确报错而非静默截断
                imagePaths.addAll(collectOfdPageImages(new File(tempDir), expectedPages));
                log.info("OFD 拆分完成，共得到 {} 页图片", imagePaths.size());
            } else if (isImageFile(inputPath)) {
                log.info("输入为图片，直接使用进行双层 OFD 转化");
                // 多页 TIFF 逐帧拆出（顺序即帧序），单帧图片原样使用
                imagePaths.addAll(extractImagePages(inputFile, tempDir, expectedPages));

                // 读取图片以获取像素宽高，用于推断 DPI
                int imgW = 0;
                int imgH = 0;
                try {
                    java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new File(inputPath));
                    if (img != null) {
                        imgW = img.getWidth();
                        imgH = img.getHeight();
                    }
                } catch (Exception e) {
                    log.warn("无法读取图片尺寸进行 DPI 推断: {}", inputPath, e);
                }

                // 检测/推断 DPI
                sourceDpi = DualLayerPdfConverter.detectImageDpi(inputPath, imgW, imgH);
                log.info("图片输入，检测/推断出的 DPI 为: {}", sourceDpi);
            } else {
                throw new IllegalArgumentException("不支持的输入文件类型: " + ext + "。仅支持 PDF、OFD 和图片文件");
            }

            if (imagePaths.isEmpty()) {
                throw new RuntimeException("无可用页面图片进行转换");
            }
            if (imagePaths.size() != expectedPages) {
                throw new RuntimeException("页面图片数与源文件页数不一致: 图片 "
                        + imagePaths.size() + " 页，源文件 " + expectedPages + " 页");
            }

            // 3. 调用本地 OCR 识别或直接解析已有文本层
            com.fasterxml.jackson.databind.JsonNode ocrResult;
            if (hasExistingText && ocrResultStr != null) {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                ocrResult = mapper.readTree(ocrResultStr);
            } else {
                log.info("调用本地 OCR 并发识别图片，页面总数={}", imagePaths.size());
                LocalOcrClient ocrClient = new LocalOcrClient();
                ocrResult = recognizeImagesWithConcurrency(ocrClient, imagePaths);
            }

            // OCR/文本层页数必须与页面数一致，否则文字层会错页
            com.fasterxml.jackson.databind.JsonNode ocrPages = ocrResult.get("pages");
            if (ocrPages == null || !ocrPages.isArray() || ocrPages.size() != imagePaths.size()) {
                throw new RuntimeException("OCR 结果页数与源文件页数不一致: OCR "
                        + (ocrPages == null ? 0 : ocrPages.size()) + " 页，源文件 "
                        + imagePaths.size() + " 页");
            }

            // 4. 调用 OfdTextLayerAdder 合成双层 OFD
            log.info("调用 OfdTextLayerAdder 写入透明文字层，生成双层OFD, sourceDpi=" + sourceDpi);
            try {
                OfdTextLayerAdder.createDualLayerOfdFromOcr(
                    imagePaths.toArray(new String[0]),
                    ocrResult.toString(),
                    tempOutput.toString(),
                    sourceDpi
                );
            } catch (Exception e) {
                log.error("调用 OfdTextLayerAdder 失败", e);
                // Enhance error message: include exception type and message if cause is null
                String errorMessage = e.getMessage();
                if (errorMessage == null || errorMessage.isEmpty()) {
                    errorMessage = e.toString();
                }
                Throwable cause = e.getCause();
                if (cause != null && cause.getMessage() != null && !cause.getMessage().isEmpty()) {
                    errorMessage = cause.getMessage();
                }
                throw new RuntimeException("双层OFD合成过程失败：" + errorMessage, e);
            }


            validateAndPublish(tempOutput, outputPath, expectedPages);
            log.info("双层 OFD 转换成功: {}", outputPath);

        } catch (Exception e) {
            deleteQuietly(tempOutput);
            throw e;
        } finally {
            // 清理临时目录
            DualLayerPdfConverter.deleteDirectory(new File(tempDir));
        }
    }

    private static String getFileExtension(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "";
        }
        int lastDotIndex = fileName.lastIndexOf(".");
        if (lastDotIndex == -1 || lastDotIndex == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(lastDotIndex + 1);
    }

    private static boolean isImageFile(String path) {
        String ext = getFileExtension(path).toLowerCase();
        return "jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext) || "bmp".equals(ext) || "tif".equals(ext) || "tiff".equals(ext);
    }

    /**
     * 使用 pdf2image 将 PDF 转换为图片
     *
     * @param pdfPath PDF 文件路径
     * @param outputDir 输出目录
     * @param imagePaths 输出图片路径列表（会被填充）
     * @throws Exception 转换失败时抛出异常
     */
    private static void convertPdfToImages(String pdfPath, String outputDir,
                                           List<String> imagePaths, int expectedPages) throws Exception {
        log.info("开始 PDF 转图片: {} -> {} (期望 {} 页)", pdfPath, outputDir, expectedPages);
        File pdfFile = new File(pdfPath);
        if (!pdfFile.exists()) {
            throw new FileNotFoundException("PDF文件不存在: " + pdfPath);
        }
        if (!pdfFile.canRead()) {
            throw new IOException("无法读取PDF文件，请检查文件权限: " + pdfPath);
        }
        File outDir = new File(outputDir);
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IOException("无法创建 PDF 转图片临时目录: " + outputDir);
        }

        String pythonPath = getPythonPath();
        String[] checkCmd = {pythonPath, "-c", "import pdf2image; print('OK')"};
        ProcessBuilder checkPb = new ProcessBuilder(checkCmd);
        checkPb.redirectErrorStream(true);
        try {
            Process checkProcess = checkPb.start();
            int exitCode = waitForProcess(checkProcess, 10, "检查pdf2image安装");
            String output = readStream(checkProcess.getInputStream());
            if (exitCode != 0 || !output.contains("OK")) {
                throw new IOException("pdf2image 未安装。请运行: pip install pdf2image");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("检查 pdf2image 失败: " + e.getMessage(), e);
        }

        // 固定输出前缀 page，产物为 page-01.png / page-001.png 等；
        // 旧实现不打印 paths_only 结果、回退到目录扫描且不排序，页序不可靠。
        List<String> command = new ArrayList<>();
        command.add(pythonPath);
        command.add("-c");
        command.add("import sys, pdf2image\n" +
                    "pdf2image.convert_from_path(sys.argv[1], dpi=int(sys.argv[2]), "
                    + "output_folder=sys.argv[3], output_file='page', fmt='png', paths_only=True)");
        command.add(pdfPath);
        command.add(String.valueOf(PDF_EXTRACT_DPI));
        command.add(outputDir);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = null;
        try {
            process = pb.start();
            // 后台线程读输出，主线程带超时等待，避免进程挂死时读流无限阻塞
            final StringBuilder outputBuf = new StringBuilder();
            final Process running = process;
            Thread reader = new Thread(() -> {
                try {
                    outputBuf.append(readStream(running.getInputStream()));
                } catch (IOException ignored) {
                    // 进程被强制终止时读流异常，忽略
                }
            }, "ofd-pdf2image-reader");
            reader.setDaemon(true);
            reader.start();
            // 超时随页数放大，避免大文档被固定 120 秒误杀
            int timeoutSec = (int) Math.min(3600, 120L + Math.max(0, expectedPages) * 2L);
            int exitCode = waitForProcess(process, timeoutSec, "PDF转图片");
            reader.join(5000);
            String output = outputBuf.toString();
            if (exitCode != 0) {
                log.error("PDF转图片失败，退出码: {}, 输出: {}", exitCode, output);
                throw new RuntimeException("PDF转图片失败（PDF 可能已加密或损坏），退出码: "
                        + exitCode + ", 错误信息: " + output);
            }
            imagePaths.addAll(collectNumberedPageImages(outDir, "page", expectedPages));
            log.info("PDF 转 {} 页图片成功（已按页号排序核对）", imagePaths.size());
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /**
     * 按文件名尾部页号数值排序收集页面图片，并核对页号连续、总数与期望一致。
     * 目录扫描顺序在各文件系统上不保证，绝不能直接当页序用。
     */
    static List<String> collectNumberedPageImages(File dir, String prefix, int expectedPages)
            throws IOException {
        File[] files = dir.listFiles((d, name) ->
                name.startsWith(prefix) && name.toLowerCase().endsWith(".png"));
        java.util.TreeMap<Integer, File> byPage = new java.util.TreeMap<>();
        if (files != null) {
            java.util.regex.Pattern pattern =
                    java.util.regex.Pattern.compile("-(\\d+)\\.png$", java.util.regex.Pattern.CASE_INSENSITIVE);
            for (File f : files) {
                java.util.regex.Matcher m = pattern.matcher(f.getName());
                if (!m.find()) {
                    throw new IOException("PDF 转图片产物命名异常，无法确定页序: " + f.getName());
                }
                int pageNo = Integer.parseInt(m.group(1));
                if (byPage.put(pageNo, f) != null) {
                    throw new IOException("PDF 转图片产物页号重复: 第 " + pageNo + " 页");
                }
            }
        }
        if (byPage.isEmpty()) {
            throw new IOException("PDF转图片失败：未能生成任何图片文件，请检查PDF文件是否损坏");
        }
        if (expectedPages > 0 && byPage.size() != expectedPages) {
            throw new IOException("PDF 转图片页数与源文件不一致: 生成 " + byPage.size()
                    + " 页，源文件 " + expectedPages + " 页");
        }
        List<String> result = new ArrayList<>();
        int expect = byPage.firstKey();
        // pdftoppm 页号从 1 起；若从 0 起同样要求连续
        if (expect != 0 && expect != 1) {
            throw new IOException("PDF 转图片产物起始页号异常: " + expect);
        }
        for (java.util.Map.Entry<Integer, File> e : byPage.entrySet()) {
            if (e.getKey() != expect) {
                throw new IOException("PDF 转图片产物缺页: 缺第 " + expect + " 页");
            }
            if (e.getValue().length() == 0) {
                throw new IOException("PDF 转图片产物为空文件: " + e.getValue().getName());
            }
            result.add(e.getValue().getAbsolutePath());
            expect++;
        }
        return result;
    }

    /** OFD ImageExporter 产物为 0.png、1.png…，按序号收集并核对总数/连续性 */
    static List<String> collectOfdPageImages(File dir, int expectedPages) throws IOException {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < expectedPages; i++) {
            File pageImg = new File(dir, i + ".png");
            if (!pageImg.isFile() || pageImg.length() == 0) {
                throw new IOException("OFD 拆页失败: 缺第 " + (i + 1) + " 页图片"
                        + "（源文件共 " + expectedPages + " 页，OFD 可能已损坏）");
            }
            result.add(pageImg.getAbsolutePath());
        }
        File extra = new File(dir, expectedPages + ".png");
        if (extra.isFile()) {
            throw new IOException("OFD 拆页页数与源文件不一致: 拆出多于 " + expectedPages + " 页");
        }
        return result;
    }

    /**
     * 输入预检：存在/可读/非空、类型、加密、零页、损坏、页数上限。
     * 返回源文件页数（图片为帧数），供产物页数核对。
     */
    static int preflightInput(File inputFile) throws Exception {
        if (!inputFile.exists()) {
            throw new FileNotFoundException("输入文件不存在: " + inputFile.getPath()
                    + " (绝对路径: " + inputFile.getAbsolutePath() + ")");
        }
        if (!inputFile.isFile() || !inputFile.canRead()) {
            throw new IOException("无法读取输入文件，请检查文件权限: " + inputFile.getPath());
        }
        if (inputFile.length() == 0) {
            throw new IOException("输入文件为空（0 字节），无法转换: " + inputFile.getName());
        }
        String ext = getFileExtension(inputFile.getName()).toLowerCase();
        int pages;
        if ("pdf".equals(ext)) {
            pages = preflightPdf(inputFile);
        } else if ("ofd".equals(ext)) {
            try {
                pages = OfdValidator.validate(inputFile.toPath(), 0);
            } catch (IOException e) {
                throw new IOException("OFD 文件损坏或结构不完整，无法转换: "
                        + inputFile.getName() + " - " + e.getMessage(), e);
            }
        } else if (isImageFile(inputFile.getName())) {
            pages = preflightImage(inputFile);
        } else {
            throw new IllegalArgumentException("不支持的输入文件类型: " + ext
                    + "。仅支持 PDF、OFD 和图片文件（Office 文档请先经 LibreOffice 转 PDF）");
        }
        if (pages <= 0) {
            throw new IOException("输入文件没有可转换的页面（零页）: " + inputFile.getName());
        }
        if (pages > maxPages()) {
            throw new IOException("输入文件页数 " + pages + " 超过单次 OFD 转换上限 "
                    + maxPages() + " 页，请拆分后分批转换"
                    + "（上限可用 -Dpdfutil.ofd.maxPages 调整）: " + inputFile.getName());
        }
        return pages;
    }

    private static int preflightPdf(File pdfFile) throws IOException {
        try (org.apache.pdfbox.pdmodel.PDDocument doc =
                     org.apache.pdfbox.pdmodel.PDDocument.load(pdfFile)) {
            if (doc.isEncrypted()) {
                throw new IOException("PDF 已加密，无法转换 OFD，请先解密后再转换: "
                        + pdfFile.getName());
            }
            return doc.getNumberOfPages();
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            throw new IOException("PDF 已加密（需要打开密码），无法转换 OFD，请先解密后再转换: "
                    + pdfFile.getName(), e);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("已加密")) {
                throw e;
            }
            throw new IOException("PDF 文件损坏或格式不正确，无法转换: "
                    + pdfFile.getName() + " - " + e.getMessage(), e);
        }
    }

    private static int preflightImage(File imageFile) throws IOException {
        try (javax.imageio.stream.ImageInputStream iis =
                     javax.imageio.ImageIO.createImageInputStream(imageFile)) {
            if (iis == null) {
                throw new IOException("图片文件损坏或格式不受支持: " + imageFile.getName());
            }
            java.util.Iterator<javax.imageio.ImageReader> readers =
                    javax.imageio.ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IOException("图片文件损坏或格式不受支持: " + imageFile.getName());
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false, true);
                int frames = Math.max(1, reader.getNumImages(true));
                for (int i = 0; i < frames; i++) {
                    long w = reader.getWidth(i);
                    long h = reader.getHeight(i);
                    if (w <= 0 || h <= 0) {
                        throw new IOException("图片尺寸异常（第 " + (i + 1) + " 页）: "
                                + imageFile.getName());
                    }
                    if (w * h > MAX_IMAGE_PIXELS) {
                        throw new IOException("图片像素过大（" + w + "x" + h
                                + "，超过上限），请缩小后重试: " + imageFile.getName());
                    }
                }
                return frames;
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("图片文件损坏或格式不受支持: " + imageFile.getName()
                    + " - " + e.getMessage(), e);
        }
    }

    /**
     * 单帧图片原样返回；多页 TIFF 逐帧拆为 PNG（帧序即页序），
     * 避免旧实现只取第一页、其余页静默丢失。
     */
    static List<String> extractImagePages(File imageFile, String tempDir, int expectedPages)
            throws IOException {
        List<String> result = new ArrayList<>();
        if (expectedPages <= 1) {
            result.add(imageFile.getAbsolutePath());
            return result;
        }
        try (javax.imageio.stream.ImageInputStream iis =
                     javax.imageio.ImageIO.createImageInputStream(imageFile)) {
            java.util.Iterator<javax.imageio.ImageReader> readers =
                    javax.imageio.ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IOException("图片文件损坏或格式不受支持: " + imageFile.getName());
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false, true);
                for (int i = 0; i < expectedPages; i++) {
                    java.awt.image.BufferedImage frame = reader.read(i);
                    if (frame == null) {
                        throw new IOException("多页图片第 " + (i + 1) + " 页读取失败: "
                                + imageFile.getName());
                    }
                    File out = new File(tempDir, "image_page_" + i + ".png");
                    try {
                        if (!javax.imageio.ImageIO.write(frame, "png", out)) {
                            throw new IOException("多页图片第 " + (i + 1) + " 页写出失败");
                        }
                    } finally {
                        frame.flush();
                    }
                    result.add(out.getAbsolutePath());
                }
            } finally {
                reader.dispose();
            }
        }
        return result;
    }

    /**
     * 准备同目录临时输出路径：先验证输出目录可写（真实探针文件），
     * 转换先写临时文件，校验通过再原子替换正式输出；
     * 失败只删半成品，不动已有的正式输出，也不会覆盖源文件。
     */
    static Path prepareTempOutput(File inputFile, String outputPath) throws IOException {
        Path output = Paths.get(outputPath).toAbsolutePath().normalize();
        if (Files.isDirectory(output)) {
            throw new IOException("输出路径是目录，不是文件: " + outputPath);
        }
        if (inputFile != null
                && output.equals(inputFile.getAbsoluteFile().toPath().normalize())) {
            throw new IOException("输出路径与输入文件相同，已拒绝以免覆盖源文件: " + outputPath);
        }
        Path parent = output.getParent();
        if (parent == null) {
            throw new IOException("输出路径不合法: " + outputPath);
        }
        try {
            Files.createDirectories(parent);
        } catch (IOException e) {
            throw new IOException("输出目录创建失败（请检查路径与权限）: " + parent
                    + " - " + e.getMessage(), e);
        }
        if (!Files.isDirectory(parent)) {
            throw new IOException("输出目录不是目录: " + parent);
        }
        Path probe = null;
        try {
            probe = Files.createTempFile(parent, ".ofd-write-probe-", ".tmp");
        } catch (IOException e) {
            throw new IOException("输出目录不可写，请检查权限或更换输出目录: " + parent
                    + " - " + e.getMessage(), e);
        } finally {
            deleteQuietly(probe);
        }
        String name = output.getFileName().toString();
        return parent.resolve("." + name + ".tmp-"
                + java.util.UUID.randomUUID().toString().replace("-", "") + ".ofd");
    }

    /** 校验临时产物并原子落到正式输出；校验/落盘失败删半成品并抛错 */
    static void validateAndPublish(Path tempOutput, String outputPath, int expectedPages)
            throws IOException {
        try {
            OfdValidator.validate(tempOutput, expectedPages);
        } catch (IOException e) {
            deleteQuietly(tempOutput);
            throw new IOException("OFD 产物校验失败，已删除损坏产物: " + e.getMessage(), e);
        }
        Path output = Paths.get(outputPath).toAbsolutePath().normalize();
        try {
            try {
                Files.move(tempOutput, output,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tempOutput, output, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            deleteQuietly(tempOutput);
            throw new IOException("OFD 产物写入输出路径失败（请检查输出目录权限/磁盘空间）: "
                    + outputPath + " - " + e.getMessage(), e);
        }
    }

    static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("删除临时/半成品文件失败: {}", path, e);
        }
    }

    /**
     * 获取 Python 路径
     */
    private static String getPythonPath() throws IOException {
        // 1. 检查系统属性
        String pythonPath = System.getProperty("python.path");
        if (pythonPath != null && !pythonPath.isEmpty()) {
            return pythonPath;
        }

        // 2. 检查环境变量
        pythonPath = System.getenv("PYTHON_PATH");
        if (pythonPath != null && !pythonPath.isEmpty()) {
            return pythonPath;
        }

        // 3. 尝试常见的 Python 命令
        String[] pythonCommands = {"python", "python3"};
        for (String cmd : pythonCommands) {
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd, "--version");
                pb.redirectErrorStream(true);
                Process process = pb.start();
                int exitCode = waitForProcess(process, 5, "检查Python版本");
                if (exitCode == 0) {
                    log.info("找到 Python: {}", cmd);
                    return cmd;
                }
            } catch (Exception e) {
                // 继续尝试下一个
            }
        }

        throw new IOException("未找到 Python。请设置 PYTHON_PATH 环境变量或 python.path 系统属性");
    }

    /**
     * 读取进程输出流
     */
    private static String readStream(java.io.InputStream stream) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
        StringBuilder output = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) {
            output.append(line).append("\n");
        }
        return output.toString();
    }



    /**
     * 并发OCR识别多张图片，利用 max-concurrent 配置
     *
     * @param ocrClient OCR客户端
     * @param imagePaths 所有图片路径
     * @return 合并的OCR结果
     * @throws Exception 识别失败时抛出异常
     */
    private static com.fasterxml.jackson.databind.JsonNode recognizeImagesWithConcurrency(
            LocalOcrClient ocrClient, List<String> imagePaths) throws Exception {

        int totalImages = imagePaths.size();
        int maxConcurrent = Integer.getInteger("pdfutil.pdf.localOcrMaxConcurrent", 4);

        log.info("启用并发OCR识别: 总页数={}, 最大并发数={}", totalImages, maxConcurrent);

        // 如果图片数量少，直接批量处理
        if (totalImages <= maxConcurrent) {
            log.info("图片数量较少({})，直接批量处理", totalImages);
            return ocrClient.recognizeImages(imagePaths);
        }

        // 分批处理：每批大小 ≈ maxConcurrent，但不超过10张/批（避免单批时间过长）
        int batchSize = Math.min(maxConcurrent, Math.max(1, totalImages / 4));
        int batchCount = (totalImages + batchSize - 1) / batchSize;

        log.info("分批策略: 每批{}张图片，共{}批", batchSize, batchCount);

        // 创建专用线程池以控制并发数并避免干扰 ForkJoinPool.commonPool()
        int poolSize = Math.max(1, Math.min(maxConcurrent, batchCount));
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(
                poolSize,
                new java.util.concurrent.ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread thread = new Thread(r);
                        thread.setName("ofd-ocr-pool-" + count.getAndIncrement());
                        thread.setDaemon(true);
                        return thread;
                    }
                }
        );

        try {
            // 使用并发工具分批处理
            @SuppressWarnings("unchecked")
            java.util.concurrent.CompletableFuture<com.fasterxml.jackson.databind.JsonNode>[] futures =
                new java.util.concurrent.CompletableFuture[batchCount];

            for (int i = 0; i < batchCount; i++) {
                int startIdx = i * batchSize;
                int endIdx = Math.min(startIdx + batchSize, totalImages);
                List<String> batchImages = imagePaths.subList(startIdx, endIdx);
                int batchNum = i + 1;

                log.info("准备第{}/{}批: 图片{}-{}", batchNum, batchCount, startIdx + 1, endIdx);

                futures[i] = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        long startTime = System.currentTimeMillis();
                        log.info("开始处理第{}批: {}张图片", batchNum, batchImages.size());
                        com.fasterxml.jackson.databind.JsonNode batchResult = ocrClient.recognizeImages(batchImages);
                        long duration = System.currentTimeMillis() - startTime;
                        log.info("第{}批处理完成: 耗时{}ms", batchNum, duration);
                        return batchResult;
                    } catch (Exception e) {
                        log.error("第{}批处理失败: {}", batchNum, e.getMessage(), e);
                        throw new RuntimeException("第" + batchNum + "批OCR识别失败: " + e.getMessage(), e);
                    }
                }, executor);
            }

            // 等待所有批次完成并合并结果
            log.info("等待所有{}批OCR结果...", batchCount);

            // 收集所有批次的异常信息
            java.util.List<Exception> batchExceptions = new java.util.ArrayList<>();
            com.fasterxml.jackson.databind.JsonNode[] batchResults = new com.fasterxml.jackson.databind.JsonNode[batchCount];

            for (int idx = 0; idx < batchCount; idx++) {
                try {
                    batchResults[idx] = futures[idx].get();
                } catch (Exception e) {
                    String errorMsg = "获取第" + (idx + 1) + "批结果失败: " + e.getMessage();
                    log.error(errorMsg, e);
                    batchExceptions.add(new RuntimeException(errorMsg, e));
                }
            }

            // 如果有任何批次失败，抛出异常
            if (!batchExceptions.isEmpty()) {
                throw new RuntimeException(
                    "OCR识别失败: " + batchExceptions.size() + "个批次处理失败, " +
                    "失败批次: " + batchExceptions.stream()
                        .map(e -> e.getMessage().substring(0, Math.min(50, e.getMessage().length())))
                        .collect(java.util.stream.Collectors.joining("; ")),
                    batchExceptions.get(0)
                );
            }

            com.fasterxml.jackson.databind.JsonNode[] results = batchResults;

            // 合并所有批次的OCR结果
            return mergeOcrResults(results, totalImages);
        } finally {
            executor.shutdown();
        }
    }

    /**
     * 合并多个批次的OCR结果
     *
     * @param results 各批次的OCR结果
     * @param totalImages 总图片数
     * @return 合并后的OCR结果
     */
    private static com.fasterxml.jackson.databind.JsonNode mergeOcrResults(
            com.fasterxml.jackson.databind.JsonNode[] results, int totalImages) {

        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ArrayNode mergedPages = mapper.createArrayNode();
        int totalRecognized = 0;

        for (com.fasterxml.jackson.databind.JsonNode batchResult : results) {
            if (batchResult != null && batchResult.has("pages")) {
                com.fasterxml.jackson.databind.JsonNode batchPages = batchResult.get("pages");
                if (batchPages.isArray()) {
                    for (com.fasterxml.jackson.databind.JsonNode page : batchPages) {
                        mergedPages.add(page);
                    }
                    totalRecognized += batchPages.size();
                }
            }
        }

        // 构建合并后的结果
        com.fasterxml.jackson.databind.node.ObjectNode mergedResult = mapper.createObjectNode();
        mergedResult.set("pages", mergedPages);
        mergedResult.put("page_count", totalRecognized);

        log.info("合并OCR结果完成: 总页数={}, 识别页数={}", totalImages, totalRecognized);

        if (totalRecognized != totalImages) {
            throw new RuntimeException("OCR 识别页数与输入页数不一致: OCR " + totalRecognized
                    + " 页，输入 " + totalImages + " 页");
        }

        return mergedResult;
    }

    /**
     * 检查 PDF 是否包含可搜索文本层
     *
     * @param pdfPath PDF 文件路径
     * @return true 表示包含可搜索文本
     */
    public static boolean checkPdfHasTextLayer(String pdfPath) {
        try {
            org.apache.pdfbox.pdmodel.PDDocument document = org.apache.pdfbox.pdmodel.PDDocument.load(new File(pdfPath));
            try {
                int pageCount = document.getNumberOfPages();
                if (pageCount == 0) {
                    return false;
                }
                org.apache.pdfbox.text.PDFTextStripper textStripper = new org.apache.pdfbox.text.PDFTextStripper();
                int pagesToCheck = Math.min(3, pageCount); // 检查前 3 页
                int totalTextLength = 0;
                for (int i = 1; i <= pagesToCheck; i++) {
                    textStripper.setStartPage(i);
                    textStripper.setEndPage(i);
                    String text = textStripper.getText(document);
                    totalTextLength += text != null ? text.trim().length() : 0;
                }
                log.info("PDF 文本层检查: 页数={}, 前 {} 页文本长度={}", pageCount, pagesToCheck, totalTextLength);
                return totalTextLength > 10; // 文本长度大于 10 则认为有文本层
            } finally {
                document.close();
            }
        } catch (Exception e) {
            log.warn("检查 PDF 文本层失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 直接从 PDF 提取文本层坐标并生成 OCR 格式的 JSON
     *
     * @param pdfPath PDF 文件路径
     * @param dpi     DPI 分辨率，用于计算像素坐标
     * @return 标准格式的 JSON 字符串
     */
    public static String extractPdfTextLayerToJson(String pdfPath, float dpi) throws Exception {
        try (org.apache.pdfbox.pdmodel.PDDocument document = org.apache.pdfbox.pdmodel.PDDocument.load(new File(pdfPath))) {
            PdfTextStripperWithCoordinates stripper = new PdfTextStripperWithCoordinates(dpi);
            List<List<java.util.Map<String, Object>>> pagesData = stripper.getPagesData(document);

            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode root = mapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode pagesArray = mapper.createArrayNode();

            for (List<java.util.Map<String, Object>> page : pagesData) {
                com.fasterxml.jackson.databind.node.ArrayNode pageArray = mapper.createArrayNode();
                for (java.util.Map<String, Object> item : page) {
                    com.fasterxml.jackson.databind.node.ObjectNode itemNode = mapper.createObjectNode();
                    itemNode.put("text", (String) item.get("text"));
                    itemNode.put("confidence", (Double) item.get("confidence"));

                    com.fasterxml.jackson.databind.node.ArrayNode regionArray = mapper.createArrayNode();
                    @SuppressWarnings("unchecked")
                    List<List<Integer>> region = (List<List<Integer>>) item.get("text_region");
                    for (List<Integer> pt : region) {
                        com.fasterxml.jackson.databind.node.ArrayNode ptArray = mapper.createArrayNode();
                        ptArray.add(pt.get(0));
                        ptArray.add(pt.get(1));
                        regionArray.add(ptArray);
                    }
                    itemNode.set("text_region", regionArray);
                    pageArray.add(itemNode);
                }
                pagesArray.add(pageArray);
            }

            root.set("pages", pagesArray);
            root.put("page_count", pagesData.size());

            return mapper.writeValueAsString(root);
        }
    }

    /**
     * 自定义 PDF 文本提取器，用于捕获文本内容及其相对于指定 DPI 渲染图的像素坐标
     */
    private static class PdfTextStripperWithCoordinates extends org.apache.pdfbox.text.PDFTextStripper {
        private final List<List<java.util.Map<String, Object>>> pagesData = new java.util.ArrayList<>();
        private List<java.util.Map<String, Object>> currentPageData = null;
        private final float dpi;

        public PdfTextStripperWithCoordinates(float dpi) throws java.io.IOException {
            super();
            this.dpi = dpi;
            setSortByPosition(true); // 保证位置从上到下、从左到右排序
        }

        public List<List<java.util.Map<String, Object>>> getPagesData(org.apache.pdfbox.pdmodel.PDDocument document) throws java.io.IOException {
            pagesData.clear();
            writeText(document, new java.io.StringWriter());
            return pagesData;
        }

        @Override
        protected void startPage(org.apache.pdfbox.pdmodel.PDPage page) throws java.io.IOException {
            currentPageData = new java.util.ArrayList<>();
            pagesData.add(currentPageData);
            super.startPage(page);
        }

        @Override
        protected void writeString(String string, List<org.apache.pdfbox.text.TextPosition> textPositions) throws java.io.IOException {
            if (textPositions == null || textPositions.isEmpty() || string.trim().isEmpty()) {
                return;
            }

            float scale = dpi / 72.0f;
            float minX = Float.MAX_VALUE;
            float minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;

            StringBuilder sb = new StringBuilder();
            for (org.apache.pdfbox.text.TextPosition tp : textPositions) {
                sb.append(tp.getUnicode());

                float x1 = tp.getXDirAdj() * scale;
                // tp.getYDirAdj() 是基线，往上（在Y轴向下增长的空间里是减）是 top
                float y1 = (tp.getYDirAdj() - tp.getHeightDir()) * scale;
                float x2 = (tp.getXDirAdj() + tp.getWidthDirAdj()) * scale;
                float y2 = tp.getYDirAdj() * scale;

                minX = Math.min(minX, x1);
                minY = Math.min(minY, y1);
                maxX = Math.max(maxX, x2);
                maxY = Math.max(maxY, y2);
            }

            String txt = sb.toString().trim();
            if (txt.isEmpty()) {
                return;
            }

            // 限制坐标不为负数
            int ix1 = Math.max(0, Math.round(minX));
            int iy1 = Math.max(0, Math.round(minY));
            int ix2 = Math.max(0, Math.round(maxX));
            int iy2 = Math.max(0, Math.round(maxY));

            // 构建 OCR 格式区域坐标 [[x1, y1], [x2, y1], [x2, y2], [x1, y2]]
            List<List<Integer>> textRegion = new java.util.ArrayList<>();
            textRegion.add(java.util.Arrays.asList(ix1, iy1));
            textRegion.add(java.util.Arrays.asList(ix2, iy1));
            textRegion.add(java.util.Arrays.asList(ix2, iy2));
            textRegion.add(java.util.Arrays.asList(ix1, iy2));

            java.util.Map<String, Object> item = new java.util.HashMap<>();
            item.put("text", txt);
            item.put("text_region", textRegion);
            item.put("confidence", 1.0);

            if (currentPageData != null) {
                currentPageData.add(item);
            }
        }
    }

    /**
     * 将多个文件合并为一个双层OFD
     *
     * @param inputPaths  输入文件路径数组（支持图片、PDF、OFD）
     * @param outputPath 输出合并的双层 OFD 路径
     */
    public static void convertToMergedOfd(String[] inputPaths, String outputPath) throws Exception {
        if (inputPaths == null || inputPaths.length == 0) {
            throw new IllegalArgumentException("输入文件路径不能为空");
        }
        if (outputPath == null || outputPath.trim().isEmpty()) {
            throw new IllegalArgumentException("输出文件路径不能为空");
        }
        log.info("开始合并OFD转换: 输入文件数={} -> {}", inputPaths.length, outputPath);

        // 先预检全部输入（加密/损坏/零页/不支持明确报错，不再静默跳过导致合并缺页），
        // 并核对累计页数上限；输入顺序即合并页序，全程保持。
        int[] filePages = new int[inputPaths.length];
        int expectedTotalPages = 0;
        for (int i = 0; i < inputPaths.length; i++) {
            if (inputPaths[i] == null || inputPaths[i].trim().isEmpty()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 个输入文件路径为空");
            }
            filePages[i] = preflightInput(new File(inputPaths[i]));
            expectedTotalPages += filePages[i];
            if (expectedTotalPages > maxPages()) {
                throw new IOException("合并总页数超过单次 OFD 转换上限 " + maxPages()
                        + " 页，请拆分后分批合并（上限可用 -Dpdfutil.ofd.maxPages 调整）");
            }
        }
        Path tempOutput = prepareTempOutput(null, outputPath);
        for (String inputPath : inputPaths) {
            if (Paths.get(outputPath).toAbsolutePath().normalize()
                    .equals(new File(inputPath).getAbsoluteFile().toPath().normalize())) {
                deleteQuietly(tempOutput);
                throw new IOException("输出路径与输入文件相同，已拒绝以免覆盖源文件: " + outputPath);
            }
        }

        // 创建唯一的临时目录存放拆分出的图片（使用UUID确保唯一性）
        String uniqueId = java.util.UUID.randomUUID().toString().replace("-", "");
        String tempDir = System.getProperty("java.io.tmpdir") + "/ofd_merge_" + uniqueId;
        new File(tempDir).mkdirs();

        try {
            List<String> allImagePaths = new ArrayList<>();
            List<Float> allDpis = new ArrayList<>();
            List<Boolean> hasExistingTextList = new ArrayList<>();
            List<com.fasterxml.jackson.databind.JsonNode> pageTextLayers = new ArrayList<>();

            // 第一步：将所有输入文件转换为图片
            int fileIndex = 0;
            for (String inputPath : inputPaths) {
                File inputFile = new File(inputPath);
                int thisFilePages = filePages[fileIndex];

                String ext = getFileExtension(inputPath).toLowerCase();
                boolean isOfd = "ofd".equals(ext);
                boolean isPdf = "pdf".equals(ext);
                boolean isImage = isImageFile(inputPath);

                float sourceDpi = OFD_EXTRACT_DPI;
                boolean hasExistingText = false;
                String ocrResultStr = null;

                        if (isPdf) {
                    log.info("处理文件 {}/{}: PDF -> 图片, DPI={}", fileIndex + 1, inputPaths.length, PDF_EXTRACT_DPI);
                    sourceDpi = PDF_EXTRACT_DPI;

                    // 检查并提取已有文本层，避免 OCR
                    hasExistingText = checkPdfHasTextLayer(inputPath);
                    com.fasterxml.jackson.databind.JsonNode pdfJsonRoot = null;
                    if (hasExistingText) {
                        log.info("检测到 PDF 原本含有可搜索文本层，跳过 OCR 识别，直接提取文本层坐标");
                        try {
                            ocrResultStr = extractPdfTextLayerToJson(inputPath, sourceDpi);
                            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                            pdfJsonRoot = mapper.readTree(ocrResultStr);
                            if (pdfJsonRoot.get("pages") == null
                                    || pdfJsonRoot.get("pages").size() != thisFilePages) {
                                log.warn("PDF 文本层页数与源页数不一致，降级为 OCR 识别");
                                hasExistingText = false;
                                pdfJsonRoot = null;
                            } else {
                                log.info("文本层坐标提取成功");
                            }
                        } catch (Exception e) {
                            log.error("直接提取 PDF 文本层坐标失败，将降级为 OCR 识别", e);
                            hasExistingText = false;
                        }
                    }

                    // 将 PDF 转换为图片
                    List<String> pdfImages = new ArrayList<>();
                    convertPdfToImages(inputPath, tempDir + "/pdf_" + fileIndex, pdfImages, thisFilePages);

                    // 重命名为唯一名称以避免 OFDRW Canvas drawImage 资源命名冲突 (FileAlreadyExistsException)
                    List<String> uniquePdfImages = new ArrayList<>();
                    for (String imgPath : pdfImages) {
                        File srcFile = new File(imgPath);
                        File destFile = new File(tempDir, "merge_page_" + (allImagePaths.size() + uniquePdfImages.size()) + ".png");
                        if (srcFile.renameTo(destFile)) {
                            uniquePdfImages.add(destFile.getAbsolutePath());
                        } else {
                            uniquePdfImages.add(imgPath);
                        }
                    }
                    allImagePaths.addAll(uniquePdfImages);

                    // 为每一页记录 DPI 和文本层信息
                    for (int i = 0; i < pdfImages.size(); i++) {
                        allDpis.add(sourceDpi);
                        hasExistingTextList.add(hasExistingText);
                        if (hasExistingText && pdfJsonRoot != null && pdfJsonRoot.get("pages") != null) {
                            pageTextLayers.add(pdfJsonRoot.get("pages").get(i));
                        } else {
                            pageTextLayers.add(null);
                        }
                    }

                    log.info("PDF 拆分完成，共得到 {} 页图片", pdfImages.size());
                } else if (isOfd) {
                    log.info("处理文件 {}/{}: OFD -> 图片, DPI={}", fileIndex + 1, inputPaths.length, OFD_EXTRACT_DPI);

                    // 拆分 OFD 页面为图片
                    double ppm = OFD_EXTRACT_DPI / 25.4;
                    String ofdTempDir = tempDir + "/ofd_" + fileIndex;
                    new File(ofdTempDir).mkdirs();

                    try (ImageExporter exporter = new ImageExporter(inputFile.toPath(), Paths.get(ofdTempDir), "PNG", ppm)) {
                        exporter.export();
                    }

                    // 按页号收集核对后重命名为全局唯一名称，避免 OFDRW 资源冲突
                    List<String> ofdImages = collectOfdPageImages(new File(ofdTempDir), thisFilePages);
                    for (String imgPath : ofdImages) {
                        File pageImg = new File(imgPath);
                        File destFile = new File(tempDir, "merge_page_" + allImagePaths.size() + ".png");
                        if (pageImg.renameTo(destFile)) {
                            allImagePaths.add(destFile.getAbsolutePath());
                        } else {
                            allImagePaths.add(pageImg.getAbsolutePath());
                        }
                        allDpis.add((float) OFD_EXTRACT_DPI);
                        hasExistingTextList.add(false);
                        pageTextLayers.add(null);
                    }
                    log.info("OFD 拆分完成，共得到 {} 页图片", ofdImages.size());
                } else if (isImage) {
                    log.info("处理文件 {}/{}: 图片直接使用", fileIndex + 1, inputPaths.length);
                    
                    // 多页 TIFF 逐帧拆出；复制并重命名到临时目录，避免资源名称冲突
                    String imgTempDir = tempDir + "/img_" + fileIndex;
                    new File(imgTempDir).mkdirs();
                    List<String> framePaths = extractImagePages(inputFile, imgTempDir, thisFilePages);
                    for (String framePath : framePaths) {
                        String imgExt = getFileExtension(framePath);
                        if (imgExt.isEmpty()) {
                            imgExt = "png";
                        }
                        File destFile = new File(tempDir, "merge_page_" + allImagePaths.size() + "." + imgExt);
                        Files.copy(Paths.get(framePath), destFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING);
                        allImagePaths.add(destFile.getAbsolutePath());
                    }

                    // 读取图片以获取像素宽高，用于推断 DPI
                    int imgW = 0;
                    int imgH = 0;
                    try {
                        java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(inputFile);
                        if (img != null) {
                            imgW = img.getWidth();
                            imgH = img.getHeight();
                        }
                    } catch (Exception e) {
                        log.warn("无法读取图片尺寸进行 DPI 推断: {}", inputPath, e);
                    }

                    // 检测/推断 DPI
                    sourceDpi = DualLayerPdfConverter.detectImageDpi(inputPath, imgW, imgH);
                    log.info("图片输入，检测/推断出的 DPI 为: {}", sourceDpi);

                    for (int i = 0; i < thisFilePages; i++) {
                        allDpis.add(sourceDpi);
                        hasExistingTextList.add(false);
                        pageTextLayers.add(null);
                    }
                } else {
                    throw new IllegalArgumentException("不支持的输入文件类型: " + ext
                            + "。仅支持 PDF、OFD 和图片文件");
                }

                fileIndex++;
            }

            if (allImagePaths.isEmpty()) {
                throw new RuntimeException("无可用页面图片进行合并转换");
            }
            if (allImagePaths.size() != expectedTotalPages
                    || allDpis.size() != expectedTotalPages
                    || hasExistingTextList.size() != expectedTotalPages) {
                throw new RuntimeException("合并页面数与源文件总页数不一致: 页面 "
                        + allImagePaths.size() + "，源文件共 " + expectedTotalPages + " 页");
            }

            log.info("所有输入文件处理完成，共得到 {} 页图片", allImagePaths.size());

            int totalImages = allImagePaths.size();

            // 第二步：OCR 识别没有文本层的页面，已包含文本层的直接合并
            List<String> imagesToOcr = new ArrayList<>();
            List<Integer> ocrImageIndices = new ArrayList<>();
            for (int i = 0; i < totalImages; i++) {
                if (!hasExistingTextList.get(i)) {
                    imagesToOcr.add(allImagePaths.get(i));
                    ocrImageIndices.add(i);
                }
            }

            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.node.ArrayNode allPages = mapper.createArrayNode();

            // 初始化 allPages 数组大小，填充为 NullNode
            for (int i = 0; i < totalImages; i++) {
                allPages.add(com.fasterxml.jackson.databind.node.NullNode.getInstance());
            }

            // 填充已有文本层的页面
            for (int i = 0; i < totalImages; i++) {
                if (hasExistingTextList.get(i)) {
                    allPages.set(i, pageTextLayers.get(i));
                }
            }

            int ocrCount = imagesToOcr.size();
            if (ocrCount > 0) {
                LocalOcrClient ocrClient = new LocalOcrClient();
                int maxConcurrent = Integer.getInteger("pdfutil.pdf.localOcrMaxConcurrent", 4);
                int batchSize = Math.min(maxConcurrent, Math.max(1, ocrCount / 4));
                int batchCount = (ocrCount + batchSize - 1) / batchSize;

                log.info("启用并发OCR识别 (仅对未含文本层页面): 需要OCR页数={}, 最大并发数={}, 分{}批处理", ocrCount, maxConcurrent, batchCount);

                int ocrResultIdx = 0;
                for (int batchIdx = 0; batchIdx < batchCount; batchIdx++) {
                    int startIdx = batchIdx * batchSize;
                    int endIdx = Math.min(startIdx + batchSize, ocrCount);
                    List<String> batchImages = imagesToOcr.subList(startIdx, endIdx);

                    log.info("处理第{}/{}批: 图片{}-{}", batchIdx + 1, batchCount, startIdx + 1, endIdx);

                    try {
                        com.fasterxml.jackson.databind.JsonNode batchResult = ocrClient.recognizeImages(batchImages);
                        com.fasterxml.jackson.databind.JsonNode batchPages = batchResult.get("pages");
                        if (batchPages == null || !batchPages.isArray()
                                || batchPages.size() != batchImages.size()) {
                            throw new RuntimeException("OCR 结果页数与本批页面数不一致: OCR "
                                    + (batchPages == null ? 0 : batchPages.size())
                                    + " 页，本批 " + batchImages.size() + " 页");
                        }
                        for (com.fasterxml.jackson.databind.JsonNode page : batchPages) {
                            int originalIdx = ocrImageIndices.get(ocrResultIdx++);
                            allPages.set(originalIdx, page);
                        }
                    } catch (Exception e) {
                        log.error("第{}批OCR识别失败: {}", batchIdx + 1, e.getMessage(), e);
                        throw new RuntimeException("第" + (batchIdx + 1) + "批OCR识别失败: " + e.getMessage(), e);
                    }
                }
            }

            for (int i = 0; i < totalImages; i++) {
                if (allPages.get(i) == null || allPages.get(i).isNull()) {
                    throw new RuntimeException("第 " + (i + 1) + " 页缺少文字层数据，合并中止");
                }
            }

            // 构建合并后的 OCR 结果
            com.fasterxml.jackson.databind.node.ObjectNode mergedResult = mapper.createObjectNode();
            mergedResult.set("pages", allPages);
            mergedResult.put("page_count", allPages.size());

            // 第三步：调用 OfdTextLayerAdder 合成双层 OFD（使用每页独立 DPI）
            log.info("调用 OfdTextLayerAdder 写入透明文字层，生成双层OFD，使用每页独立DPI");

            // 将 List<Float> 转换为 float[] 数组
            float[] dpisArray = new float[allDpis.size()];
            for (int i = 0; i < allDpis.size(); i++) {
                dpisArray[i] = allDpis.get(i);
            }

            try {
                OfdTextLayerAdder.createDualLayerOfdFromOcr(
                    allImagePaths.toArray(new String[0]),
                    mergedResult.toString(),
                    tempOutput.toString(),
                    dpisArray
                );
            } catch (Exception e) {
                log.error("调用 OfdTextLayerAdder 失败", e);
                String errorMessage = e.getMessage();
                if (errorMessage == null || errorMessage.isEmpty()) {
                    errorMessage = e.toString();
                }
                Throwable cause = e.getCause();
                if (cause != null && cause.getMessage() != null && !cause.getMessage().isEmpty()) {
                    errorMessage = cause.getMessage();
                }
                throw new RuntimeException("合并OFD合成过程失败：" + errorMessage, e);
            }

            validateAndPublish(tempOutput, outputPath, expectedTotalPages);
            log.info("合并 OFD 转换成功: {} (共{}页)", outputPath, allImagePaths.size());

        } catch (Exception e) {
            deleteQuietly(tempOutput);
            throw e;
        } finally {
            // 清理临时目录
            DualLayerPdfConverter.deleteDirectory(new File(tempDir));
        }
    }

    /**
     * 等待进程结束（带超时保护）
     *
     * @param process 进程对象
     * @param timeoutSeconds 超时时间（秒）
     * @param operation 操作描述（用于日志）
     * @return 进程退出码
     * @throws IOException 超时或进程异常时抛出
     */
    private static int waitForProcess(Process process, int timeoutSeconds, String operation) throws IOException, InterruptedException {
        if (process == null) {
            throw new IllegalArgumentException("进程对象不能为空");
        }

        boolean finished = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) {
            // 超时，强制终止进程
            log.warn("进程超时（{}秒），强制终止: {}", timeoutSeconds, operation);
            process.destroyForcibly();
            // 等待进程完全终止
            try {
                process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("进程执行超时（超过" + timeoutSeconds + "秒）: " + operation);
        }

        return process.exitValue();
    }
}
