package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 当前地图地理信息（SLAM yaml 解析结果，前端定位底图用；未加载时仅 loaded=false）。 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapGeoData {

    private Boolean loaded;
    private Double resolution;
    private Integer width;
    private Integer height;
    private Double originX;
    private Double originY;
}
