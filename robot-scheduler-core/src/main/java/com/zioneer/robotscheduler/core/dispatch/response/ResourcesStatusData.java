package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 资源总览（/resources/status）：场景资源状态 + local_path（扁平结构，继承展开）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ResourcesStatusData extends SceneResourceStatusData {

    private String localPath;
}
