package com.zioneer.robotscheduler.api.controller;

import com.zioneer.robotscheduler.api.dto.MapCurrentSummary;
import com.zioneer.robotscheduler.api.dto.MapDetailData;
import com.zioneer.robotscheduler.api.dto.MapGeoData;
import com.zioneer.robotscheduler.api.dto.MapSwitchAcceptData;
import com.zioneer.robotscheduler.api.dto.MapSwitchStatusData;
import com.zioneer.robotscheduler.api.dto.MapUploadResult;
import com.zioneer.robotscheduler.api.dto.MapWaypointRow;
import com.zioneer.robotscheduler.common.core.result.Result;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadata;
import com.zioneer.robotscheduler.core.map.MapMetadataException;
import com.zioneer.robotscheduler.core.map.WaypointType;
import com.zioneer.robotscheduler.core.routing.NavigationGraph;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.zioneer.robotscheduler.api.service.MapSwitchService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 地图管理端点（内部管理接口：Result 信封 + multipart 上传；对外调度端点不在此处）。
 *
 * <p>地图元数据一个 json 全量描述（SLAM 坐标系）；png 与 SLAM yaml 为附件（存档路径）。</p>
 */
@Tag(name = "地图管理")
@Slf4j
@RestController
@RequestMapping("/api/v1/maps")
@RequiredArgsConstructor
public class MapController {

    private final MapManager mapManager;
    private final com.zioneer.robotscheduler.api.config.MapStorageProperties storageProperties;
    private final com.zioneer.robotscheduler.core.map.MapAttachmentStore attachmentStore;
    private final com.zioneer.robotscheduler.api.service.MapSwitchService switchService;

    @Operation(summary = "上传并激活地图（multipart: metadata.json 必填，map.png / map.yaml 可选附件）",
            description = "仅 published 版本可激活；有任务绑定或交通占用（停止确认中）时返回 HTTP 409 + Result 失败信封")
    @PostMapping("/upload")
    public Result<MapUploadResult> upload(
            @RequestPart("metadata") MultipartFile metadataFile,
            @RequestPart(value = "pgm", required = false) MultipartFile pgmFile,
            @RequestPart(value = "yaml", required = false) MultipartFile yamlFile) throws IOException {
        String metadataJson = new String(metadataFile.getBytes(), StandardCharsets.UTF_8);
        String mapName = mapManager.peekMapName(metadataJson);
        String version = mapManager.peekVersion(metadataJson);
        String pgmPath = storeAttachment(mapName, version, pgmFile);
        String yamlPath = storeAttachment(mapName, version, yamlFile);
        MapMetadata metadata = mapManager.activateFromJson(metadataJson, pgmPath, yamlPath);
        return activatedResult(metadata);
    }

    @Operation(summary = "上传地图包并激活（multipart: 地图编辑器导出的 zip 整包直传，服务端解包识别三件套）",
            description = "识别规则：元数据=含 mapInfo 字段的 json；图片=png 优先其次 pgm；yaml=.yaml/.yml（排除 .lxmap）；"
                    + "其余文件（如 native 机器人侧包）忽略。激活门禁与 /upload 一致（published + 无任务绑定 + 无交通占用）")
    @PostMapping("/upload-package")
    public Result<MapUploadResult> uploadPackage(
            @RequestPart("package") MultipartFile packageFile) throws IOException {
        MapPackageFiles pkg = extractMapPackage(packageFile);
        String mapName = mapManager.peekMapName(pkg.metadataJson());
        String version = mapManager.peekVersion(pkg.metadataJson());
        String imageAttachment = pkg.image() == null ? null
                : attachmentStore.put(mapName, version, pkg.imageName(), pkg.image());
        String yamlAttachment = pkg.yaml() == null ? null
                : attachmentStore.put(mapName, version, pkg.yamlName(), pkg.yaml());
        MapMetadata metadata = mapManager.activateFromJson(pkg.metadataJson(), imageAttachment, yamlAttachment);
        return activatedResult(metadata);
    }

    @Operation(summary = "异步切图（层次 2：立即受理，后台排空运行中任务后自动激活）",
            description = "202 语义：立即返回 switch_id 受理。调度后台对执行中任务安全停止、"
                    + "失联占用自动降级，收口后激活新图。进度查询 GET /maps/switch-request/{switch_id}；"
                    + "排空超时（默认 300s，可配）返回 failed + 阻塞机器人列表")
    @PostMapping("/switch-request")
    public org.springframework.http.ResponseEntity<Result<MapSwitchAcceptData>> switchRequest(
            @RequestPart("package") MultipartFile packageFile) throws IOException {
        MapPackageFiles pkg = extractMapPackage(packageFile);
        String mapName = mapManager.peekMapName(pkg.metadataJson());
        String version = mapManager.peekVersion(pkg.metadataJson());
        String imageAttachment = pkg.image() == null ? null
                : attachmentStore.put(mapName, version, pkg.imageName(), pkg.image());
        String yamlAttachment = pkg.yaml() == null ? null
                : attachmentStore.put(mapName, version, pkg.yamlName(), pkg.yaml());
        String switchId = switchService.accept(new MapSwitchService.PendingPackage(
                pkg.metadataJson(), imageAttachment, yamlAttachment));
        MapSwitchAcceptData data = new MapSwitchAcceptData();
        data.setSwitchId(switchId);
        data.setMapName(mapName);
        data.setVersion(version);
        return org.springframework.http.ResponseEntity.accepted().body(Result.ok(data));
    }

    @Operation(summary = "异步切图进度查询", description = "phase: pending/draining/switching/done/failed；"
            + "failed 携带 message 与 blocking_robots（排空超时的阻塞明细）")
    @GetMapping("/switch-request/{switchId}")
    public Result<MapSwitchStatusData> switchStatus(@PathVariable String switchId) {
        MapSwitchService.SwitchState state = switchService.status(switchId);
        if (state == null) {
            throw new com.zioneer.robotscheduler.core.dispatch.SchedulerHttpException(404, "切换请求不存在: " + switchId);
        }
        MapSwitchStatusData data = new MapSwitchStatusData();
        data.setSwitchId(switchId);
        data.setPhase(state.phase().name().toLowerCase());
        data.setMessage(state.message());
        data.setAcceptedAt(state.acceptedAtMillis());
        data.setUpdatedAt(state.updatedAtMillis());
        data.setBlockingRobots(state.blockingRobots());
        return Result.ok(data);
    }

    private Result<MapUploadResult> activatedResult(MapMetadata metadata) {
        MapUploadResult data = new MapUploadResult();
        data.setMapName(metadata.getMapName());
        data.setVersion(metadata.getVersionInfo().getVersion());
        data.setFloors(metadata.getFloors().size());
        data.setActivated(true);
        return Result.ok(data);
    }

    /** 地图包解包识别结果（元数据原文 + 图片/yaml 字节，未识别到的为 null）。 */
    private record MapPackageFiles(String metadataJson, String imageName, byte[] image, String yamlName, byte[] yaml) {
    }

    private static final long PACKAGE_EXTRACT_LIMIT_BYTES = 256L * 1024 * 1024;

    /** 服务端解包识别（与编辑器导出包格式约定一致）；解压全部在内存完成后再落盘，无路径穿越风险。 */
    private MapPackageFiles extractMapPackage(MultipartFile packageFile) throws IOException {
        if (packageFile == null || packageFile.isEmpty()) {
            throw new MapMetadataException("地图包文件为空");
        }
        String metadataJson = null;
        String pngName = null;
        byte[] png = null;
        String pgmName = null;
        byte[] pgm = null;
        String yamlName = null;
        byte[] yaml = null;
        long extracted = 0;
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(packageFile.getInputStream())) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = baseName(entry.getName());
                String name = entryName.toLowerCase();
                boolean metadataCandidate = name.endsWith(".json") && metadataJson == null;
                boolean imageCandidate = (name.endsWith(".png") && png == null)
                        || (name.endsWith(".pgm") && pgm == null);
                boolean yamlCandidate = (name.endsWith(".yaml") || name.endsWith(".yml"))
                        && !name.contains("lxmap") && yaml == null;
                if (!metadataCandidate && !imageCandidate && !yamlCandidate) {
                    continue;
                }
                byte[] content = zip.readAllBytes();
                extracted += content.length;
                if (extracted > PACKAGE_EXTRACT_LIMIT_BYTES) {
                    throw new MapMetadataException("地图包解压内容超过上限 " + PACKAGE_EXTRACT_LIMIT_BYTES + " 字节");
                }
                if (metadataCandidate && new String(content, StandardCharsets.UTF_8).contains("\"mapInfo\"")) {
                    metadataJson = new String(content, StandardCharsets.UTF_8);
                } else if (name.endsWith(".png")) {
                    pngName = entryName;
                    png = content;
                } else if (name.endsWith(".pgm")) {
                    pgmName = entryName;
                    pgm = content;
                } else {
                    yamlName = entryName;
                    yaml = content;
                }
            }
        } catch (java.util.zip.ZipException e) {
            throw new MapMetadataException("地图包不是有效的 zip 文件: " + e.getMessage(), e);
        }
        if (metadataJson == null) {
            throw new MapMetadataException("地图包内未找到地图元数据 json（需含 mapInfo 字段），请确认是地图编辑器导出的地图包");
        }
        // 与 upload-map 工具一致：图片 png 优先，缺 png 时退回 pgm
        String imageName = png != null ? pngName : pgmName;
        byte[] image = png != null ? png : pgm;
        return new MapPackageFiles(metadataJson, imageName, image, yamlName, yaml);
    }

    /** zip entry 名取末段文件名（不落盘解压，仅用于识别与附件命名；规避非法路径字符） */
    private static String baseName(String entryName) {
        int slash = Math.max(entryName.lastIndexOf('/'), entryName.lastIndexOf('\\'));
        return slash >= 0 ? entryName.substring(slash + 1) : entryName;
    }

    @Operation(summary = "当前激活地图摘要")
    @GetMapping("/current")
    public Result<MapCurrentSummary> current() {
        if (!mapManager.isLoaded()) {
            MapCurrentSummary unloaded = new MapCurrentSummary();
            unloaded.setLoaded(false);
            return Result.ok(unloaded);
        }
        var snapshot = mapManager.activeSnapshot().orElseThrow();
        MapMetadata metadata = snapshot.metadata();
        NavigationGraph graph = snapshot.graph();
        MapCurrentSummary data = new MapCurrentSummary();
        data.setLoaded(true);
        data.setMapName(metadata.getMapName());
        data.setVersion(metadata.getVersionInfo().getVersion());
        data.setCoordinateSystem(metadata.getCoordinateSystem());
        data.setFloors(metadata.getFloors().stream().map(floor -> {
            MapCurrentSummary.FloorSummary row = new MapCurrentSummary.FloorSummary();
            row.setFloorId(floor.getFloorId());
            row.setName(floor.getName() == null ? "" : floor.getName());
            row.setElevation(floor.getElevation());
            row.setWaypoints(floor.getWaypoints().size());
            row.setPaths(floor.getPaths().size());
            row.setZones(floor.getZoneConstraints().size());
            return row;
        }).toList());
        data.setInterFloorConnections(metadata.getInterFloorConnections().size());
        data.setActiveFloorId(snapshot.defaultFloorId());
        data.setLoadedAt(snapshot.loadedAt().toEpochMilli());
        data.setGraphEdges(graph.floorIds().size());
        return Result.ok(data);
    }

    @Operation(summary = "当前地图图片（PNG 格式，PGM 自动转换）")
    @GetMapping("/current/image")
    public org.springframework.http.ResponseEntity<byte[]> currentImage() {
        if (!mapManager.isLoaded()) {
            return org.springframework.http.ResponseEntity.notFound().build();
        }
        try {
            String pgmHandle = getPgmPathFromStorage();
            if (pgmHandle == null) {
                return org.springframework.http.ResponseEntity.notFound().build();
            }
            byte[] imageBytes = attachmentStore.get(pgmHandle).orElse(null);
            if (imageBytes == null) {
                return org.springframework.http.ResponseEntity.notFound().build();
            }
            // PNG 直出；PGM/PBM 转 PNG（P5 二进制灰度图）
            if (pgmHandle.toLowerCase().endsWith(".png")) {
                return org.springframework.http.ResponseEntity.ok()
                        .header("Content-Type", "image/png")
                        .header("Cache-Control", "max-age=30")
                        .body(imageBytes);
            }
            byte[] pngBytes = convertPgmToPng(imageBytes);
            if (pngBytes != null) {
                return org.springframework.http.ResponseEntity.ok()
                        .header("Content-Type", "image/png")
                        .header("Cache-Control", "max-age=30")
                        .body(pngBytes);
            }
            return org.springframework.http.ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.warn("地图图片获取失败: {}", e.getMessage());
            return org.springframework.http.ResponseEntity.status(500).build();
        }
    }

    /** PGM(P5 二进制灰度) → PNG 字节数组；解析失败返回 null */
    private byte[] convertPgmToPng(byte[] pgm) {
        try {
            // 跳过 magic（P5）和注释，读取 width/height/maxval
            int pos = 0;
            // P5
            pos = skipWhitespaceAndComments(pgm, pos + 2);
            int width = readInt(pgm, pos);
            pos = skipWhitespaceAndComments(pgm, pos);
            int height = readInt(pgm, pos);
            pos = skipWhitespaceAndComments(pgm, pos);
            int maxval = readInt(pgm, pos);
            pos++; // 单个空白分隔符
            if (width <= 0 || height <= 0 || maxval <= 0 || maxval > 255) return null;

            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                    width, height, java.awt.image.BufferedImage.TYPE_BYTE_GRAY);
            img.getRaster().setDataElements(0, 0, width, height,
                    java.util.Arrays.copyOfRange(pgm, pos, pos + width * height));
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (Exception e) {
            log.warn("PGM→PNG 转换失败: {}", e.getMessage());
            return null;
        }
    }

    private int skipWhitespaceAndComments(byte[] data, int pos) {
        while (pos < data.length) {
            if (data[pos] == '#') {
                while (pos < data.length && data[pos] != '\n') pos++;
            } else if (data[pos] == ' ' || data[pos] == '\t' || data[pos] == '\r' || data[pos] == '\n') {
                pos++;
            } else {
                break;
            }
        }
        return pos;
    }

    private int readInt(byte[] data, int pos) {
        int val = 0;
        while (pos < data.length && data[pos] >= '0' && data[pos] <= '9') {
            val = val * 10 + (data[pos] - '0');
            pos++;
        }
        return val;
    }

    @Operation(summary = "当前地图地理信息（origin/resolution/尺寸，前端定位地图图片用）")
    @GetMapping("/current/geo")
    public Result<MapGeoData> currentGeo() {
        if (!mapManager.isLoaded()) {
            MapGeoData unloaded = new MapGeoData();
            unloaded.setLoaded(false);
            return Result.ok(unloaded);
        }
        MapGeoData data = new MapGeoData();
        data.setLoaded(true);
        try {
            String yamlHandle = getYamlPathFromStorage();
            byte[] yamlBytes = yamlHandle == null ? null : attachmentStore.get(yamlHandle).orElse(null);
            if (yamlBytes != null) {
                // 简易 YAML 解析（只需几个标量字段）
                java.util.Properties props = new java.util.Properties();
                try (var reader = new java.io.StringReader(
                        new String(yamlBytes, StandardCharsets.UTF_8)
                                .replaceAll(":", "=")
                                .replaceAll("#.*\\n", "\n"))) {
                    props.load(reader);
                }
                data.setResolution(Double.parseDouble(props.getProperty("resolution", "0.05").trim()));
                data.setWidth(Integer.parseInt(props.getProperty("width", "0").trim()));
                data.setHeight(Integer.parseInt(props.getProperty("height", "0").trim()));
                // origin: [-16.4, -18.75, 0.0]
                String originStr = props.getProperty("origin", "[0, 0, 0]").replaceAll("[\\[\\]]", "").trim();
                String[] parts = originStr.split(",");
                data.setOriginX(Double.parseDouble(parts[0].trim()));
                data.setOriginY(Double.parseDouble(parts[1].trim()));
            }
        } catch (Exception e) {
            log.warn("地图 geo 信息解析失败: {}", e.getMessage());
        }
        return Result.ok(data);
    }

    private String getPgmPathFromStorage() {
        String activePath = mapManager.activeSnapshot().map(snapshot -> snapshot.pgmPath()).orElse(null);
        if (activePath != null && !activePath.isBlank()) return activePath;
        // 2. 回退：本地配置目录找 .pgm / .png
        try {
            String metadataPath = storageProperties.getMetadataPath();
            if (metadataPath != null && !metadataPath.isBlank()) {
                java.nio.file.Path dir = java.nio.file.Path.of(metadataPath).getParent();
                if (dir != null && java.nio.file.Files.exists(dir)) {
                    // 找 .png 优先
                    try (var files = java.nio.file.Files.list(dir)) {
                        var png = files.filter(f -> f.getFileName().toString().toLowerCase().endsWith(".png"))
                                .filter(f -> f.getFileName().toString().contains("global_map"))
                                .findFirst();
                        if (png.isPresent()) return png.get().toString();
                    }
                    try (var files = java.nio.file.Files.list(dir)) {
                        var pgm = files.filter(f -> {
                            String n = f.getFileName().toString().toLowerCase();
                            return n.endsWith(".pgm") || n.endsWith(".pbm") || n.endsWith(".pnm");
                        }).findFirst();
                        if (pgm.isPresent()) return pgm.get().toString();
                    }
                }
            }
        } catch (Exception e) {
            log.warn("本地地图文件查找失败: {}", e.getMessage());
        }
        // 3. 回退：配置的 pgmPath
        String pgm = storageProperties.getPgmPath();
        if (pgm != null && !pgm.isBlank()) return pgm;
        return null;
    }

    private String getYamlPathFromStorage() {
        String activePath = mapManager.activeSnapshot().map(snapshot -> snapshot.yamlPath()).orElse(null);
        if (activePath != null && !activePath.isBlank()) return activePath;
        // 2. 本地目录找 .yaml
        try {
            String metadataPath = storageProperties.getMetadataPath();
            if (metadataPath != null && !metadataPath.isBlank()) {
                java.nio.file.Path dir = java.nio.file.Path.of(metadataPath).getParent();
                if (dir != null && java.nio.file.Files.exists(dir)) {
                    try (var files = java.nio.file.Files.list(dir)) {
                        var yaml = files.filter(f -> {
                            String n = f.getFileName().toString().toLowerCase();
                            return n.endsWith(".yaml") || n.endsWith(".yml");
                        }).filter(f -> !f.getFileName().toString().endsWith(".lxmap"))
                        .findFirst();
                        if (yaml.isPresent()) return yaml.get().toString();
                    }
                }
            }
        } catch (Exception e) { /* */ }
        // 3. 配置
        String yaml = storageProperties.getYamlPath();
        if (yaml != null && !yaml.isBlank()) return yaml;
        return null;
    }

    @Operation(summary = "当前地图完整详情（含路径/区域，前端地图渲染数据源）")
    @GetMapping("/current/detail")
    public Result<MapDetailData> currentDetail() {
        if (!mapManager.isLoaded()) {
            MapDetailData unloaded = new MapDetailData();
            unloaded.setLoaded(false);
            return Result.ok(unloaded);
        }
        MapMetadata metadata = mapManager.activeMetadata().orElseThrow();
        MapDetailData data = new MapDetailData();
        data.setLoaded(true);
        data.setMapName(metadata.getMapName());
        data.setVersion(metadata.getVersionInfo().getVersion());
        data.setFloors(metadata.getFloors().stream().map(floor -> {
            MapDetailData.FloorDetail f = new MapDetailData.FloorDetail();
            f.setFloorId(floor.getFloorId());
            f.setName(floor.getName() == null ? "" : floor.getName());
            f.setWaypoints(floor.getWaypoints().stream().map(wp -> {
                MapDetailData.WaypointDetail w = new MapDetailData.WaypointDetail();
                w.setId(wp.getId());
                w.setName(wp.getName());
                w.setType(wp.getType().wireName());
                w.setX(wp.getX());
                w.setY(wp.getY());
                w.setTheta(wp.getTheta());
                return w;
            }).toList());
            f.setPaths(floor.getPaths().stream().map(p -> {
                MapDetailData.PathDetail item = new MapDetailData.PathDetail();
                item.setId(p.getId());
                item.setFrom(p.getFrom());
                item.setTo(p.getTo());
                item.setWaypoints(p.getWaypoints());
                item.setBidirectional(p.isBidirectional());
                item.setMaxSpeed(p.getMaxSpeed());
                item.setSegments(p.getSegments().stream().map(seg -> {
                    MapDetailData.SegmentDetail s = new MapDetailData.SegmentDetail();
                    s.setSeq(seg.getSeq());
                    s.setFrom(seg.getFrom());
                    s.setTo(seg.getTo());
                    s.setSegmentType(seg.getSegmentType());
                    s.setControlPoints(seg.getControlPoints());
                    s.setBackUp(seg.isBackUp());
                    s.setReverse(seg.isReverse());
                    return s;
                }).toList());
                return item;
            }).toList());
            f.setZones(floor.getZoneConstraints().stream().map(z -> {
                MapDetailData.ZoneDetail item = new MapDetailData.ZoneDetail();
                item.setId(z.getId());
                item.setName(z.getName());
                item.setType(z.getType());
                item.setMaxSpeed(z.getMaxSpeed());
                item.setVertices(z.getVertices());
                return item;
            }).toList());
            return f;
        }).toList());
        return Result.ok(data);
    }

    @Operation(summary = "当前地图点位查询（联调/调试用，支持按楼层与类型过滤）")
    @GetMapping("/current/waypoints")
    public Result<List<MapWaypointRow>> waypoints(
            @Parameter(description = "楼层 ID，默认当前激活楼层")
            @RequestParam(name = "floor_id", required = false) String floorId,
            @Parameter(description = "点位类型过滤，如 charge/parking/workstation")
            @RequestParam(name = "type", required = false) String type) {
        if (!mapManager.isLoaded()) {
            return Result.ok(List.of());
        }
        NavigationGraph graph = mapManager.activeGraph().orElseThrow();
        String targetFloor = floorId != null && !floorId.isBlank() ? floorId
                : graph.source().getFloors().get(0).getFloorId();
        List<com.zioneer.robotscheduler.core.map.WaypointMetadata> waypoints = type == null || type.isBlank()
                ? allWaypoints(graph, targetFloor)
                : graph.waypointsByType(targetFloor, WaypointType.fromWireName(type));
        return Result.ok(waypoints.stream().map(waypoint -> {
            MapWaypointRow row = new MapWaypointRow();
            row.setId(waypoint.getId());
            row.setName(waypoint.getName());
            row.setFloorId(targetFloor);
            row.setX(waypoint.getX());
            row.setY(waypoint.getY());
            row.setTheta(waypoint.getTheta());
            row.setType(waypoint.getType().wireName());
            return row;
        }).toList());
    }

    private List<com.zioneer.robotscheduler.core.map.WaypointMetadata> allWaypoints(NavigationGraph graph,
                                                                                    String floorId) {
        return graph.source().getFloors().stream()
                .filter(floor -> floorId == null || floor.getFloorId().equals(floorId))
                .flatMap(floor -> floor.getWaypoints().stream())
                .toList();
    }

    private String storeAttachment(String mapName, String version, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            return null;
        }
        return attachmentStore.put(mapName, version, file.getOriginalFilename(), file.getBytes());
    }
}
