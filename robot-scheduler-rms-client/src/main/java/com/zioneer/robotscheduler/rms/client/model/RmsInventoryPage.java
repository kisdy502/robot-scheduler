package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 车队清单列表页（/fleets/{fleet}/inventory 的 data）。
 */
@Getter
@Setter
@JsonDeserialize(using = RmsInventoryPage.Deserializer.class)
public class RmsInventoryPage {

    private List<RmsInventoryRobot> robots;

    public RmsInventoryPage() {
    }

    public RmsInventoryPage(List<RmsInventoryRobot> robots) {
        this.robots = robots;
    }

    public static final class Deserializer extends ListPageDeserializer<RmsInventoryPage, RmsInventoryRobot> {

        @Override
        protected RmsInventoryPage create(List<RmsInventoryRobot> items) {
            return new RmsInventoryPage(items);
        }

        @Override
        protected Class<RmsInventoryRobot> itemType() {
            return RmsInventoryRobot.class;
        }

        @Override
        protected String field() {
            return "robots";
        }
    }
}
