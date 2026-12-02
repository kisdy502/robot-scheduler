package com.zioneer.robotscheduler.core.map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 本地附件存储测试：key 结构（归属可辨认）+ 往返读写 + 原子写 + 句柄兼容语义。 */
class LocalMapAttachmentStoreTest {

    @TempDir
    Path base;

    @Test
    void putGetRoundTrip_withOwnershipDirectory() {
        LocalMapAttachmentStore store = new LocalMapAttachmentStore(base);
        String handle = store.put("map1123HD", "v13.1.2", "global_map.png", new byte[]{1, 2, 3});

        // key 结构 {mapName}/{version}/{file}——平铺时代无法辨认归属的痛点修复
        assertThat(handle).contains("map1123HD").contains("v13.1.2").endsWith("global_map.png");
        // 附件确实在归属目录下
        assertThat(Files.exists(base.resolve("map1123HD").resolve("v13.1.2").resolve("global_map.png"))).isTrue();

        Optional<byte[]> back = store.get(handle);
        assertThat(back).isPresent();
        assertThat(back.get()).containsExactly(1, 2, 3);

        store.delete(handle);
        assertThat(store.get(handle)).isEmpty();
    }

    @Test
    void filenameDotPreserved_bySanitize() {
        // 扩展名的点不能被净化掉（早期 sanitize 把 global_map.png 写成 global_map_png 的 bug）
        LocalMapAttachmentStore store = new LocalMapAttachmentStore(base);
        String handle = store.put("m", "v1", "global_map.pgm", "P5".getBytes());
        assertThat(handle).endsWith("global_map.pgm");
    }

    @Test
    void legacyFlatHandleStillReadable() {
        // 存量存档的旧句柄是平铺绝对路径（无归属目录）——读侧兼容
        Path legacy = base.resolve("1794994747916_global_map.png");
        try {
            Files.write(legacy, new byte[]{9});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        LocalMapAttachmentStore store = new LocalMapAttachmentStore(base);
        assertThat(store.get(legacy.toString())).isPresent();
        assertThat(store.supports(legacy.toString())).isTrue();
        // minio:// 句柄不归本地实现管
        assertThat(store.supports("minio://bucket/key")).isFalse();
    }
}
