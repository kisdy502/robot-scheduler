package com.zioneer.robotscheduler.rms.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zioneer.robotscheduler.rms.client.model.RmsInventoryRobot;
import com.zioneer.robotscheduler.rms.client.model.RmsRobotStatus;
import com.zioneer.robotscheduler.rms.config.RobotManagementProperties;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 查询接口 wire 契约（信封 + 列表页双形态解析）。
 * 覆盖 fetchStatus / fetchInventory / fetchRobotNameMap / fetchRobotProfiles 的完整 Retrofit 链路——
 * 历史盲区：改造后信封内嵌套泛型从未被单测覆盖，ListPageDeserializer 的子 parser 误用曾导致
 * "Unexpected end-of-input"（readValue 不推进初始 token，内存树被当空流）。
 */
class PageEnvelopeWireTest {

    private static HttpServer serve(String path, String json, AtomicReference<String> seenQuery) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try {
                if (seenQuery != null) seenQuery.set(exchange.getRequestURI().getQuery());
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static HttpRobotManagementClient client(HttpServer server) {
        RobotManagementProperties properties = new RobotManagementProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        return new HttpRobotManagementClient(properties, new ObjectMapper());
    }

    @Test
    void fetchStatus_parsesEnvelopeWithNestedRobotsAndReceipts() throws Exception {
        String json = "{\"status\":0,\"msg\":\"success\",\"data\":{\"robots\":[{"
                + "\"robot_code\":\"R001\",\"robot_name\":\"R001\",\"map_name\":\"L1\","
                + "\"position\":{\"x\":5,\"y\":2,\"yaw\":0.5},\"battery\":80,"
                + "\"completed_commands\":[{\"id\":\"c1\",\"status\":\"COMPLETED\",\"cmd_id\":\"7\"}],"
                + "\"last_completed_request\":7}]}}";
        AtomicReference<String> query = new AtomicReference<>();
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/status", json, query);
        try {
            List<RmsRobotStatus> robots = client(server).fetchStatus("F1", null);
            assertThat(robots).hasSize(1);
            assertThat(robots.get(0).getRobotCode()).isEqualTo("R001");
            assertThat(robots.get(0).getX()).isEqualTo(5.0);
            assertThat(robots.get(0).getYaw()).isEqualTo(0.5);
            assertThat(robots.get(0).getBattery()).isEqualTo(80.0);
            assertThat(robots.get(0).getCompletedCommands()).hasSize(1);
            assertThat(query.get()).isNull();   // robot_name 为空时省略查询参数
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchStatus_withRobotName_passesQueryParameter() throws Exception {
        String json = "{\"data\":{\"robots\":[]}}";
        AtomicReference<String> query = new AtomicReference<>();
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/status", json, query);
        try {
            assertThat(client(server).fetchStatus("F1", "R001")).isEmpty();
            assertThat(query.get()).isEqualTo("robot_name=R001");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchInventory_parsesBareArrayForm() throws Exception {
        // 双兼容另一形态：data 直接是数组（无 robots 包裹）
        String json = "{\"status\":0,\"data\":[{\"robot_code\":\"R001\","
                + "\"position\":{\"x\":1,\"y\":2,\"yaw\":0},\"battery\":90}]}";
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/inventory", json, null);
        try {
            List<RmsInventoryRobot> robots = client(server).fetchInventory("F1");
            assertThat(robots).hasSize(1);
            assertThat(robots.get(0).getRobotCode()).isEqualTo("R001");
            assertThat(robots.get(0).getX()).isEqualTo(1.0);
            assertThat(robots.get(0).getBattery()).isEqualTo(90.0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchRobotProfiles_parsesAdminListWithBatteryCharging() throws Exception {
        String json = "{\"status\":0,\"data\":{\"list\":["
                + "{\"robot_code\":\"R001\",\"robot_name\":\"机器人一\",\"current_map_code\":\"map1120GTR\","
                + "\"robot_status\":{\"battery\":[{\"soc\":100,\"is_charging\":true}]}},"
                + "{\"robot_code\":\"R002\",\"robot_name\":\"机器人二\",\"current_map_name\":\"mapB\","
                + "\"robot_status\":{\"battery\":[{\"soc\":10,\"is_charging\":false}]}"
                + "}],\"total\":2,\"page_num\":1,\"page_size\":200}}";
        HttpServer server = serve("/api/v1/robot-management/robots", json, null);
        try {
            RobotManagementClient c = client(server);
            Map<String, RobotManagementClient.RobotProfile> profiles = c.fetchRobotProfiles();
            assertThat(profiles).hasSize(2);
            assertThat(profiles.get("R001").mapCode()).isEqualTo("map1120GTR");
            assertThat(profiles.get("R001").bodyCharging()).isEqualTo(Boolean.TRUE);
            assertThat(profiles.get("R002").mapCode()).isEqualTo("mapB");
            assertThat(profiles.get("R002").bodyCharging()).isEqualTo(Boolean.FALSE);
            Map<String, String> names = c.fetchRobotNameMap();
            assertThat(names).containsEntry("R001", "机器人一");
            assertThat(c.fetchRobotMapCodeMap()).containsEntry("R002", "mapB");
        } finally {
            server.stop(0);
        }
    }

    // RMS 过载风暴实测形态：HTTP 200 + {"status":15000,"msg":"服务器内部错误","data":null}。
    // 必须按不可用抛出（镜像保持上一帧），误判空车队会让全队假离线、连锁杀任务
    @Test
    void fetchStatus_envelopeError_throwsUnavailableInsteadOfEmptyList() throws Exception {
        String json = "{\"status\":15000,\"msg\":\"服务器内部错误\",\"data\":null}";
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/status", json, null);
        try {
            assertThatThrownBy(() -> client(server).fetchStatus("F1", null))
                    .isInstanceOf(RmsUnavailableException.class)
                    .hasMessageContaining("15000");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchInventory_envelopeError_throwsUnavailable() throws Exception {
        String json = "{\"status\":15000,\"msg\":\"服务器内部错误\",\"data\":null}";
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/inventory", json, null);
        try {
            assertThatThrownBy(() -> client(server).fetchInventory("F1"))
                    .isInstanceOf(RmsUnavailableException.class)
                    .hasMessageContaining("15000");
        } finally {
            server.stop(0);
        }
    }

    // 裸 data 兼容形态（无 status 字段）不受信封校验影响
    @Test
    void fetchStatus_bareDataForm_withoutStatusStillParses() throws Exception {
        String json = "{\"data\":{\"robots\":[]}}";
        HttpServer server = serve("/api/v1/robot-management/rmf/fleets/F1/status", json, null);
        try {
            assertThat(client(server).fetchStatus("F1", null)).isEmpty();
        } finally {
            server.stop(0);
        }
    }
}
