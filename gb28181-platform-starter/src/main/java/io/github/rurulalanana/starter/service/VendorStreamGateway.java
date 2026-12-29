package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.deviceaccess.DeviceContext;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import io.github.rurulalanana.deviceaccess.DeviceMediaProvider;
import io.github.rurulalanana.gb28181.sip.zlm.Gb28181MediaPlatform;
import io.github.rurulalanana.gb28181.sip.zlm.MediaType;
import io.github.rurulalanana.gb28181.sip.zlm.RecordItem;
import io.github.rurulalanana.gb28181.sip.zlm.RtpSessionManager;
import io.github.rurulalanana.gb28181.sip.zlm.ZlmMediaServer;
import io.github.rurulalanana.starter.common.BizException;
import io.github.rurulalanana.starter.common.TimeFormats;
import io.github.rurulalanana.starter.entity.GbDevice;
import io.github.rurulalanana.starter.entity.GbStream;
import io.github.rurulalanana.starter.mapper.GbStreamMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Objects;

/** 将厂商主动发布和 RTSP 代理适配为统一的流记录。原生资源始终由创建它的实现释放。 */
@Component
@RequiredArgsConstructor
final class VendorStreamGateway {
    static final String SDK = "SDK";
    private final Gb28181MediaPlatform platform;
    private final DeviceMediaRegistry providers;
    private final DeviceAccessRegistry access;
    private final GbStreamMapper mapper;

    GbStream live(String device, String channel, DeviceKind kind, int streamNumber) {
        var provider = providers.require(kind);
        if (!provider.available(device)) {
            throw BizException.badRequest("设备当前不可取流（无活跃会话）：" + device);
        }
        var media = requireMedia();
        boolean alreadyRunning = provider.running(device, channel);
        DeviceMediaProvider.StreamHandle handle;
        try {
            handle = provider.start(device, channel, streamNumber);
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw BizException.badRequest(e.getMessage() == null ? "设备取流失败" : e.getMessage());
        }
        return register(media, device, channel, MediaType.REALTIME, handle, () -> {
            if (!alreadyRunning) provider.stop(device, channel);
        });
    }

    boolean running(DeviceKind kind, String device, String channel) {
        var provider = providers.find(kind);
        return provider != null && provider.running(device, channel);
    }

    void stopLive(DeviceKind kind, String device, String channel) {
        var provider = providers.find(kind);
        if (provider != null) provider.stop(device, channel);
        else if (platform.mediaServer() != null && platform.mediaServer().hasProxy(device, channel)) {
            stopProxy(platform.mediaServer(), device, channel);
        }
    }

    GbStream playback(GbDevice device, String channel, RecordItem item) {
        if (item == null || item.getStartTime() == null || item.getEndTime() == null
                || !item.getStartTime().before(item.getEndTime())) {
            throw BizException.badRequest("回放需要有效的录像段起止时间");
        }
        String deviceId = device.getDeviceId();
        var provider = access.provider(DeviceKind.of(device.getSource()))
                .orElseThrow(() -> BizException.badRequest("当前接入方式不支持代理回放"));
        String url = provider.playbackStreamUri(context(device), channel,
                TimeFormats.toDisplay(TimeFormats.of(item.getStartTime())),
                TimeFormats.toDisplay(TimeFormats.of(item.getEndTime())));
        if (url == null || url.isBlank()) {
            throw BizException.badRequest("设备未提供回放地址，请检查时间与通道号");
        }
        var media = requireMedia();
        String key = RtpSessionManager.sessionKey(deviceId, channel, MediaType.PLAYBACK);
        String stream = key.substring(deviceId.length() + 1);
        if (!media.startProxy(deviceId, stream, url, false)) {
            throw BizException.badRequest("媒体服务拉取回放流失败，请检查设备 RTSP 设置");
        }
        return register(media, deviceId, channel, MediaType.PLAYBACK,
                new DeviceMediaProvider.StreamHandle(deviceId, stream, "TCP"),
                () -> stopProxy(media, deviceId, stream));
    }

    static DeviceContext context(GbDevice device) {
        DeviceContext ctx = new DeviceContext(
                device.getDeviceId(), device.getRemoteIp(),
                device.getRemotePort() == null ? 0 : device.getRemotePort(),
                device.getUsername(), device.getPassword(),
                device.getChannelCount() == null ? 0 : device.getChannelCount());
        if (!ctx.connectable()) {
            throw BizException.badRequest("设备连接信息不完整（host/port/账号）：" + device.getDeviceId());
        }
        return ctx;
    }

    /** 不能仅凭 _playback 后缀关闭媒体源，还要核对数据库归属和本进程的代理句柄。 */
    boolean ownsPlayback(GbStream row) {
        var media = platform.mediaServer();
        return row != null && media != null && GbStream.TYPE_PLAYBACK.equals(row.getStreamType())
                && !GbStream.STATE_CLOSED.equals(row.getState()) && row.getDeviceId() != null
                && row.getChannelId() != null && row.getDeviceId().equals(row.getApp())
                && Objects.equals(row.getStreamKey(), RtpSessionManager.sessionKey(
                        row.getDeviceId(), row.getChannelId(), MediaType.PLAYBACK))
                && row.getStreamKey().equals(row.getApp() + "/" + row.getStreamName())
                && media.hasProxy(row.getApp(), row.getStreamName());
    }

    boolean stopPlayback(GbStream row) {
        if (!ownsPlayback(row)) return false;
        stopProxy(platform.mediaServer(), row.getApp(), row.getStreamName());
        mapper.transition(row.getStreamKey(), row.getStartTime(), GbStream.STATE_CLOSED);
        return true;
    }

    private static void stopProxy(ZlmMediaServer media, String app, String stream) {
        media.stopProxy(app, stream);
        media.closeMediaSource(app, stream);
    }

    private ZlmMediaServer requireMedia() {
        var media = platform.mediaServer();
        if (media == null) throw BizException.badRequest("媒体服务未启动");
        return media;
    }

    private GbStream register(ZlmMediaServer media, String device, String channel, MediaType type,
                              DeviceMediaProvider.StreamHandle handle, Runnable rollback) {
        try {
            var row = new GbStream();
            row.setStreamKey(RtpSessionManager.sessionKey(device, channel, type));
            row.setDeviceId(device);
            row.setChannelId(channel);
            row.setStreamType(type.historical() ? GbStream.TYPE_PLAYBACK : GbStream.TYPE_LIVE);
            row.setStreamName(handle.stream());
            row.setApp(handle.app());
            row.setTransport(handle.transport());
            row.setState(selfPublished(handle.transport()) ? GbStream.STATE_ONLINE : GbStream.STATE_NEGOTIATING);
            row.setStartTime(LocalDateTime.now());
            row.setUpdateTime(row.getStartTime());
            StreamViewAssembler.applyUrls(row, media.playUrls(handle.app(), handle.stream()));
            if (mapper.register(row) == 0) throw new IllegalStateException("流记录已被更新");
            return row;
        } catch (RuntimeException | LinkageError failure) {
            try {
                rollback.run();
            } catch (RuntimeException | LinkageError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    static boolean selfPublished(String transport) {
        return SDK.equalsIgnoreCase(transport) || "ISUP".equalsIgnoreCase(transport);
    }
}
