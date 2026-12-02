package com.zioneer.robotscheduler.persistence.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.zioneer.robotscheduler.core.map.MapAttachmentStore;
import com.zioneer.robotscheduler.core.map.LocalMapAttachmentStore;
import com.zioneer.robotscheduler.persistence.map.MinioMapAttachmentStore;
import com.zioneer.robotscheduler.persistence.support.AuditUserProvider;
import com.zioneer.robotscheduler.persistence.support.CommonFieldMetaObjectHandler;
import com.zioneer.robotscheduler.persistence.support.SnowflakeIdGenerator;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 持久层自动装配：分页插件（PostgreSQL）+ 审计填充 + 雪花 ID + Mapper 扫描
 * + MinIO 地图附件存储 bean（attachment-store=minio 时启用）。
 *
 * <p>必须先于 MybatisPlusAutoConfiguration 处理：@MapperScan 注册 MapperScannerConfigurer 后，
 * MyBatis 的兜底扫描器（扫根包找 @Mapper）才会让位；否则它抢先执行——找不到 @Mapper 报
 * "No MyBatis mapper was found"警告，找到了则双重注册报 "Bean already defined"。</p>
 */
@AutoConfiguration
@AutoConfigureBefore(MybatisPlusAutoConfiguration.class)
@MapperScan("com.zioneer.robotscheduler.persistence.mapper")
public class PersistenceAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));
        return interceptor;
    }

    @Bean
    @ConditionalOnMissingBean(MetaObjectHandler.class)
    public MetaObjectHandler commonFieldMetaObjectHandler() {
        return new CommonFieldMetaObjectHandler(defaultAuditUserProvider());
    }

    @Bean
    @ConditionalOnMissingBean
    public AuditUserProvider defaultAuditUserProvider() {
        return () -> "system";
    }

    @Bean
    @ConditionalOnMissingBean
    public SnowflakeIdGenerator snowflakeIdGenerator() {
        return new SnowflakeIdGenerator();
    }

    /** MinIO 附件实现（attachment-store=minio 时装配；api 层包 Composite 分发）。 */
    @Bean
    @ConditionalOnMissingBean
    public MinioMapAttachmentStore minioMapAttachmentStore(
            @Value("${robot.scheduler.map.minio-endpoint:http://127.0.0.1:9001}") String endpoint,
            @Value("${robot.scheduler.map.minio-access-key:minioadmin}") String accessKey,
            @Value("${robot.scheduler.map.minio-secret-key:minioadmin}") String secretKey,
            @Value("${robot.scheduler.map.minio-bucket:robot-scheduler-map-attachments}") String bucket) {
        return new MinioMapAttachmentStore(endpoint, accessKey, secretKey, bucket);
    }

    /** 本地附件实现（attachment-store=local 或 MinIO 句柄读取回退；始终装配）。 */
    @Bean
    @ConditionalOnMissingBean
    public LocalMapAttachmentStore localMapAttachmentStore(
            @Value("${robot.scheduler.map.attachment-dir:./data/map-attachments}") String attachmentDir) {
        return new LocalMapAttachmentStore(java.nio.file.Path.of(attachmentDir));
    }

    /** 附件存储端口 bean 缺省别名（api 层可 @Primary 覆盖组合形态）。 */
    @Bean(name = "mapAttachmentStore")
    @ConditionalOnMissingBean(MapAttachmentStore.class)
    public MapAttachmentStore mapAttachmentStore(LocalMapAttachmentStore local) {
        return local;
    }
}
