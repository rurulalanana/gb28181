package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.gb28181.sip.zlm.Gb28181MediaPlatform;
import io.github.rurulalanana.gb28181.sip.zlm.PlayUrls;
import io.github.rurulalanana.gb28181.sip.zlm.RtpSession;
import io.github.rurulalanana.gb28181.sip.zlm.ZlmMediaServer;
import io.github.rurulalanana.starter.common.TimeFormats;
import io.github.rurulalanana.starter.config.Gb28181Properties;
import io.github.rurulalanana.starter.dto.PageQuery;
import io.github.rurulalanana.starter.entity.GbChannel;
import io.github.rurulalanana.starter.entity.GbStream;
import io.github.rurulalanana.starter.entity.ChannelKey;
import io.github.rurulalanana.starter.vo.StreamListVo;
import io.github.rurulalanana.starter.vo.StreamVo;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** 统一国标会话与厂商流的展示。先筛选和分页，再读设备名、播放地址及原生读者数。 */
@Component
@RequiredArgsConstructor
final class StreamViewAssembler {
    private final Gb28181MediaPlatform platform;
    private final Gb28181Properties props;
    private final DeviceService devices;

    record Entry(ChannelKey key, String app, String stream, Supplier<StreamVo> render) {}

    Entry entry(RtpSession session) {
        return new Entry(new ChannelKey(session.getDeviceId(), session.getChannelId()),
                session.getZlmApp(), session.getStream(), () -> render(session));
    }

    Entry entry(GbStream row) {
        return new Entry(new ChannelKey(row.getDeviceId(), row.getChannelId()),
                row.getApp(), row.getStreamName(), () -> render(row));
    }

    StreamVo describe(Entry entry) {
        return renderPage(List.of(entry), null).get(0);
    }

    StreamListVo page(List<Entry> entries, int start, int limit, String device, String channel, String query) {
        List<Entry> matches = entries.stream()
                .filter(e -> device == null || device.isBlank() || device.equals(e.key().deviceId()))
                .filter(e -> channel == null || channel.isBlank() || channel.equals(e.key().channelId()))
                .toList();
        // 按名称检索时才需要在分页前批量查询候选通道。
        Map<ChannelKey, GbChannel> channels = null;
        if (query != null && !query.isBlank()) {
            String needle = query.trim().toLowerCase(Locale.ROOT);
            var candidates = devices.streamChannels(matches.stream().map(Entry::key).toList());
            matches = matches.stream().filter(e -> {
                GbChannel c = candidates.get(e.key());
                return contains(e.key().channelId(), needle) || (c != null && contains(c.displayName(), needle));
            }).toList();
            channels = candidates;
        }
        List<Entry> page = PageQuery.slice(matches, start, limit);
        var result = new StreamListVo();
        result.setStreamCount(matches.size());
        result.setStreams(renderPage(page, channels));
        return result;
    }

    private List<StreamVo> renderPage(List<Entry> page, Map<ChannelKey, GbChannel> channels) {
        if (page.isEmpty()) return List.of();
        if (channels == null) channels = devices.streamChannels(page.stream().map(Entry::key).toList());
        var owners = devices.channelDevices(page.stream().map(e -> e.key().deviceId()).toList());
        var media = platform.mediaServer();
        var readers = media != null && page.size() > 1 ? media.readerSnapshot() : null;
        List<StreamVo> rows = new ArrayList<>(page.size());
        for (Entry entry : page) {
            StreamVo vo = entry.render().get();
            if (media != null && entry.app() != null && entry.stream() != null) {
                vo.setReaders(readers == null ? media.readerCount(entry.app(), entry.stream())
                        : readers.count(entry.app(), entry.stream()));
            }
            var owner = owners.get(entry.key().deviceId());
            if (owner != null) vo.setDeviceName(owner.displayName());
            GbChannel c = channels.get(entry.key());
            if (c != null) {
                vo.setChannelName(c.displayName());
                vo.setChannelPtzType(c.getPtzType());
            }
            rows.add(vo);
        }
        return rows;
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    static void applyUrls(GbStream row, PlayUrls urls) {
        if (urls == null) return;
        row.setHttpFlv(urls.getHttpFlv());
        row.setWsFlv(urls.getWsFlv());
        row.setHls(urls.getHls());
        row.setWebrtc(urls.getWebrtc());
        row.setRtsp(urls.getRtsp());
        row.setRtmp(urls.getRtmp());
    }

    private static void applyUrls(StreamVo vo, PlayUrls urls) {
        if (urls == null) return;
        vo.setWebrtc(urls.getWebrtc());
        vo.setFlv(urls.getHttpFlv());
        vo.setWsFlv(urls.getWsFlv());
        vo.setHls(urls.getHls());
        vo.setRtsp(urls.getRtsp());
        vo.setRtmp(urls.getRtmp());
    }

    private StreamVo render(RtpSession session) {
        StreamVo vo = new StreamVo();
        PlayUrls urls = platform.mediaServer() == null
                ? null : platform.mediaServer().playUrls(session);
        // streamId 用「设备编码/通道编码」复合标识：通道编码跨设备可重复，
        // 单独返回通道编码会让前端无法区分两台设备的同号通道
        vo.setStreamId(session.getSessionKey());
        vo.setDeviceId(session.getDeviceId());
        vo.setChannelId(session.getChannelId());
        vo.setSmsId(props.getPlatformId());
        vo.setSsrc(session.getSsrc());
        vo.setRtpPort(session.getPort());
        vo.setState(session.getState());
        vo.setTransport(session.getTcpMode() == 1 ? "TCP" : "UDP");
        if (urls != null) {
            applyUrls(vo, urls);
        }
        vo.setStartAt(TimeFormats.ofEpochMilli(session.getCreatedAt()).format(TimeFormats.DISPLAY));
        vo.setDuration(Math.max(0,
                (System.currentTimeMillis() - session.getCreatedAt()) / 1000));
        vo.setCallId(session.getCallId());
        if (session.getMediaUri() != null) {
            vo.setFilePath(session.getMediaUri());
        }
        return vo;
    }

    private StreamVo render(GbStream row) {
        StreamVo vo = new StreamVo();
        vo.setStreamId(row.getStreamKey());
        vo.setDeviceId(row.getDeviceId());
        vo.setChannelId(row.getChannelId());
        vo.setSmsId(props.getPlatformId());
        vo.setState(row.getState());
        vo.setTransport(row.getTransport());
        ZlmMediaServer media = platform.mediaServer();
        if (media != null && row.getApp() != null && row.getStreamName() != null) {
            PlayUrls urls = media.playUrls(row.getApp(), row.getStreamName());
            applyUrls(vo, urls);
        }
        if (row.getStartTime() != null) {
            vo.setStartAt(TimeFormats.toDisplay(row.getStartTime()));
            vo.setDuration(Math.max(0,
                    java.time.Duration.between(row.getStartTime(),
                            java.time.LocalDateTime.now()).getSeconds()));
        }
        return vo;
    }
}
