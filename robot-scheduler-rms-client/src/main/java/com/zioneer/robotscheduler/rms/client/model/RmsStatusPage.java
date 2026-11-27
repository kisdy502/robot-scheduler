package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 车队状态帧列表页（/fleets/{fleet}/status 的 data）。
 */
@Getter
@Setter
@JsonDeserialize(using = RmsStatusPage.Deserializer.class)
public class RmsStatusPage {

    private List<RmsRobotStatus> robots;

    public RmsStatusPage() {
    }

    public RmsStatusPage(List<RmsRobotStatus> robots) {
        this.robots = robots;
    }

    public static final class Deserializer extends ListPageDeserializer<RmsStatusPage, RmsRobotStatus> {

        @Override
        protected RmsStatusPage create(List<RmsRobotStatus> items) {
            return new RmsStatusPage(items);
        }

        @Override
        protected Class<RmsRobotStatus> itemType() {
            return RmsRobotStatus.class;
        }

        @Override
        protected String field() {
            return "robots";
        }
    }
}
