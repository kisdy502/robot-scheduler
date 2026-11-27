package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 管理接口机器人清单页（/api/v1/robot-management/robots 的 data：{list:[...]}）。
 * robot_name 真实名、current_map_code（SLAM 地图标识）只在此接口可见。
 */
@Getter
@Setter
@JsonDeserialize(using = RmsAdminRobotPage.Deserializer.class)
public class RmsAdminRobotPage {

    private List<RmsAdminRobot> list;

    public RmsAdminRobotPage() {
    }

    public RmsAdminRobotPage(List<RmsAdminRobot> list) {
        this.list = list;
    }

    public static final class Deserializer extends ListPageDeserializer<RmsAdminRobotPage, RmsAdminRobot> {

        @Override
        protected RmsAdminRobotPage create(List<RmsAdminRobot> items) {
            return new RmsAdminRobotPage(items);
        }

        @Override
        protected Class<RmsAdminRobot> itemType() {
            return RmsAdminRobot.class;
        }

        @Override
        protected String field() {
            return "list";
        }
    }

    /** 管理清单条目（静态档案字段 + robot_status 报文快照）。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RmsAdminRobot {

        private String robotCode;

        private String robotName;

        private String currentMapCode;

        private String currentMapName;

        private RobotStatusSnapshot robotStatus;
    }

    /** robot_status 快照（本客户端只消费 battery[0].is_charging）。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RobotStatusSnapshot {

        private List<BatterySnapshot> battery = List.of();
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BatterySnapshot {

        private Boolean isCharging;
    }
}
