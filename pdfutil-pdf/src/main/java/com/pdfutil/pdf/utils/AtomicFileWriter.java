package com.pdfutil.pdf.utils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * 原子写文件：先写同目录临时文件再替换目标文件。
 * 直接 Files.writeString 目标文件会先截断，进程崩溃/断电时
 * 本地 JSON 元数据（文档/目录/分页/任务）会被写坏成半截文件，
 * 下次启动加载失败等于整库元数据丢失。
 */
public final class AtomicFileWriter {

    private AtomicFileWriter() {
    }

    public static void writeString(Path target, String content) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                // 部分文件系统/Windows 跨卷不支持 ATOMIC_MOVE 时回退普通替换
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 临时文件清理失败不掩盖主流程结果
            }
        }
    }
}
