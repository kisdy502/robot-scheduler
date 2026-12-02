package com.zioneer.robotscheduler.core.map;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * 本地目录附件存储（默认实现；句柄=绝对路径，兼容存量存档的平铺文件）。
 *
 * <p>新句柄形态 {mapName}/{version}/{fileName} 分目录——修复平铺时代"一堆时间戳文件
 * 无法辨认归属"的问题；读取对无目录的旧平铺句柄（绝对路径直指文件）同样支持。</p>
 */
public class LocalMapAttachmentStore implements MapAttachmentStore {

    private final Path baseDir;

    public LocalMapAttachmentStore(Path baseDir) {
        this.baseDir = baseDir;
    }

    @Override
    public String put(String mapName, String version, String fileName, byte[] content) {
        try {
            Path target = baseDir.resolve(sanitize(mapName)).resolve(sanitize(version))
                    .resolve(sanitize(fileName));
            Files.createDirectories(target.getParent());
            // 原子写：临时文件 + move，避免读到半写文件
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(tmp, content);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return target.toString();
        } catch (IOException e) {
            throw new IllegalStateException("地图附件写入失败: " + fileName, e);
        }
    }

    @Override
    public Optional<byte[]> get(String handle) {
        if (handle == null || handle.isBlank()) {
            return Optional.empty();
        }
        Path path = Path.of(handle);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(path));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public void delete(String handle) {
        if (handle == null || handle.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(Path.of(handle));
        } catch (IOException ignored) {
        }
    }

    @Override
    public boolean supports(String handle) {
        return handle != null && !handle.startsWith("minio://");
    }

    /** 路径段净化：防路径穿越（../）与非法字符；保留文件扩展名的点。 */
    private String sanitize(String segment) {
        if (segment == null || segment.isBlank()) {
            return "_";
        }
        String cleaned = segment.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return cleaned.isBlank() ? "_" : cleaned;
    }
}
