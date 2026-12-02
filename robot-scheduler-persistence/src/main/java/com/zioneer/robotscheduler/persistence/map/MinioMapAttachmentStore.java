package com.zioneer.robotscheduler.persistence.map;

import com.zioneer.robotscheduler.core.map.MapAttachmentStore;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.util.Optional;

/**
 * MinIO 附件存储实现（句柄 = minio://{bucket}/{mapName}/{version}/{fileName}）。
 *
 * <p>商用架构标配三件套之一（minio/redis/postgresql）；开发环境 ceph-rgw 现成。
 * bucket 启动时自动创建；对象 key 与本地实现的目录结构一致——存档字段从
 * "绝对路径"语义升级为"存储句柄"语义，读取方按 supports() 分发。</p>
 */
@Slf4j
public class MinioMapAttachmentStore implements MapAttachmentStore {

    public static final String HANDLE_PREFIX = "minio://";

    private final MinioClient client;
    private final String bucket;

    public MinioMapAttachmentStore(String endpoint, String accessKey, String secretKey, String bucket) {
        this.client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        this.bucket = bucket;
        ensureBucket();
    }

    private void ensureBucket() {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("MinIO 地图附件桶已创建: bucket={}", bucket);
            }
        } catch (Exception e) {
            // 连不上 MinIO 不阻断启动：地图上传走不到这里才报错，本地兜底实现可用
            log.warn("MinIO 桶检查失败（地图附件将无法对象存储）: bucket={} error={}", bucket, e.getMessage());
        }
    }

    @Override
    public String put(String mapName, String version, String fileName, byte[] content) {
        String key = objectKey(mapName, version, fileName);
        try (var in = new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .stream(in, content.length, -1)
                    .build());
            return HANDLE_PREFIX + bucket + "/" + key;
        } catch (Exception e) {
            throw new IllegalStateException("地图附件上传 MinIO 失败: " + key, e);
        }
    }

    @Override
    public Optional<byte[]> get(String handle) {
        String key = keyOf(handle);
        if (key == null) {
            return Optional.empty();
        }
        try (var in = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            return Optional.of(in.readAllBytes());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override
    public void delete(String handle) {
        String key = keyOf(handle);
        if (key == null) {
            return;
        }
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (Exception e) {
            log.warn("MinIO 附件删除失败: {} error={}", key, e.getMessage());
        }
    }

    @Override
    public boolean supports(String handle) {
        return handle != null && handle.startsWith(HANDLE_PREFIX);
    }

    /** minio://{bucket}/{key} → {key}；bucket 不匹配返回 null（跨桶句柄不支持）。 */
    private String keyOf(String handle) {
        if (!supports(handle)) {
            return null;
        }
        String rest = handle.substring(HANDLE_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || !bucket.equals(rest.substring(0, slash))) {
            return null;
        }
        return rest.substring(slash + 1);
    }

    private String objectKey(String mapName, String version, String fileName) {
        return sanitize(mapName) + "/" + sanitize(version) + "/" + sanitize(fileName);
    }

    private String sanitize(String segment) {
        if (segment == null || segment.isBlank()) {
            return "_";
        }
        String cleaned = segment.trim();
        return cleaned.isBlank() ? "_" : cleaned;
    }
}
