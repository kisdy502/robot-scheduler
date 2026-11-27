package com.zioneer.robotscheduler.core.fleet;

/**
 * 机器人位姿（SLAM map 坐标系，米制/弧度）。
 */
public record RobotPose(double x, double y, double yaw) {
}
