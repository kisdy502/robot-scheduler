package com.zioneer.robotscheduler.api.config;

import com.zioneer.robotscheduler.core.map.MapAttachmentStore;
import com.zioneer.robotscheduler.persistence.map.MinioMapAttachmentStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 地图附件存储装配：按配置组合主存储（MinIO=商用标配 / LOCAL=本机兜底）与
 * 兼读回退（两种句柄并存——存量存档的本地路径句柄照常读，新上传走主存储）。
 */
@Slf4j
@Configuration
public class MapAttachmentStoreConfiguration {

    @Bean
    @Primary
    public MapAttachmentStore compositeMapAttachmentStore(
            MapStorageProperties properties,
            MinioMapAttachmentStore minio,
            com.zioneer.robotscheduler.core.map.LocalMapAttachmentStore local) {
        MapAttachmentStore primary = properties.getAttachmentStore() == MapStorageProperties.AttachmentStoreMode.MINIO
                ? minio : local;
        MapAttachmentStore fallback = primary == minio ? local : minio;
        log.info("地图附件存储: 主={}（fallback 兼读 {}）", primary.getClass().getSimpleName(),
                fallback.getClass().getSimpleName());
        return new CompositeMapAttachmentStore(primary, fallback);
    }
}
