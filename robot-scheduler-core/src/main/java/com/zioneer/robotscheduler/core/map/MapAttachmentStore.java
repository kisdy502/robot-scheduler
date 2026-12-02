package com.zioneer.robotscheduler.core.map;

import java.util.Optional;

/**
 * 地图附件存储端口（png/pgm 底图与 SLAM yaml 的对象存取）。
 *
 * <p>实现形态：本地目录（默认，句柄=绝对路径）或 MinIO 对象存储（句柄=minio://{bucket}/{key}）。
 * 句柄由实现的调用方持久化到存档字段（pgmPath/yamlPath），读侧凭句柄取回字节流——
 * 上层（MapController 附件读写、geo yaml 解析）不感知句柄指向哪里。</p>
 */
public interface MapAttachmentStore {

    /**
     * 存入附件，返回可持久化句柄（写入存档的 pgmPath/yamlPath 字段值）。
     *
     * @param mapName   地图名（key 组成部分，保证附件可辨认归属——平铺目录时代无法辨认的痛点）
     * @param version   地图版本
     * @param fileName  原始文件名（png/pgm/yaml）
     * @param content   文件字节
     */
    String put(String mapName, String version, String fileName, byte[] content);

    /** 按句柄取回字节；句柄无效/对象不存在返回 empty（上层决定回退或 404）。 */
    Optional<byte[]> get(String handle);

    /** 按句柄删除（存档清理配套）。 */
    void delete(String handle);

    /** 句柄是否属于本存储（跨实现兼容判定：迁移期本地句柄与 MinIO 句柄并存）。 */
    boolean supports(String handle);
}
