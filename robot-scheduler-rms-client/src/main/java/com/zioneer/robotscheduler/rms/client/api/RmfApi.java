package com.zioneer.robotscheduler.rms.client.api;

import com.zioneer.robotscheduler.rms.client.model.RmsAdminRobotPage;
import com.zioneer.robotscheduler.rms.client.model.RmsCommandBody;
import com.zioneer.robotscheduler.rms.client.model.RmsEnvelope;
import com.zioneer.robotscheduler.rms.client.model.RmsInventoryPage;
import com.zioneer.robotscheduler.rms.client.model.RmsStatusPage;
import com.zioneer.robotscheduler.rms.client.model.request.CommandExtrasRequest;
import com.zioneer.robotscheduler.rms.client.model.request.NavigateRequest;
import com.zioneer.robotscheduler.rms.client.model.request.StartActivityRequest;
import com.zioneer.robotscheduler.rms.client.model.request.StopRequest;
import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.GET;
import retrofit2.http.POST;
import retrofit2.http.Path;
import retrofit2.http.Query;

/**
 * RMS Retrofit 服务接口（对齐原 fleet adapter 的 RobotAPI 8 端点契约）。
 *
 * <p>相对路径基于 baseUrl（尾斜杠归一由客户端构造完成）；robot_name 为 null 时
 * Retrofit 自动省略该查询参数（对齐旧 uriBuilder 条件拼参语义）。</p>
 */
public interface RmfApi {

    @GET("api/v1/robot-management/rmf/fleets/{fleet}/inventory")
    Call<RmsEnvelope<RmsInventoryPage>> inventory(@Path("fleet") String fleet);

    @GET("api/v1/robot-management/rmf/fleets/{fleet}/status")
    Call<RmsEnvelope<RmsStatusPage>> fleetStatus(@Path("fleet") String fleet,
                                                 @Query("robot_name") String robotName);

    @GET("api/v1/robot-management/robots")
    Call<RmsEnvelope<RmsAdminRobotPage>> adminRobots(@Query("page_num") int pageNum,
                                                     @Query("page_size") int pageSize);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/completions/{completionId}/ack")
    Call<Void> ackCompletion(@Path("robotCode") String robotCode, @Path("completionId") String completionId);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/navigate")
    Call<RmsEnvelope<RmsCommandBody>> navigate(@Path("robotCode") String robotCode,
                                               @Body NavigateRequest body);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/start-activity")
    Call<RmsEnvelope<RmsCommandBody>> startActivity(@Path("robotCode") String robotCode,
                                                    @Body StartActivityRequest body);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/stop")
    Call<RmsEnvelope<RmsCommandBody>> stop(@Path("robotCode") String robotCode, @Body StopRequest body);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/pause-task")
    Call<RmsEnvelope<RmsCommandBody>> pauseTask(@Path("robotCode") String robotCode,
                                                @Body CommandExtrasRequest body);

    @POST("api/v1/robot-management/rmf/robots/{robotCode}/resume-task")
    Call<RmsEnvelope<RmsCommandBody>> resumeTask(@Path("robotCode") String robotCode,
                                                 @Body CommandExtrasRequest body);
}
