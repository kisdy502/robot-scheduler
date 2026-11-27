package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/** 任务历史行（/observability/tasks）。
 *
 * <p>cancellation/detail/inspection_result 为外部载荷镜像（DB jsonb 原样透出），
 * 结构随业务事件变化，保留 Map；其余字段全部定型。</p> */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TaskHistoryRow {

    private String rmfTaskId;
    private String businessTaskId;
    private String robotCode;
    private String category;
    private String status;
    private String message;
    private Map<String, Object> cancellation;
    private Map<String, Object> inspectionResult;
    /** 动作回执（detail.action_receipt 存在时才有该键）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Object actionReceipt;
    private Map<String, Object> detail;
    /** 原始请求报文镜像（t_task_record.payload，存在时才有该键）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> requestPayload;
    private long updatedAt;
}
