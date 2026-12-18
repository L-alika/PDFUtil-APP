package com.pdfutil.common.core.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * OFD 产物结构校验（GB/T 33190 容器层面的最小完整性检查）。
 *
 * 校验内容：
 * 1. 文件是可读 ZIP，条目无重复、全部条目可完整读出（CRC/截断检查，流式不占内存）；
 * 2. 根目录存在 OFD.xml 且 XML well-formed，能定位 DocRoot（Document.xml）；
 * 3. Document.xml well-formed，其 Pages/Page 数量即页数，每页 BaseLoc
 *    指向的条目存在且 XML well-formed；
 * 4. 期望页数 &gt; 0 时，实际页数必须与源文件页数一致。
 *
 * 这不替代主流 OFD 阅读器的实机兼容验证，只保证不把结构损坏的产物当成功交付。
 * 等价的独立校验脚本见 scripts/validate_ofd.py。
 */
public final class OfdValidator {

    private static final Logger log = LoggerFactory.getLogger(OfdValidator.class);

    /** 单个 XML 条目读入内存的上限，防止异常产物撑爆内存 */
    private static final long MAX_XML_BYTES = 64L * 1024 * 1024;
    /** ZIP 条目数上限（页数上限 2000 时每页数个条目，留足余量） */
    private static final int MAX_ENTRIES = 100_000;

    private OfdValidator() {
    }

    /**
     * 校验 OFD 文件结构。
     *
     * @param ofdPath       OFD 文件路径
     * @param expectedPages 期望页数，&lt;=0 表示不比对页数（仅要求至少 1 页）
     * @return 实际页数
     * @throws IOException 校验失败，消息说明具体损坏点
     */
    public static int validate(Path ofdPath, int expectedPages) throws IOException {
        File file = ofdPath.toFile();
        if (!file.isFile() || file.length() == 0) {
            throw new IOException("OFD 产物不存在或为空: " + ofdPath);
        }
        try (ZipFile zip = new ZipFile(file)) {
            Set<String> names = new HashSet<>();
            List<ZipEntry> entries = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                entries.add(entry);
                if (entries.size() > MAX_ENTRIES) {
                    throw new IOException("OFD 产物条目数异常（超过 " + MAX_ENTRIES + "）: " + ofdPath);
                }
                if (!entry.isDirectory() && !names.add(normalize(entry.getName()))) {
                    throw new IOException("OFD 产物存在重复条目: " + entry.getName());
                }
            }
            // 流式读完每个条目，验证 CRC 与截断（不把内容留在内存）
            byte[] buf = new byte[64 * 1024];
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    if (in == null) {
                        throw new IOException("OFD 产物条目无法读取: " + entry.getName());
                    }
                    while (in.read(buf) != -1) {
                        // 仅校验可读性
                    }
                } catch (IOException e) {
                    throw new IOException("OFD 产物条目损坏（" + entry.getName() + "）: " + e.getMessage(), e);
                }
            }

            Document ofdXml = parseXmlEntry(zip, names, "OFD.xml");
            String docRoot = findDocRoot(ofdXml);
            if (docRoot == null) {
                // 兜底：找任意 */Document.xml（部分生产者 OFD.xml 写法不同）
                for (String name : names) {
                    if (name.endsWith("/Document.xml") || "Document.xml".equals(name)) {
                        docRoot = name;
                        break;
                    }
                }
            }
            if (docRoot == null || !names.contains(normalize(docRoot))) {
                throw new IOException("OFD 产物缺少 Document.xml（DocRoot=" + docRoot + "）");
            }
            docRoot = normalize(docRoot);
            Document documentXml = parseXmlEntry(zip, names, docRoot);
            String docDir = docRoot.contains("/")
                    ? docRoot.substring(0, docRoot.lastIndexOf('/') + 1) : "";

            List<String> pageLocs = new ArrayList<>();
            collectPageLocs(documentXml.getDocumentElement(), pageLocs);
            if (pageLocs.isEmpty()) {
                throw new IOException("OFD 产物 Document.xml 中没有 Pages/Page（零页）");
            }
            for (String loc : pageLocs) {
                String resolved = resolve(docDir, loc);
                if (resolved == null || !names.contains(resolved)) {
                    throw new IOException("OFD 产物页面条目缺失: " + loc + "（解析为 " + resolved + "）");
                }
                parseXmlEntry(zip, names, resolved);
            }
            int pages = pageLocs.size();
            if (expectedPages > 0 && pages != expectedPages) {
                throw new IOException("OFD 产物页数与源文件不一致: 产物 " + pages
                        + " 页，源文件 " + expectedPages + " 页");
            }
            log.info("OFD 产物校验通过: {} ({} 页, {} 个条目)", ofdPath, pages, entries.size());
            return pages;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("OFD 产物校验失败: " + ofdPath + " - " + e.getMessage(), e);
        }
    }

    private static String normalize(String name) {
        String n = name.replace('\\', '/');
        while (n.startsWith("./")) {
            n = n.substring(2);
        }
        return n.startsWith("/") ? n.substring(1) : n;
    }

    /** 相对 docDir 解析 BaseLoc，处理 ../ 与前导 /；越界返回 null */
    private static String resolve(String docDir, String loc) {
        if (loc == null || loc.trim().isEmpty()) {
            return null;
        }
        String combined = loc.startsWith("/") ? normalize(loc) : docDir + normalize(loc);
        List<String> parts = new ArrayList<>();
        for (String part : combined.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (parts.isEmpty()) {
                    return null;
                }
                parts.remove(parts.size() - 1);
            } else {
                parts.add(part);
            }
        }
        return String.join("/", parts);
    }

    private static String findDocRoot(Document ofdXml) {
        NodeList all = ofdXml.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Node node = all.item(i);
            if ("DocRoot".equals(localName(node))) {
                String text = node.getTextContent();
                if (text != null && !text.trim().isEmpty()) {
                    return text.trim();
                }
            }
        }
        return null;
    }

    private static void collectPageLocs(Element element, List<String> out) {
        if (element == null) {
            return;
        }
        if ("Page".equals(localName(element))) {
            String baseLoc = element.getAttribute("BaseLoc");
            out.add(baseLoc == null ? "" : baseLoc.trim());
            return; // Page 下不再嵌套 Page
        }
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element) {
                collectPageLocs((Element) child, out);
            }
        }
    }

    private static String localName(Node node) {
        String local = node.getLocalName();
        if (local != null) {
            return local;
        }
        String name = node.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static Document parseXmlEntry(ZipFile zip, Set<String> names, String entryName)
            throws IOException {
        String normalized = normalize(entryName);
        if (!names.contains(normalized)) {
            throw new IOException("OFD 产物缺少关键条目: " + entryName);
        }
        ZipEntry entry = zip.getEntry(normalized);
        if (entry == null) {
            // 条目名带 ./ 前缀等情况：线性查找
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (normalize(e.getName()).equals(normalized)) {
                    entry = e;
                    break;
                }
            }
        }
        if (entry == null) {
            throw new IOException("OFD 产物缺少关键条目: " + entryName);
        }
        byte[] bytes;
        try (InputStream in = zip.getInputStream(entry);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_XML_BYTES) {
                    throw new IOException("OFD 产物 XML 条目过大: " + entryName);
                }
                out.write(buf, 0, n);
            }
            bytes = out.toByteArray();
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            // XXE 防护：校验器也用于输入 OFD 预检，不信任内容；允许 DOCTYPE
            // 声明本身（部分生产者会写），但禁止外部实体/外部 DTD 加载
            setFeatureQuietly(factory,
                    "http://xml.org/sax/features/external-general-entities", false);
            setFeatureQuietly(factory,
                    "http://xml.org/sax/features/external-parameter-entities", false);
            setFeatureQuietly(factory,
                    "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            throw new IOException("OFD 产物 XML 不合法（" + entryName + "）: " + e.getMessage(), e);
        }
    }

    private static void setFeatureQuietly(DocumentBuilderFactory factory,
                                          String feature, boolean value) {
        try {
            factory.setFeature(feature, value);
        } catch (Exception ignored) {
            // 解析器不支持该特性时靠 expandEntityReferences=false 兜底
        }
    }

    /** 仅供脚本/测试对照的入口说明（UTF-8 固定，避免平台编码差异） */
    static String charsetName() {
        return StandardCharsets.UTF_8.name();
    }
}
