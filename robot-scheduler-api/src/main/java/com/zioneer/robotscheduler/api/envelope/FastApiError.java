package com.zioneer.robotscheduler.api.envelope;

/**
 * 对外调度端点错误信封（FastAPI 风格）：HTTP 状态码 + {"detail": "..."}。
 * 旧栈契约，上层 taskflow 依赖该格式做分支处理，字段名不可改。
 */
public record FastApiError(String detail) {
}
