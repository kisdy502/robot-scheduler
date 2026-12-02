package com.zioneer.robotscheduler.api.config;

import com.zioneer.robotscheduler.core.map.MapAttachmentStore;
import lombok.RequiredArgsConstructor;

import java.util.Optional;

/**
 * 组合附件存储（迁移期兼容）：写入走主存储（MinIO），读取按句柄 supports() 分发——
 * 存量存档的本地路径句柄由本地实现读回，MinIO 句柄由 MinIO 实现读回，两者并存无缝。
 */
@RequiredArgsConstructor
public class CompositeMapAttachmentStore implements MapAttachmentStore {

    private final MapAttachmentStore primary;   // 新写入目的地（配置决定：MinIO 或本地）
    private final MapAttachmentStore fallback;  // 兼容读（另一形态句柄）

    @Override
    public String put(String mapName, String version, String fileName, byte[] content) {
        return primary.put(mapName, version, fileName, content);
    }

    @Override
    public Optional<byte[]> get(String handle) {
        if (primary.supports(handle)) {
            return primary.get(handle);
        }
        return fallback.get(handle);
    }

    @Override
    public void delete(String handle) {
        if (primary.supports(handle)) {
            primary.delete(handle);
        } else {
            fallback.delete(handle);
        }
    }

    @Override
    public boolean supports(String handle) {
        return primary.supports(handle) || fallback.supports(handle);
    }
}
