package io.github.rurulalanana.starter.entity;

/** 跨设备可重复的通道号必须与设备号一起参与查询、去重和名称解析。 */
public record ChannelKey(String deviceId, String channelId) {}
