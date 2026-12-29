package io.github.rurulalanana.starter.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.rurulalanana.gb28181.sip.zlm.Gb28181MediaPlatform;
import io.github.rurulalanana.gb28181.sip.zlm.Gb28181MediaService;
import io.github.rurulalanana.gb28181.sip.zlm.MediaType;
import io.github.rurulalanana.gb28181.sip.zlm.PlayUrls;
import io.github.rurulalanana.gb28181.sip.zlm.RecordItem;
import io.github.rurulalanana.gb28181.sip.zlm.RtpSession;
import io.github.rurulalanana.gb28181.sip.zlm.RtpSessionManager;
import io.github.rurulalanana.gb28181.sip.zlm.ZlmMediaServer;
import io.github.rurulalanana.starter.common.BizException;
import io.github.rurulalanana.starter.common.StreamIndex;
import io.github.rurulalanana.starter.common.TimeFormats;
import io.github.rurulalanana.starter.dto.PageQuery;
import io.github.rurulalanana.starter.dto.DeviceRef;
import io.github.rurulalanana.starter.entity.GbChannel;
import io.github.rurulalanana.starter.entity.GbDevice;
import io.github.rurulalanana.starter.entity.GbStream;
import io.github.rurulalanana.starter.mapper.GbStreamMapper;
import io.github.rurulalanana.starter.vo.StreamListVo;
import io.github.rurulalanana.starter.vo.StreamVo;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 直播流与回放流的生命周期管理：把 ZLM 的 {@link RtpSession} 与 {@code gb_stream} 表双向同步。
 * 点播 / 回放时落库（{@code NEGOTIATING}），流上线置 {@code ONLINE}，停止 / BYE / 流下线置 {@code CLOSED}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StreamService {

    private final Gb28181MediaPlatform platform;
    private final StreamViewAssembler views;
    private final GbStreamMapper streamMapper;
    private final DeviceService deviceService;
    private final SipRegistryHealer registryHealer;

    private final ChannelLocks liveLocks = new ChannelLocks();
    private final PlaybackCoordinator playback;

    private final VendorStreamGateway vendors;

    /** 常开判定（录像中 / on_demand=false / 正在视觉检测），与厂商取流回收共用。 */
    private final StreamKeepAlive streamKeepAlive;

    // ==================== 点播 ====================

    /**
     * 开始实时直播（标准 9.2）。
     *
     * @param deviceId  设备编码（SIP 目标）
     * @param channelId 通道编码（= ZLM 流名）；{@code null} 或与设备编码相同表示设备自身
     */
    public GbStream startLive(String deviceId, String channelId) {
        return startLive(deviceId, channelId, null);
    }

    /**
     * 平台主动点播。
     *
     * @param streamNumber 点播码流编号，单端口下不占用 SSRC 序号；
     *                     {@code null} 表示按设备配置的码流索引取值
     */
    public GbStream startLive(String deviceId, String channelId, Integer streamNumber) {
        String channel = DeviceRef.channelOf(deviceId, channelId);

        return liveLocks.with(deviceId + "/" + channel, () -> startLiveLocked(deviceId, channel, streamNumber));
    }

    private GbStream startLiveLocked(String deviceId, String channel, Integer streamNumber) {
        GbDevice device = deviceService.findDevice(deviceId);
        DeviceKind kind = device == null ? DeviceKind.GB28181 : DeviceKind.of(device.getSource());
        int resolvedStreamNumber = StreamIndex.resolve(device == null ? null : device.getStreamIndex(),
                streamNumber, kind != DeviceKind.GB28181);
        if (kind != DeviceKind.GB28181) {
            requireChannelOnline(deviceId, channel);
            GbStream stream = vendors.live(deviceId, channel, kind, resolvedStreamNumber);
            deviceService.setChannelStream(deviceId, channel, stream.getStreamKey());
            return stream;
        }
        RtpSession existing = platform.sessionManager().getByChannel(deviceId, channel);
        boolean switching = existing != null && existing.getStreamNumber() != resolvedStreamNumber;
        if (!switching && isReusable(existing)) {
            // 已有点播：直接复用，避免重复 INVITE 造成设备侧抖动
            return toStream(existing, GbStream.TYPE_LIVE);
        }
        GbChannel ch = requireChannelOnline(deviceId, channel);
        // 无活会话但设备侧可能仍在推上一轮的流（下级平台收 BYE 不停止）。
        // 此时直接发 INVITE 会让设备为同一通道开第二路推流 —— 实测 LiveGBS 每路约 3 Mbps，
        // 多点几次就攒成多路。先把已在推的那路认领回来。
        RtpSession adopted = switching || resolvedStreamNumber >= 0 ? null
                : platform.sessionManager().reclaimOrphanForChannel(deviceId, channel);
        if (adopted != null) {
            GbStream stream = toStream(adopted, GbStream.TYPE_LIVE);
            save(stream);
            deviceService.setChannelStream(deviceId, channel, stream.getStreamKey());
            return stream;
        }
        // 平台重启后 SIP 注册表为空（纯内存），设备要到下次心跳才自愈，
        // 空窗内点播会报「设备未注册或会话已失效」；按库里地址先补一次。
        healRegistryIfNeeded(ch);
        RtpSession session = platform.mediaService().play(deviceId, channel, resolvedStreamNumber);
        GbStream stream = toStream(session, GbStream.TYPE_LIVE);
        save(stream);
        deviceService.setChannelStream(deviceId, channel, stream.getStreamKey());
        return stream;
    }

    private GbChannel requireChannelOnline(String deviceId, String channel) {
        GbChannel ch = deviceService.findChannel(deviceId, channel);
        if (ch != null && !ch.isOnline()) throw BizException.badRequest("通道不在线：" + channel);
        return ch;
    }

    /**
     * 判定设备的接入方式。
     *
     * <p>查不到设备记录时按国标处理：历史上所有设备都是国标，
     * 未知值一律保守归类（与 {@code DeviceKind.of} 的默认值一致）。
     */
    private DeviceKind kindOf(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return DeviceKind.GB28181;
        }
        GbDevice d = deviceService.findDevice(deviceId);
        return d == null ? DeviceKind.GB28181 : DeviceKind.of(d.getSource());
    }

    /**
     * 既有会话能否直接复用给新的点播请求，三条缺一不可：
     * 类型必须是直播（键上可能残留历史会话，实测复用后返回的 {@code filePath} 指向录像文件）；
     * 状态不能是 CLOSED；流必须真的在推（流下线只置 NEGOTIATING 不置 CLOSED，
     * 复用会拿到播不出画面的死会话，需问 ZLM 是否真的在收 RTP）。
     */
    private boolean isReusable(RtpSession session) {
        if (session == null || RtpSession.CLOSED.equals(session.getState())) {
            return false;
        }
        if (session.getType() != null && session.getType() != MediaType.REALTIME) {
            return false;
        }
        // 已 ONLINE 说明 ZLM 已解出轨道，可直接复用；NEGOTIATING 需实测是否有流
        if (RtpSession.NEGOTIATING.equals(session.getState())
                && System.currentTimeMillis() - session.getCreatedAt() < 5_000L) return true;
        if (RtpSession.ONLINE.equals(session.getState())) {
            return true;
        }
        var media = platform.mediaServer();
        return media != null && media.isRtpReceiving(session.getZlmApp(), session.getStream());
    }

    /**
     * 取该通道当前的实时会话（没有则返回 {@code null}），供云端录像保活判断是否需再点播。
     *
     * @return 会话；不存在或已 CLOSED 时返回 {@code null}
     */
    public RtpSession liveSession(String deviceId, String channelId) {
        String channel = DeviceRef.channelOf(deviceId, channelId);
        RtpSession s = platform.sessionManager().getByChannel(deviceId, channel);
        return s == null || RtpSession.CLOSED.equals(s.getState()) ? null : s;
    }

    /**
     * 开始实时直播（设备直连：设备编码即通道编码）。下挂子通道请用 {@link #startLive(String, String)}。
     */
    public GbStream startLive(String deviceId) {
        return startLive(deviceId, deviceId);
    }

    /** 注册表缺该通道所属设备时，按数据库记录重建会话。 */
    private void healRegistryIfNeeded(GbChannel channel) {
        if (channel == null || channel.getDeviceId() == null) {
            return;
        }
        try {
            GbDevice device = deviceService.findDevice(channel.getDeviceId());
            if (device == null) {
                return;
            }
            registryHealer.healFromDb(device.getDeviceId(), device.getRemoteIp(),
                    device.getRemotePort(), device.getTransport());
        } catch (Exception e) {
            log.warn("点播前注册表自愈失败（不阻断点播）: {}", e.getMessage());
        }
    }

    /**
     * 开始历史回放（标准 9.8）。
     * 必须与直播隔离：两者会话键与 ZLM 流名都带 {@code _playback} 后缀，否则回放会走
     * {@code open()} 的「先关闭旧会话」分支把正在看的直播踢掉（实测日志：
     * {@code 已有会话，先关闭旧会话: type=REALTIME, state=ONLINE} 后画面直接中断）。
     * 同一通道重复回放复用已在播的会话，避免重复 INVITE 造成设备抖动与重复推流。
     */
    public GbStream startPlayback(String deviceId, String channelId, RecordItem item) {
        return startPlayback(deviceId, channelId, item, 1);
    }

    /**
     * 开始历史回放，可指定下载倍速。
     * 倍速走回放：标准 9.9 的 {@code s=Download} 设备支持度很差，本平台下载复用回放链路 + 本地录制，
     * 而 9.9.1 b) 规定倍速由 SDP 的 {@code a=downloadspeed:N} 携带，与 {@code s=} 无关。
     * 倍速大于 1 时不能复用会话：推流速率由上一次 INVITE 的 SDP 决定，
     * 复用会让 8 倍速静默退化成 1 倍速。
     *
     * @param downloadSpeed 倍速档位（设备 {@code Info/DownloadSpeed} 声明的值）；{@code 1} 表示实时速度
     */
    public GbStream startPlayback(String deviceId, String channelId, RecordItem item,
                                  int downloadSpeed) {
        return startPlayback(deviceId, channelId, item, downloadSpeed, false);
    }

    /**
     * 开始历史回放 / 下载。
     *
     * @param asDownload {@code true} 时按标准 9.9 用下载会话（{@code s=Download}）发起，
     *                   这是<b>倍速唯一普遍生效</b>的方式；普通回放保持 {@code s=Playback}
     */
    public GbStream startPlayback(String deviceId, String channelId, RecordItem item,
                                  int downloadSpeed, boolean asDownload) {
        String channel = DeviceRef.channelOf(deviceId, channelId);

        /*
         * SDK 直连设备（大华等）的回放同样是「让 ZLM 去拉」而不是「让设备推」。
         * 不在这里分流的话会一路走到 platform.mediaService().playback(...)，
         * 在国标编码校验处抛「非法的 20 位设备编码」——
         * 与实时点播踩的是同一个坑，只是回放这条更晚才发现。
         */
        String key = RtpSessionManager.sessionKey(deviceId, channel, MediaType.PLAYBACK);
        return playback.with(key, () -> startPlaybackLocked(deviceId, channel, item, downloadSpeed, asDownload, key));
    }

    private GbStream startPlaybackLocked(String deviceId, String channel, RecordItem item,
                                         int downloadSpeed, boolean asDownload, String key) {
        if (isDownloadLocked(key)) throw BizException.badRequest("该通道正在后台下载，请等下载完成或先取消");
        GbDevice device = deviceService.findDevice(deviceId);
        if (device != null && DeviceKind.of(device.getSource()) != DeviceKind.GB28181) {
            return vendors.playback(device, channel, item);
        }

        RtpSession existing = platform.sessionManager()
                .getByChannel(deviceId, channel, MediaType.PLAYBACK);
        if (existing != null && !RtpSession.CLOSED.equals(existing.getState())) {
            /*
             * 判断「是不是同一段录像」必须比较会话身份（mediaUri）而非 filePath：
             * 大量设备（实测 LiveGBS、多数国产摄像机）不提供 FilePath，只按时间段管理录像。
             * 无条件复用会让点不同时间段都命中同一个卡在 NEGOTIATING 的会话，界面「换时间点播毫无反应」。
             */
            String want = recordIdentity(item);
            String have = existing.getMediaUri();
            boolean same = want != null && want.equals(have);
            /*
             * 只有正在推流的会话才值得复用：设备停推后会话仍在（状态 OFFLINE），但 ZLM 媒体源已被摘除，
             * 复用这个僵尸会话会让播放器永远拿不到数据。
             * 典型触发：暂停超过 ZLM 的 RTP 超时（{@code RtpProcess timeout}，约 15~20 秒）后再点继续。
             */
            if (same && downloadSpeed <= 1 && RtpSession.ONLINE.equals(existing.getState())) {
                return toStream(existing, GbStream.TYPE_PLAYBACK);
            }
            /*
             * 走到这里只剩两种意图：换一段录像，或同一段要求更高倍速，两者都必须销毁旧会话，
             * 所以下载锁检查放在共同入口 —— 提速那条路同样会 stop 掉下载中的会话。
             * 键必须取自 {@code existing.getSessionKey()} 而不是自己拼：真实规则在
             * {@code RtpSessionManager#sessionKey}（编码缺失时 app/stream 会互相回退），
             * 拼错的锁永远锁不住，比没有锁更糟。
             */
            if (same) {
                log.info("回放需提速到 {}x，重建会话: {} {}", downloadSpeed, deviceId, channel);
            } else {
                /*
                 * 请求的是另一段录像 → 显式停掉旧会话。
                 * 不显式停会让 {@code sessionManager.open} 用新会话顶掉旧的，
                 * 旧会话对应的媒体源与录制随之重置，正在跑的下载只得到开头几十秒（实测）。
                 */
                log.info("回放切换录像段，关闭旧会话: {} {} → {}", deviceId, channel, want);
            }
            stop(deviceId, channel, MediaType.PLAYBACK);
        }
        RtpSession session = platform.mediaService()
                .playback(deviceId, channel, item, downloadSpeed, asDownload);
        GbStream stream = toStream(session, GbStream.TYPE_PLAYBACK);
        save(stream);
        return stream;
    }

    /**
     * 各会话「最近一次确认有观众」的时刻（毫秒）。
     * {@code readerCount()} 是瞬时值：播放器重连的几百毫秒间隙、SourceBuffer 写入阻塞、
     * ZLM 多协议源瞬时不一致都会读到 0，只看一次采样就会把正在看的流关掉（前端反复重连、重新缓冲）。
     * 因此只在读者数 &gt; 0 时记时间戳，连续 {@code grace} 毫秒都看不到观众才关。
     */
    private final java.util.Map<String, Long> lastViewerAt = new java.util.concurrent.ConcurrentHashMap<>();

    /** 忘记某会话的观看记录（会话关闭/重建时调用）。 */
    public void forgetViewers(String sessionKey) {
        if (sessionKey != null) {
            lastViewerAt.remove(sessionKey);
        }
    }

    /** 该会话是否正被下载占用。 */
    public boolean isDownloadLocked(String sessionKey) {
        return playback.downloading(sessionKey);
    }

    /** 开始历史回放（设备直连：设备编码即通道编码）。 */
    public GbStream startPlayback(String deviceId, RecordItem item) {
        return startPlayback(deviceId, deviceId, item);
    }

    /**
     * 录像段的「会话身份」：有 FilePath 用它，否则用起止时间。
     * 必须与 {@code Gb28181MediaService#playback} 写 {@code mediaUri} 的规则完全一致，
     * 否则复用判断永远不成立、每点一次都重开会话。
     */
    private static String recordIdentity(RecordItem item) {
        if (item == null) {
            return null;
        }
        if (item.getFilePath() != null && !item.getFilePath().isBlank()) {
            return item.getFilePath();
        }
        String start = RecordItem.formatTime(item.getStartTime());
        if (start == null) {
            return null;
        }
        String end = RecordItem.formatTime(item.getEndTime());
        return start + "/" + (end == null ? start : end);
    }

    /**
     * 停止某通道的流（发 BYE 释放设备带宽 + 关闭收流端口）。
     * BYE 与本地释放统一由 {@link Gb28181MediaService#stop(String, String)} 负责，避免两条停止路径
     * 行为不一致（早先 {@code /api/stop} 只释放本地资源不发 BYE，设备会继续推流）。
     * 库状态由 {@code StreamEventBridge.onSessionClosed} 回写，此处不重复处理。
     *
     * @return 是否找到并关闭了会话
     */
    public boolean stop(String deviceId, String channelId) {
        String channel = DeviceRef.channelOf(deviceId, channelId);
        return liveLocks.with(deviceId + "/" + channel, () -> stopLiveLocked(deviceId, channel));
    }

    private boolean stopLiveLocked(String deviceId, String channel) {
        DeviceKind kind = kindOf(deviceId);
        if (kind != DeviceKind.GB28181) {
            vendors.stopLive(kind, deviceId, channel);
            markClosed(deviceId + "/" + channel);
            /*
             * 必须显式清通道的 stream_id：它是通道列表判断「有流 / 显示停止按钮」的依据。
             * 只 markClosed 清的是 gb_stream，通道表那条记录还在，
             * 表现为「点了停止、流列表空了，通道列表仍然显示在推流」。
             */
            deviceService.setChannelStream(deviceId, channel, null);
            return true;
        }
        return platform.mediaService().stop(deviceId, channel);
    }

    /** 停止某通道的流（设备直连：设备编码即通道编码）。 */
    public boolean stop(String deviceId) {
        return stop(deviceId, deviceId);
    }

    /**
     * 停止某通道指定类型的流：回放 / 下载与直播是独立会话（键带类型后缀），
     * 停回放必须走本方法，否则会关掉直播会话或关不到任何会话。
     *
     * @param type {@code null} 或 {@link MediaType#REALTIME} 等价于 {@link #stop(String, String)}
     */
    public boolean stop(String deviceId, String channelId, MediaType type) {
        if (type == null || type == MediaType.REALTIME) return stop(deviceId, channelId);
        String channel = DeviceRef.channelOf(deviceId, channelId);
        String key = RtpSessionManager.sessionKey(deviceId, channel, type);
        return playback.with(key, () -> {
            if (isDownloadLocked(key)) return false;
            if (type == MediaType.PLAYBACK && sessionByKey(key) == null) {
                return stopProxyPlayback(findByStreamKey(key));
            }
            return platform.mediaService().stop(deviceId, channel, type);
        });
    }

    /** 显式流标识优先且不得回退。仅有裸通道时，跨协议也必须唯一。 */
    public PlaybackTarget resolvePlayback(String streamId, String serial, String code) {
        boolean hasKey = streamId != null && !streamId.isBlank();
        boolean hasOwner = serial != null && !serial.isBlank();
        boolean hasChannel = code != null && !code.isBlank();
        if (!hasKey && !hasOwner) {
            if (!hasChannel) return null;
            var matches = new ArrayList<PlaybackTarget>();
            for (var s : sessions()) {
                if (historical(s) && code.equals(s.getChannelId())) matches.add(new PlaybackTarget.Sip(s));
            }
            for (var row : proxyPlaybacks()) {
                if (code.equals(row.getChannelId())) matches.add(new PlaybackTarget.Proxy(row));
            }
            return matches.size() == 1 ? matches.get(0) : null;
        }
        String key = hasKey ? streamId
                : RtpSessionManager.sessionKey(serial, DeviceRef.channelOf(serial, code), MediaType.PLAYBACK);
        RtpSession session = key.contains("/") ? sessionByKey(key) : findSession(key);
        PlaybackTarget target;
        if (session != null) {
            if (!historical(session)) return null;
            target = new PlaybackTarget.Sip(session);
        } else {
            GbStream row = findByStreamKey(key);
            if (!vendors.ownsPlayback(row)) return null;
            target = new PlaybackTarget.Proxy(row);
        }
        if (hasOwner && !serial.equals(target.device())) return null;
        if (hasChannel && !code.equals(target.channel())) return null;
        return target;
    }

    private static boolean historical(RtpSession s) {
        return s.getType() != null && s.getType().historical() && !RtpSession.CLOSED.equals(s.getState());
    }

    public StreamVo describePlayback(PlaybackTarget target) {
        return switch (target) {
            case PlaybackTarget.Sip sip -> describe(sip.session());
            case PlaybackTarget.Proxy proxy -> describeStored(proxy.row());
        };
    }

    /** 解析到停流之间可能已经切换了录像段。持锁复查会话身份，避免关闭新一轮。 */
    public boolean stopPlayback(PlaybackTarget target) {
        return playback.with(target.key(), () -> {
            if (isDownloadLocked(target.key())) return false;
            if (target instanceof PlaybackTarget.Sip sip) {
                return historical(sip.session()) && sessionByKey(target.key()) == sip.session()
                        && platform.mediaService().stop(target.device(), target.channel(), sip.session().getType());
            }
            GbStream current = findByStreamKey(target.key());
            return current != null && java.util.Objects.equals(current.getStartTime(),
                    ((PlaybackTarget.Proxy) target).row().getStartTime()) && stopProxyPlayback(current);
        });
    }

    public void controlPlayback(RtpSession session, Gb28181MediaService.PlaybackCommand command,
                                long seekSecond, float scale) {
        if (!historical(session) || session.getCallId() == null) throw BizException.badRequest("回放会话不存在");
        playback.with(session.getSessionKey(), () -> {
            if (isDownloadLocked(session.getSessionKey())) throw BizException.badRequest("下载进行中，暂时无法控制回放");
            if (sessionByKey(session.getSessionKey()) != session) throw BizException.badRequest("回放会话已切换");
            platform.mediaService().playbackControl(session.getDeviceId(), session.getCallId(), command, seekSecond, scale);
            return null;
        });
    }

    private boolean stopProxyPlayback(GbStream row) {
        if (!vendors.stopPlayback(row)) return false;
        forgetViewers(row.getStreamKey());
        return true;
    }

    private List<GbStream> proxyPlaybacks() {
        return activeRows(GbStream.TYPE_PLAYBACK).stream().filter(vendors::ownsPlayback).toList();
    }

    /** 列表只读取展示与归属所需字段。地址在当前页根据 ZLM 实际坐标生成。 */
    private List<GbStream> activeRows(String type) {
        return streamMapper.selectList(Wrappers.<GbStream>lambdaQuery()
                .select(GbStream::getStreamKey, GbStream::getDeviceId, GbStream::getChannelId,
                        GbStream::getApp, GbStream::getStreamName, GbStream::getStreamType,
                        GbStream::getState, GbStream::getTransport, GbStream::getStartTime)
                .eq(GbStream::getStreamType, type)
                .ne(GbStream::getState, GbStream.STATE_CLOSED)
                .isNull(GbStream.TYPE_PLAYBACK.equals(type), GbStream::getRtpPort)
                .orderByDesc(GbStream::getStartTime).orderByAsc(GbStream::getStreamKey));
    }

    /**
     * 某通道的回放会话。
     * 必须按类型查：同一通道通常同时有直播（云端录像保活让它长期在线）与回放两路会话，
     * 按「设备 + 通道」查只能拿到直播，于是定位 / 暂停 / 倍速会发到直播对话框里，
     * 设备回 200 却不执行，严重的还会把直播打断（「拖动像重新播流、倍速没用」的根因）。
     *
     * @return 回放会话；该通道没有回放时返回 {@code null}
     */
    public RtpSession playbackSession(String deviceId, String channelId) {
        if (channelId == null || channelId.isBlank()) {
            return null;
        }
        RtpSession session = platform.sessionManager()
                .getByChannel(deviceId == null ? channelId : deviceId, channelId, MediaType.PLAYBACK);
        if (deviceId != null && !deviceId.isBlank()) return session;
        RtpSession match = null;
        for (RtpSession s : sessions()) {
            if (channelId.equals(s.getChannelId()) && s.getType() == MediaType.PLAYBACK
                    && !RtpSession.CLOSED.equals(s.getState())) {
                if (match != null) return null;
                match = s;
            }
        }
        return match;
    }

    /** 停止全部流。 */
    public int stopAll() {
        List<RtpSession> sessions = sessions();
        var seen = new java.util.HashSet<String>();
        int stopped = 0;
        for (RtpSession s : sessions) {
            seen.add(s.getSessionKey());
            if (historical(s) ? stopPlayback(new PlaybackTarget.Sip(s))
                    : stop(s.getDeviceId(), s.getChannelId())) stopped++;
        }
        for (GbStream row : liveRowsNotIn(seen)) {
            if (kindOf(row.getDeviceId()) != DeviceKind.GB28181 && stop(row.getDeviceId(), row.getChannelId())) {
                stopped++;
            }
        }
        for (GbStream row : proxyPlaybacks()) {
            if (stopPlayback(new PlaybackTarget.Proxy(row))) stopped++;
        }
        return stopped;
    }

    /** 按 Call-ID 停止（BYE 处理路径）。 */
    public void stopByCallId(String callId) {
        RtpSession session = platform.sessionManager().getByCallId(callId);
        if (session != null) {
            markClosed(session.getSessionKey());
        }
    }

    // ==================== 查询 ====================

    /**
     * 某通道当前会话。
     *
     * @param deviceId  设备编码
     * @param channelId 通道编码；{@code null} 或与设备编码相同表示设备自身
     */
    public RtpSession session(String deviceId, String channelId) {
        return platform.sessionManager().getByChannel(deviceId, channelId);
    }

    /**
     * 某通道当前会话（设备直连：设备编码即通道编码）。
     * 通道编码跨设备可能重复，多设备环境请用 {@link #session(String, String)}。
     */
    public RtpSession session(String channelId) {
        return platform.sessionManager().getByChannel(channelId);
    }

    /** 按会话键（{@code <设备编码>/<通道编码>}，与 ZLM 的 {@code app/stream} 一致）取会话。 */
    public RtpSession sessionByKey(String sessionKey) {
        return platform.sessionManager().getByKey(sessionKey);
    }

    /**
     * 按任意一种外部标识定位会话，顺序不能变：
     * 会话键 {@code <设备编码>/<通道编码>}（列表 / 启动接口返回的形态）&gt;
     * 裸通道编码（直连摄像机）&gt; ZLM 流名（早期版本返回过，外部脚本仍在用）。
     * 三种形态集中在一处：原本 StreamController / PlaybackController / DecodeController
     * 各有一份拷贝，分别只认其中几种，导致拿列表接口返回的 {@code streamId} 回查恒 404。
     *
     * @return 会话；找不到或入参为空时返回 {@code null}
     */
    public RtpSession findSession(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return null;
        }
        RtpSession session = sessionByKey(streamId);
        if (session != null) {
            return session;
        }
        RtpSession match = null;
        for (RtpSession s : sessions()) {
            if (streamId.equals(s.getStream()) || streamId.equals(s.getChannelId())) {
                if (match != null) return null;
                match = s;
            }
        }
        return match;
    }

    /** 录像服务（ZLM 录制器）；未启用时返回 {@code null}。 */
    public io.github.rurulalanana.gb28181.sip.zlm.RecordingService recordingService() {
        return platform.recordingService();
    }

    /**
     * ZLM 是否已真正收到该会话的 RTP。
     * 「会话存在」不等于「媒体源就绪」：会话在 INVITE 发出后立刻创建，
     * ZLM 要等第一个 RTP 包才注册媒体源，录制 / 抓拍必须用本方法判就绪。
     */
    public boolean isReceiving(String sessionKey) {
        RtpSession session = platform.sessionManager().getByKey(sessionKey);
        if (session == null) {
            return false;
        }
        var mediaServer = platform.mediaServer();
        if (mediaServer == null) {
            return false;
        }
        // 用 ZLM 实际坐标探测：单端口模式下 app/stream 与业务坐标不同
        return mediaServer.isRtpReceiving(session.getZlmApp(), session.getStream());
    }

    /** 当前全部会话。 */
    public List<RtpSession> sessions() {
        return new ArrayList<>(platform.sessionManager().sessions());
    }

    /** 会话 → 返回体。 */
    public StreamVo describe(RtpSession session) {
        return session == null ? new StreamVo() : views.describe(views.entry(session));
    }

    public StreamVo describeStored(GbStream row) {
        return views.describe(views.entry(row));
    }

    /** 会话 → 数据库实体。 */
    public GbStream toStream(RtpSession session, String type) {
        GbStream s = new GbStream();
        // stream_key 用复合标识（设备/通道），与 ZLM 的 app/stream 一致，
        // 保证唯一约束不会因两台设备同号通道而冲突
        s.setStreamKey(session.getSessionKey());
        s.setChannelId(session.getChannelId());
        s.setDeviceId(session.getDeviceId());
        s.setStreamName(session.getStream());
        s.setApp(session.getZlmApp());
        s.setSsrc(session.getSsrc());
        s.setRtpPort(session.getPort());
        s.setStreamType(type);
        s.setState(session.getState());
        s.setCallId(session.getCallId());
        s.setTransport(session.getTcpMode() == 1 ? "TCP" : "UDP");
        s.setStartTime(TimeFormats.ofEpochMilli(session.getCreatedAt()));
        s.setUpdateTime(LocalDateTime.now());
        PlayUrls urls = platform.mediaServer() == null
                ? null : platform.mediaServer().playUrls(session);
        StreamViewAssembler.applyUrls(s, urls);
        return s;
    }

    /** 由发起请求及会话回调共同登记，数据库按流键和创建时间防止旧数据覆盖新一轮。 */
    public void save(GbStream stream) {
        if (stream != null && stream.getStreamKey() != null) streamMapper.register(stream);
    }

    public void markOnline(String streamKey) {
        GbStream row = findByStreamKey(streamKey);
        if (row == null || GbStream.STATE_CLOSED.equals(row.getState())) return;
        if ((GbStream.STATE_ONLINE.equals(row.getState()) || transition(row, GbStream.STATE_ONLINE))
                && GbStream.TYPE_LIVE.equals(row.getStreamType())) {
            deviceService.setChannelStatus(row.getDeviceId(), row.getChannelId(), "ON");
        }
    }

    public void markOffline(String streamKey) {
        transition(findByStreamKey(streamKey), GbStream.STATE_NEGOTIATING);
    }

    public boolean markClosed(String streamKey) {
        return transition(findByStreamKey(streamKey), GbStream.STATE_CLOSED);
    }

    private boolean transition(GbStream row, String state) {
        return row != null && !GbStream.STATE_CLOSED.equals(row.getState()) && !state.equals(row.getState())
                && streamMapper.transition(row.getStreamKey(), row.getStartTime(), state) == 1;
    }

    /** 厂商发布器结束时关流。切换码流后旧发布器的异步下线事件不能清除新流。 */
    void sourceOffline(String app, String stream) {
        String key = app + "/" + stream;
        liveLocks.with(key, () -> {
            GbStream row = findByStreamKey(key);
            if (row == null || GbStream.STATE_CLOSED.equals(row.getState())) return null;
            if (!VendorStreamGateway.selfPublished(row.getTransport())) {
                transition(row, GbStream.STATE_NEGOTIATING);
                return null;
            }
            if (vendors.running(kindOf(row.getDeviceId()), row.getDeviceId(), row.getChannelId())) return null;
            if (transition(row, GbStream.STATE_CLOSED) && GbStream.TYPE_LIVE.equals(row.getStreamType())) {
                deviceService.setChannelStream(row.getDeviceId(), row.getChannelId(), null);
            }
            return null;
        });
    }

    /** SDK 取流的 transport 标记（{@code gb_stream.transport}）。 */
    public static final String TRANSPORT_SDK = VendorStreamGateway.SDK;

    /**
     * 该通道当前是否真的有一路直播流在线。
     *
     * <h3>为什么不能只看 RtpSession</h3>
     * 国标流有 {@code RtpSession}，但 <b>SDK 直连设备（大华等）与 RTSP 代理都没有</b> ——
     * 它们的流由平台自己的发布器/代理维持，会话表里查不到。
     *
     * <p>踩过的坑：WebRTC 控制器用 {@code sessionManager().getByChannel(...) != null}
     * 判断「流是否已存在」，对 SDK 流恒为 {@code false}，于是它每次都以为流没建好，
     * 又调一次 {@code startLive} → provider 的 {@code start} 开头先 {@code stop(key)}
     * 把刚建好的流拆掉 → 紧接着重建时设备侧还没释放，报
     * {@code 0x8000040A 创建套接字失败}。表现为「点播成功了一瞬间又失败」。
     *
     * <h3>三层判据</h3>
     * <ol>
     *   <li>国标：内存里 RTP 会话存在；</li>
     *   <li>SDK 取流：发布器还在跑（内存 map，最准，不受库里残留记录影响）；</li>
     *   <li>RTSP 代理等：库里非 CLOSED 且 ZLM 里确实还有视频轨
     *       （只看库会被僵尸记录骗，只看 ZLM 会把「刚建流、轨道还没就绪」误判成没有）。</li>
     * </ol>
     */
    public boolean hasLiveStream(String deviceId, String channelId) {
        if (deviceId == null || deviceId.isBlank()
                || channelId == null || channelId.isBlank()) {
            return false;
        }
        RtpSessionManager sessions = platform.sessionManager();
        if (sessions != null && sessions.getByChannel(deviceId, channelId) != null) {
            return true;
        }
        if (vendors.running(kindOf(deviceId), deviceId, channelId)) return true;
        ZlmMediaServer media = platform.mediaServer();
        if (media == null) {
            return false;
        }
        try {
            GbStream row = findByChannel(deviceId, channelId, GbStream.TYPE_LIVE);
            return row != null && !GbStream.STATE_CLOSED.equals(row.getState())
                    && media.videoCodecName(row.getApp(), row.getStreamName()) != null;
        } catch (Exception e) {
            log.debug("判断直播流是否存在失败（按不存在处理）: {}/{} {}", deviceId, channelId, e.toString());
            return false;
        }
    }

    /**
     * 平台启动时把库里残留的「非 CLOSED」流记录收敛为 CLOSED。
     * 会话是纯内存对象，重启即全没，而库里还留着 {@code ONLINE} / {@code NEGOTIATING}，
     * 界面会显示「推流中」但实际一路都没有；重启后内存为空是既成事实，统一置 CLOSED 是准确的。
     *
     * @return 收敛的记录条数
     */
    public int closeStaleStreamsOnStartup() {
        try {
            List<GbStream> stale = streamMapper.selectList(
                    Wrappers.<GbStream>lambdaQuery()
                            .ne(GbStream::getState, GbStream.STATE_CLOSED));
            if (stale.isEmpty()) {
                return 0;
            }
            // 先补发 BYE 再改状态：这些对话在设备/下级平台侧可能还「活着」。
            releaseStaleRemoteSessions(stale);
            int count = 0;
            for (int from = 0; from < stale.size(); from += 500) {
                count += streamMapper.closeSnapshots(stale.subList(from, Math.min(from + 500, stale.size())));
            }
            return count;
        } catch (Exception e) {
            log.warn("收敛残留流状态失败（不影响启动）: {}", e.getMessage());
            return 0;
        }
    }

    /** 单次启动最多补发多少个 BYE（防止异常数据导致刷屏）。 */
    private static final int MAX_STALE_RELEASE = 50;

    /**
     * SDK 流判「僵尸」前必须已存在多少秒。
     *
     * <p>新建的流不能立刻用「ZLM 有无视频轨」判活：发布器就绪与 ZLM 注册轨道之间
     * 有短暂间隙，不设宽限会把刚点播的流误标 CLOSED（界面表现为推流数刚起来就变 0）。
     */
    private static final int SDK_ZOMBIE_GRACE_SEC = 60;

    /**
     * 为上一轮运行遗留的对话补发 BYE，释放设备侧仍在进行的推流。
     * 进程被强杀时来不及发 BYE，设备 / 下级平台会一直推 —— 实测 LiveGBS 每路约 3 Mbps 且从不超时，
     * 多重启几次就攒成多路重复推流。平台侧已无对话信息，只能靠库里持久化的 Call-ID 补发；
     * 实测 LiveGBS 按 Call-ID 匹配、不带原 tag 也回 200 OK，严格实现回 481 无害。
     *
     * @return 成功发出的 BYE 数
     */
    private int releaseStaleRemoteSessions(List<GbStream> stale) {
        Gb28181MediaService media = platform.mediaService();
        if (media == null) {
            return 0;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        int sent = 0;
        int skipped = 0;
        for (GbStream s : stale) {
            String callId = s.getCallId();
            if (callId == null || callId.isBlank() || !seen.add(callId)) {
                continue;
            }
            if (seen.size() > MAX_STALE_RELEASE) {
                skipped++;
                continue;
            }
            try {
                healRegistryForRelease(s.getDeviceId());
                if (media.byeQuietly(s.getDeviceId(), s.getChannelId(), callId)) {
                    sent++;
                }
            } catch (Exception e) {
                log.debug("补发 BYE 失败: callId={} {}", callId, e.getMessage());
            }
        }
        if (sent > 0) {
            log.info("已为 {} 个上一轮遗留对话补发 BYE（释放设备侧仍在进行的推流）", sent);
        }
        if (skipped > 0) {
            log.warn("遗留对话过多，跳过 {} 个未补发 BYE", skipped);
        }
        return sent;
    }

    /**
     * 补发 BYE 前先把设备的 SIP 会话补回来。
     * 平台刚启动时注册表为空（纯内存），实测启动瞬间补发直接报「设备未注册或会话已失效」，
     * 回收动作全部失效；用库里存的 {@code remote_ip/remote_port} 先建会话即可。
     */
    private void healRegistryForRelease(String deviceId) {
        if (deviceId == null || deviceId.isBlank() || registryHealer.inRegistry(deviceId)) {
            return;
        }
        GbDevice device = deviceService.findDevice(deviceId);
        if (device == null) {
            return;
        }
        registryHealer.healFromDb(deviceId, device.getRemoteIp(), device.getRemotePort(),
                device.getTransport());
    }

    /**
     * 把「设备仍在推、平台却没有会话」的孤儿流重新纳管。
     * {@code on_mk_media_publish} 只在流首次注册时触发一次，而设备（实测 LiveGBS）收 BYE 回 200 却不停止推流，
     * 平台启动时又存在「回调先到、SSRC 映射后恢复」的竞争（实测相差 1.4 秒），这路流就永久停在未匹配状态。
     * 重建后 ZLM 侧流名不变（{@code stream_replace} 只在注册时生效），但平台已有会话、能出播放地址。
     *
     * @return 成功纳管的流数
     */
    public int adoptOrphanStreams() {
        ZlmMediaServer mediaServer = platform.mediaServer();
        RtpSessionManager sessions = platform.sessionManager();
        if (mediaServer == null || sessions == null) {
            return 0;
        }
        int adopted = 0;
        for (String name : mediaServer.orphanStreamNames()) {
            try {
                // 认领后的会话其 zlmStream 正是这个十六进制名（stream_replace 改不动已注册的流），
                // 所以「流名是十六进制」不再等价于「未纳管」，不排除会每轮重复报「已重新纳管」。
                RtpSession known = sessions.resolveBySsrcName(name);
                if (known != null && !RtpSession.CLOSED.equals(known.getState())) {
                    continue;
                }
                if (sessions.reclaimOrphanBySsrc(name) != null) {
                    adopted++;
                }
            } catch (Exception e) {
                log.debug("纳管孤儿流失败: stream={} {}", name, e.getMessage());
            }
        }
        return adopted;
    }

    /**
     * 空闲流巡检：关掉没有任何观看者的会话。
     * 不能只靠 ZLM 的 {@code on_mk_media_no_reader}：它每个媒体源只触发一次，且只在读者数由非零降为零时触发。
     * 平台重启后设备仍在推流时，回调在会话重建前就触发过（实测相差 2 秒）；
     * {@link #adoptOrphanStreams()} 纳管时流早已注册，回调也不会补发 —— 这些流会一直占带宽与端口。
     * 判据用 ZLM 读者数：它把 MP4 录制器也算作读者（{@code protocol.mp4_as_player=1}），「只录不看」不会被误关。
     * 宽限期必须由调用方传入运行时配置值：读 {@code noneReaderDelayMs()} 拿到的是启动时 yml 快照，
     * 用户热更新后界面看起来「改了没生效」。
     *
     * @param graceMs 宽限期（毫秒）；{@code <= 0} 时回落到启动配置值
     * @return 关闭的会话数
     */
    public int reapIdleStreams(long graceMs) {
        ZlmMediaServer mediaServer = platform.mediaServer();
        RtpSessionManager sessions = platform.sessionManager();
        if (mediaServer == null || sessions == null) {
            return 0;
        }
        // 20 秒下限：浏览器从点播到真正建立拉流要 1~3 秒，再快就会误杀刚打开的页面
        long grace = graceMs > 0 ? graceMs : mediaServer.noneReaderDelayMs();
        grace = Math.max(20000L, grace);
        long now = System.currentTimeMillis();
        // 一次性取出「要求常开推流」的通道，避免在循环里逐个查库。
        // 每 20 秒跑一次 × 通道数 次查询是纯浪费，一次全量反而更划算。
        java.util.Set<String> keepAlive = streamKeepAlive.channelsRequiringStream();
        var snapshot = mediaServer.readerSnapshot();
        if (!snapshot.complete()) return 0;
        int closed = 0;
        for (RtpSession session : sessions.sessions()) {
            try {
                if (session == null || RtpSession.CLOSED.equals(session.getState())) {
                    continue;
                }
                // 未 ONLINE 的会话（NEGOTIATING）由 INVITE 超时机制负责，
                // 这里不碰：它可能正在等设备回 SDP
                if (!RtpSession.ONLINE.equals(session.getState())) {
                    continue;
                }
                if (now - session.getCreatedAt() < grace) {
                    continue;
                }
                // 必须尊重通道的「常开」设置：原本只按 ZLM 读者数判断，等于「所有通道都按需」，
                // 用户关掉 onDemand（期望常开）也照样被关流，表现为「设了常开还是过一会儿就断」。
                if (keepAlive.contains(session.getSessionKey()) || isDownloadLocked(session.getSessionKey())
                        || (recordingService() != null && recordingService().isRecording(session.getSessionKey()))) {
                    continue;
                }
                int readers = snapshot.count(session.getZlmApp(), session.getStream());
                /*
                 * 诊断日志（仅 DEBUG）：排查「没人看却一直不回收」时需看到每路真实读者数，
                 * 以区分「确实有播放器连着」与「读者数恒为 0 但判定逻辑有 bug」。
                 */
                if (log.isDebugEnabled()) {
                    long seenAgo = now - lastViewerAt.getOrDefault(
                            session.getSessionKey(), session.getCreatedAt());
                    log.debug("空闲巡检采样: {} readers={} 距上次见观众={}ms 宽限={}ms 常开={} 明细={}",
                            session.getSessionKey(), readers, seenAgo, grace,
                            keepAlive.contains(session.getSessionKey()),
                            mediaServer.readerDetail(session.getZlmApp(), session.getStream()));
                }
                if (readers > 0) {
                    // 看到观众就刷新时间戳：本次不关，且给下一次采样留出宽限
                    lastViewerAt.put(session.getSessionKey(), now);
                    continue;
                }
                /*
                 * 读者数为 0 不能据此立刻关流：这是瞬时采样，实测会让用户正在看时被判「无观看者」并关流，
                 * 前端 WebSocket 断开 → 重连 → 重新缓冲。只在连续 {@code grace} 毫秒都没见过观众时才真关。
                 */
                long lastSeen = lastViewerAt.getOrDefault(session.getSessionKey(), session.getCreatedAt());
                if (now - lastSeen < grace) {
                    continue;
                }
                log.info("空闲流巡检：{} 秒内无观看者，关闭会话 {}", grace / 1000, session.getSessionKey());
                // 先记冷却再关流：设备不认 BYE 时会继续推，不记冷却会被孤儿流巡检立刻认领回来。
                // 按会话键记而不是 SSRC：会话的 ssrc 是 SDP 通告值，与设备实际推流的 SSRC 不同（实测 11 秒后又被认领）。
                java.util.function.Supplier<Boolean> close = () -> {
                    if (sessionByKey(session.getSessionKey()) != session || isDownloadLocked(session.getSessionKey())
                            || (recordingService() != null && recordingService().isRecording(session.getSessionKey()))) {
                        return false;
                    }
                    sessions.markReaped(session.getSessionKey());
                    sessions.closeSession(session);
                    forgetViewers(session.getSessionKey());
                    return true;
                };
                boolean removed = historical(session) ? playback.with(session.getSessionKey(), close)
                        : liveLocks.with(session.getSessionKey(), close);
                if (removed) closed++;
            } catch (Exception e) {
                log.debug("关闭空闲流失败: {}", e.getMessage());
            }
        }
        if (mediaServer.hasProxies()) {
            for (GbStream row : proxyPlaybacks()) {
                if (row.getStartTime() == null) continue;
                String key = row.getStreamKey();
                long created = TimeFormats.toDate(row.getStartTime()).getTime();
                if (snapshot.count(row.getApp(), row.getStreamName()) > 0) {
                    lastViewerAt.put(key, now);
                } else if (now - Math.max(created, lastViewerAt.getOrDefault(key, created)) >= grace
                        && stopPlayback(new PlaybackTarget.Proxy(row))) {
                    closed++;
                }
            }
        }
        return closed;
    }

    /**
     * 按类型查某通道的当前流记录。用「设备编码 + 通道编码」精确定位：
     * 通道编码跨设备可重复，只按通道编码查会拿到别的设备的同号通道记录。
     *
     * @param deviceId 设备编码；{@code null} 时退化为只按通道编码查
     */
    public GbStream findByChannel(String deviceId, String channelId, String type) {
        return streamMapper.selectOne(Wrappers.<GbStream>lambdaQuery()
                .eq(GbStream::getChannelId, channelId)
                .eq(deviceId != null && !deviceId.isBlank(), GbStream::getDeviceId, deviceId)
                .eq(GbStream::getStreamType, type)
                .ne(GbStream::getState, GbStream.STATE_CLOSED)
                .orderByDesc(GbStream::getStartTime)
                .last("limit 1"));
    }

    /**
     * 按类型查某通道的当前流记录（设备直连，多设备环境请用
     * {@link #findByChannel(String, String, String)}）。
     */
    public GbStream findByChannel(String channelId, String type) {
        return findByChannel(null, channelId, type);
    }

    /** 按流名查记录。 */
    public GbStream findByStreamKey(String streamKey) {
        if (streamKey == null || streamKey.isBlank()) return null;
        return streamMapper.selectOne(Wrappers.<GbStream>lambdaQuery()
                .eq(GbStream::getStreamKey, streamKey).last("limit 1"));
    }

    /**
     * 按流名取返回体，供 {@code /stream/info} 在「没有 RtpSession」时回落。
     *
     * <p>SDK 直连设备的流（RTSP 代理 / SDK 取流）不产生 RtpSession，
     * 只按会话查会让这类流永远报「直播流不存在」。
     *
     * @return 不存在或已关闭时返回 {@code null}
     */
    public StreamVo describeByStreamKey(String streamKey) {
        if (streamKey == null || streamKey.isBlank()) {
            return null;
        }
        GbStream row = findByStreamKey(streamKey);
        if (row == null || !GbStream.TYPE_LIVE.equals(row.getStreamType())
                || GbStream.STATE_CLOSED.equals(row.getState())) return null;
        return describeStored(row);
    }

    /**
     * 直播流列表。
     *
     * <p>国标流来自内存会话（保证「刚点播未落库」也能查到）；
     * <b>SDK 直连设备的流没有 RtpSession</b>（RTSP 代理与 SDK 取流都是），
     * 只取会话会漏掉它们，界面上「当前推流」永远是 0。因此再把库里
     * 未关闭的直播记录补进来，按 {@code streamKey} 去重。
     */
    public List<StreamVo> liveList() {
        return livePage(0, 0, null, null, null).getStreams();
    }

    public StreamListVo livePage(int start, int limit, String serial, String code, String query) {
        return views.page(activeStreams(false), start, limit, serial, code, query);
    }

    public StreamListVo playbackPage(int start, int limit, String serial, String code) {
        return views.page(activeStreams(true), start, limit, serial, code, null);
    }

    private List<StreamViewAssembler.Entry> activeStreams(boolean historical) {
        List<StreamViewAssembler.Entry> entries = new ArrayList<>();
        var seen = new java.util.HashSet<String>();
        for (RtpSession session : sessions()) {
            if (session.getType() != null && session.getType().historical() == historical
                    && !RtpSession.CLOSED.equals(session.getState()) && seen.add(session.getSessionKey())) {
                entries.add(views.entry(session));
            }
        }
        List<GbStream> rows = historical ? proxyPlaybacks() : liveRowsNotIn(seen);
        for (GbStream row : rows) {
            if (seen.add(row.getStreamKey())) entries.add(views.entry(row));
        }
        return entries;
    }

    /** 厂商自发布流在宽限期后无视频轨时收敛。暂时下线的国标会话仍需等待设备恢复。 */
    private List<GbStream> liveRowsNotIn(java.util.Set<String> skip) {
        ZlmMediaServer media = platform.mediaServer();
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(SDK_ZOMBIE_GRACE_SEC);
        List<GbStream> out = new ArrayList<>();
        for (GbStream row : activeRows(GbStream.TYPE_LIVE)) {
            if (skip.contains(row.getStreamKey())) continue;
            if (media != null && VendorStreamGateway.selfPublished(row.getTransport())
                    && row.getStartTime() != null && row.getStartTime().isBefore(cutoff)
                    && media.videoCodecName(row.getApp(), row.getStreamName()) == null) {
                liveLocks.with(row.getStreamKey(), () -> {
                    if (transition(row, GbStream.STATE_CLOSED)) {
                        deviceService.setChannelStream(row.getDeviceId(), row.getChannelId(), null);
                        log.info("收敛无视频轨的 SDK 流记录: {}", row.getStreamKey());
                    }
                    return null;
                });
                continue;
            }
            out.add(row);
        }
        return out;
    }

    public List<StreamVo> playbackList() {
        return playbackPage(0, 0, null, null).getStreams();
    }

    /**
     * 按 {@code serial} / {@code code} / {@code q} 过滤流列表并按游标切片。
     * 兼容外部已组装的结果。平台直接使用 livePage 或 playbackPage，避免提前渲染整张列表。
     *
     * @param limit 每页条数；{@code <= 0} 表示不分页
     */
    public static StreamListVo filterStreams(List<StreamVo> all, int start, int limit,
                                             String serial, String code, String q) {
        List<StreamVo> filtered = new ArrayList<>();
        String needle = (q == null || q.isBlank()) ? null : q.trim().toLowerCase(java.util.Locale.ROOT);
        for (StreamVo s : all) {
            if (serial != null && !serial.isBlank() && !serial.equals(s.getDeviceId())) {
                continue;
            }
            if (code != null && !code.isBlank() && !code.equals(s.getChannelId())) {
                continue;
            }
            if (needle != null) {
                String channelId = s.getChannelId() == null ? "" : s.getChannelId();
                String name = s.getChannelName() == null ? "" : s.getChannelName();
                if (!channelId.toLowerCase(java.util.Locale.ROOT).contains(needle)
                        && !name.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                    continue;
                }
            }
            filtered.add(s);
        }
        StreamListVo vo = new StreamListVo();
        vo.setStreamCount(filtered.size());
        // slice 内部已把 limit<=0 处理为「不分页」，此处无需再判一次
        vo.setStreams(PageQuery.slice(filtered, start, limit));
        return vo;
    }

    /** 平台媒体服务是否可用。 */
    public boolean mediaAvailable() {
        return platform.mediaServer() != null;
    }

    /**
     * 当前正在推流的数量（国标会话 + SDK 直连流）。
     *
     * <p><b>不能只数 {@code RtpSession}</b>：SDK 直连设备（大华裸流 / RTSP 代理）
     * 由平台自己发布或由 ZLM 反向拉流，没有会话对象 —— 只数会话会让
     * 「当前推流」在只播大华通道时恒为 0。判据与 {@link #liveList()} 共用同一批数据源，
     * 与「推流列表」保持同一口径，避免两个接口给出矛盾的数字。
     */
    public int liveStreamCount() {
        return activeStreams(false).size();
    }

    /** 媒体服务。 */
    public Gb28181MediaService mediaService() {
        return platform.mediaService();
    }
}
