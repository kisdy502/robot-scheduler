package com.zioneer.robotscheduler.api.contract;

import com.zioneer.robotscheduler.api.config.ApiExceptionHandler;
import com.zioneer.robotscheduler.api.config.MapExceptionHandler;
import com.zioneer.robotscheduler.api.config.MapStorageProperties;
import com.zioneer.robotscheduler.api.controller.MapController;
import com.zioneer.robotscheduler.api.service.MapSwitchService;
import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.traffic.InMemoryTrafficRegistry;
import com.zioneer.robotscheduler.common.core.error.ErrorCode;
import com.zioneer.robotscheduler.core.map.LocalMapAttachmentStore;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadataParser;
import com.zioneer.robotscheduler.core.repository.MapArchiveRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 地图管理采用 Result，不能落入兼容调度接口的 detail 错误信封。 */
class MapApiContractTest {
    private static final String MAP = """
            {"versionInfo":{"version":"v1","status":"published"},
             "mapInfo":{"mapName":"ContractMap","floors":[{
               "floorId":"F1","defaultMaxSpeed":1.0,"waypoints":[],"paths":[]
             }]}}
            """;

    private MockMultipartFile metadata(String json) {
        return new MockMultipartFile("metadata", "metadata.json", "application/json",
                json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void uploadWhileBound_returns409Result_thenSucceedsAfterRelease() throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        manager.activateFromJson(MAP, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, new MapStorageProperties(), testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        try (var binding = manager.bindTask()) {
            mvc.perform(multipart("/api/v1/maps/upload").file(metadata(MAP.replace("v1", "v2"))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.status").value(ErrorCode.SCHEDULER_MAP_SWITCH_CONFLICT.getCode()))
                    .andExpect(jsonPath("$.msg").isNotEmpty())
                    .andExpect(jsonPath("$.data").isEmpty())
                    .andExpect(jsonPath("$.detail").doesNotExist());
            mvc.perform(get("/api/v1/maps/current"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value("v1"));
        }
        mvc.perform(multipart("/api/v1/maps/upload").file(metadata(MAP.replace("v1", "v2"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(0))
                .andExpect(jsonPath("$.data.version").value("v2"));
    }

    @Test
    void draftMap_returns400Result() throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, new MapStorageProperties(), testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        mvc.perform(multipart("/api/v1/maps/upload").file(metadata(MAP.replace("published", "draft"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(10000))
                .andExpect(jsonPath("$.detail").doesNotExist());
    }

    /** 地图包解包顺序同真实导出：pgm 在 png 之前，验证 png 优先；.lxmap 与 native 机器人包应被忽略。 */
    @Test
    void uploadPackage_activatesMap_andStoresPngOverPgm(@TempDir Path attachmentDir) throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        manager.activateFromJson(MAP, null, null);
        MapStorageProperties props = new MapStorageProperties();
        props.setAttachmentDir(attachmentDir.toString());
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, props, testStore(attachmentDir), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        byte[] pkg = zipOf(
                "map_info.json", MAP.replace("v1", "v2").getBytes(StandardCharsets.UTF_8),
                "global_map.pgm", "P5 fake-pgm".getBytes(StandardCharsets.UTF_8),
                "global_map.png", "fake-png".getBytes(StandardCharsets.UTF_8),
                "global_map.yaml", "resolution: 0.05".getBytes(StandardCharsets.UTF_8),
                "global_map.yaml.lxmap", "should-be-ignored".getBytes(StandardCharsets.UTF_8),
                "native/lightning.zip", "robot-side-package".getBytes(StandardCharsets.UTF_8));
        try (var binding = manager.bindTask()) {
            mvc.perform(multipart("/api/v1/maps/upload-package")
                            .file(new MockMultipartFile("package", "map.zip", "application/zip", pkg)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.status").value(ErrorCode.SCHEDULER_MAP_SWITCH_CONFLICT.getCode()))
                    .andExpect(jsonPath("$.detail").doesNotExist());
        }
        mvc.perform(multipart("/api/v1/maps/upload-package")
                        .file(new MockMultipartFile("package", "map.zip", "application/zip", pkg)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(0))
                .andExpect(jsonPath("$.data.version").value("v2"))
                .andExpect(jsonPath("$.data.map_name").value("ContractMap"))
                .andExpect(jsonPath("$.data.activated").value(true));
        mvc.perform(get("/api/v1/maps/current"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value("v2"));
        // 新 key 结构 {mapName}/{version}/{file}：递归收集所有文件名断言
        var stored = new java.util.ArrayList<String>();
        try (var walk = Files.walk(attachmentDir)) {
            walk.filter(Files::isRegularFile).forEach(p -> stored.add(p.getFileName().toString()));
        }
        assertTrue(stored.stream().anyMatch(n -> n.endsWith("global_map.png")),
                "应存 png 附件: " + stored);
        assertTrue(stored.stream().noneMatch(n -> n.endsWith(".pgm")),
                "有 png 时不应再存 pgm: " + stored);
        assertTrue(stored.stream().noneMatch(n -> n.contains("lxmap")),
                "lxmap 干扰文件不应入库: " + stored);
    }

    @Test
    void uploadPackage_withoutMetadataJson_returns400(@TempDir Path attachmentDir) throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        MapStorageProperties props = new MapStorageProperties();
        props.setAttachmentDir(attachmentDir.toString());
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, props, testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        byte[] pkg = zipOf(
                "global_map.png", "fake-png".getBytes(StandardCharsets.UTF_8),
                "native/lightning.zip", "robot-side-package".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/v1/maps/upload-package")
                        .file(new MockMultipartFile("package", "map.zip", "application/zip", pkg)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(10000))
                .andExpect(jsonPath("$.msg").isNotEmpty())
                .andExpect(jsonPath("$.detail").doesNotExist());
    }

    @Test
    void uploadPackage_notZipFile_returns400() throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, new MapStorageProperties(), testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        mvc.perform(multipart("/api/v1/maps/upload-package").file(new MockMultipartFile("package",
                        "map.zip", "application/zip", "not-a-zip".getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(10000))
                .andExpect(jsonPath("$.detail").doesNotExist());
    }

    private byte[] zipOf(Object... nameAndContent) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < nameAndContent.length; i += 2) {
                zip.putNextEntry(new ZipEntry((String) nameAndContent[i]));
                zip.write((byte[]) nameAndContent[i + 1]);
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static LocalMapAttachmentStore testStore() {
        return new LocalMapAttachmentStore(java.nio.file.Path.of("target/test-attachments"));
    }

    private static MapSwitchService switchService(com.zioneer.robotscheduler.core.map.MapManager manager) {
        return new MapSwitchService(manager, testStore(),
                new TaskAssignmentRegistry(new com.zioneer.robotscheduler.core.repository.InMemoryRobotRuntimeRepository(), null),
                new InMemoryTrafficRegistry());
    }

    private static LocalMapAttachmentStore testStore(java.nio.file.Path dir) {
        return new LocalMapAttachmentStore(dir);
    }

    /** 异步切图：202 受理 + 进度查询（无占用时直接排空完成激活）。 */
    @Test
    void switchRequest_acceptsAndCompletesAsync() throws Exception {
        MapArchiveRepository archiveRepo = mock(MapArchiveRepository.class);
        org.mockito.Mockito.when(archiveRepo.findByMapNameAndVersion(anyString(), anyString()))
                .thenReturn(java.util.Optional.empty());
        MapManager manager = new MapManager(new MapMetadataParser(), archiveRepo);
        manager.activateFromJson(MAP, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, new MapStorageProperties(),
                testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        byte[] pkg = zipOf(
                "map_info.json", MAP.replace("v1", "v3").getBytes(StandardCharsets.UTF_8),
                "global_map.yaml", "resolution: 0.05".getBytes(StandardCharsets.UTF_8));
        var accepted = mvc.perform(multipart("/api/v1/maps/switch-request")
                        .file(new MockMultipartFile("package", "map.zip", "application/zip", pkg)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value(0))
                .andExpect(jsonPath("$.data.switch_id").isNotEmpty()).andReturn();
        String switchId = com.jayway.jsonpath.JsonPath.read(
                accepted.getResponse().getContentAsString(), "$.data.switch_id");
        // 排空（无占用立即通过）→ 激活 → done；轮询上限 5s
        long deadline = System.currentTimeMillis() + 5000;
        String phase = null;
        while (System.currentTimeMillis() < deadline) {
            var body = mvc.perform(get("/api/v1/maps/switch-request/" + switchId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.switch_id").value(switchId))
                    .andReturn().getResponse().getContentAsString();
            phase = com.jayway.jsonpath.JsonPath.read(body, "$.data.phase");
            if ("done".equals(phase) || "failed".equals(phase)) {
                break;
            }
            Thread.sleep(200);
        }
        org.junit.jupiter.api.Assertions.assertEquals("done", phase, "异步切图应完成激活");
        mvc.perform(get("/api/v1/maps/current"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("v3"));
    }

    /** 异步切图进度查询：不存在的 switchId 返回 404（FastAPI 信封）。 */
    @Test
    void switchRequest_unknownIdReturns404() throws Exception {
        MapManager manager = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        manager.activateFromJson(MAP, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(new MapController(manager, new MapStorageProperties(),
                testStore(), switchService(manager)))
                .setControllerAdvice(new MapExceptionHandler(), new ApiExceptionHandler()).build();
        mvc.perform(get("/api/v1/maps/switch-request/missing-id"))
                .andExpect(status().isNotFound());
    }
}
