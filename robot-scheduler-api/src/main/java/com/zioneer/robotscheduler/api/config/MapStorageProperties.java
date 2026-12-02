package com.zioneer.robotscheduler.api.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 地图存储配置（附件走 MapAttachmentStore 端口：MinIO 对象存储或本地目录兜底）。
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "robot.scheduler.map")
public class MapStorageProperties {

    /** 本地调试兜底：地图元数据 json 路径。 */
    private String metadataPath;

    /** 本地调试兜底：地图 png/pgm 路径。 */
    private String pgmPath;

    /** 本地调试兜底：SLAM 地图 yaml 路径。 */
    private String yamlPath;

    /** 附件存储模式：minio（默认，商用标配）/local（本机调试兜底）。 */
    private AttachmentStoreMode attachmentStore = AttachmentStoreMode.MINIO;

    /** 本地模式附件目录。 */
    private String attachmentDir = "./data/map-attachments";

    /** MinIO 端点（如 http://127.0.0.1:9001 或 dev ceph-rgw 地址）。 */
    private String minioEndpoint = "http://127.0.0.1:9001";

    private String minioAccessKey = "minioadmin";

    private String minioSecretKey = "minioadmin";

    /** 地图附件桶。 */
    private String minioBucket = "robot-scheduler-map-attachments";

    /** DB 无激活版本时是否尝试从配置文件加载。 */
    private boolean fallbackToFiles = true;

    public enum AttachmentStoreMode { MINIO, LOCAL }
}
