package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 任务列表（/scheduler/rmf/tasks）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TaskListData {

    private List<TaskListItem> tasks;
    private int count;
    private int total;
    private boolean executionFinalIncluded;

    /** 单条任务行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class TaskListItem {
        private String rmfTaskId;
        private String businessTaskId;
        private String robotCode;
        private String category;
        private String taskStatus;
        private boolean executionFinal;
        private String message;
        private long updatedAt;
        /** verbose=true 时才有该键。 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Raw raw;
    }

    /** verbose 时的 raw 镜像。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Raw {
        private TaskStateData taskState;
    }
}
