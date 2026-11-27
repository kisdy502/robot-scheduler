package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/** 内核任务状态镜像（raw.task_state 结构，对齐旧栈 task_state json）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TaskStateData {

    private BookingRef booking;
    private String status;
    private String category;
    /** 事件附加信息（自动分配评分等），有值才有该键。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> detail;
    /** 取消标记，有值才有该键。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> cancellation;
    /** 指派信息，有值才有该键。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Assignee assignedTo;
    private long updatedAt;

    @Getter
    @Setter
    @AllArgsConstructor
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class BookingRef {
        private String id;
    }

    @Getter
    @Setter
    @AllArgsConstructor
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Assignee {
        private String name;
        private String group;
    }
}
