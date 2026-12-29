package io.github.rurulalanana.starter.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.github.rurulalanana.deviceaccess.DeviceAccessProvider;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import io.github.rurulalanana.deviceaccess.DeviceMediaProvider;
import io.github.rurulalanana.gb28181.sip.zlm.*;
import io.github.rurulalanana.starter.common.BizException;
import io.github.rurulalanana.starter.config.Gb28181Properties;
import io.github.rurulalanana.starter.entity.GbChannel;
import io.github.rurulalanana.starter.entity.GbDevice;
import io.github.rurulalanana.starter.entity.GbStream;
import io.github.rurulalanana.starter.entity.ChannelKey;
import io.github.rurulalanana.starter.mapper.GbStreamMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StreamWorkflowTest {
    private final Gb28181MediaPlatform platform = mock(Gb28181MediaPlatform.class);
    private final RtpSessionManager sessions = mock(RtpSessionManager.class);
    private final ZlmMediaServer media = mock(ZlmMediaServer.class);
    private final DeviceMediaRegistry providers = mock(DeviceMediaRegistry.class);
    private final DeviceAccessRegistry access = mock(DeviceAccessRegistry.class);
    private final DeviceService devices = mock(DeviceService.class);
    private final GbStreamMapper mapper = mock(GbStreamMapper.class);
    private final PlaybackCoordinator playback = new PlaybackCoordinator();
    private final VendorStreamGateway gateway = new VendorStreamGateway(platform, providers, access, mapper);
    private final StreamViewAssembler views = new StreamViewAssembler(platform, mock(Gb28181Properties.class), devices);
    private final StreamKeepAlive keepAlive = mock(StreamKeepAlive.class);
    private final StreamService service = new StreamService(platform, views, mapper, devices, null, playback, gateway, keepAlive);

    @BeforeAll
    static void mapping() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), GbStream.class);
    }

    @BeforeEach
    void prepare() {
        when(platform.sessionManager()).thenReturn(sessions);
        when(platform.mediaServer()).thenReturn(media);
        when(mapper.register(any())).thenReturn(1);
        when(media.playUrls(anyString(), anyString())).thenReturn(mock(PlayUrls.class));
    }

    private GbStream proxy(String device) {
        var row = new GbStream();
        row.setStreamKey(device + "/1_playback");
        row.setStreamType(GbStream.TYPE_PLAYBACK);
        row.setDeviceId(device);
        row.setChannelId("1");
        row.setApp(device);
        row.setStreamName("1_playback");
        row.setStartTime(LocalDateTime.now());
        row.setState(GbStream.STATE_ONLINE);
        when(media.hasProxy(device, "1_playback")).thenReturn(true);
        return row;
    }

    @Test
    void listsAndStopsOnlyTheRequestedVendorPlayback() {
        var a = proxy("A");
        var b = proxy("B");
        when(mapper.selectList(any())).thenReturn(List.of(a, b));
        when(mapper.selectOne(any())).thenReturn(b);
        assertNull(service.resolvePlayback(null, null, "1"));
        assertNull(service.resolvePlayback(b.getStreamKey(), "A", "1"));
        assertNull(service.describeByStreamKey(b.getStreamKey()));
        var target = service.resolvePlayback(null, "B", "1");
        assertInstanceOf(PlaybackTarget.Proxy.class, target);
        assertEquals("B/1_playback", service.describePlayback(target).getStreamId());
        var results = service.playbackPage(0, 1, "B", "1");
        assertEquals(1, results.getStreamCount());
        assertEquals("B", results.getStreams().get(0).getDeviceId());
        playback.reserve(target.key());
        assertFalse(service.stopPlayback(target));
        playback.release(target.key());
        assertTrue(service.stopPlayback(target));
        verify(media).stopProxy("B", "1_playback");
        verify(media).closeMediaSource("B", "1_playback");
        verify(media, never()).stopProxy("B", "1");
        verify(media, never()).stopProxy(eq("A"), anyString());
        verify(mapper).transition(target.key(), b.getStartTime(), GbStream.STATE_CLOSED);
        verify(devices, never()).setChannelStream(anyString(), anyString(), any());
    }

    @Test
    void staleRequestsCannotStopNewProxyOrFallbackToAnotherStream() {
        var old = proxy("A");
        var replacement = proxy("A");
        replacement.setStartTime(old.getStartTime().plusSeconds(1));
        when(mapper.selectOne(any())).thenReturn(replacement);
        assertFalse(service.stopPlayback(new PlaybackTarget.Proxy(old)));
        when(media.hasProxy("A", "1_playback")).thenReturn(false);
        assertNull(service.resolvePlayback(old.getStreamKey(), "A", "1"));
        verify(media, never()).stopProxy(any(), any());
        verify(sessions, never()).getByChannel(any(), any(), any());
    }

    @Test
    void rejectsLiveControlAndRechecksDownloadLockAndGeneration() {
        var sip = mock(RtpSession.class);
        when(sip.getSessionKey()).thenReturn("B/1_playback");
        when(sip.getType()).thenReturn(MediaType.REALTIME);
        when(sip.getCallId()).thenReturn("dialog");
        when(sessions.getByKey(sip.getSessionKey())).thenReturn(sip);
        assertNull(service.resolvePlayback(sip.getSessionKey(), null, null));
        var pause = Gb28181MediaService.PlaybackCommand.PAUSE;
        assertThrows(BizException.class, () -> service.controlPlayback(sip, pause, 0, 1));
        when(sip.getType()).thenReturn(MediaType.PLAYBACK);
        playback.reserve(sip.getSessionKey());
        assertThrows(BizException.class, () -> service.controlPlayback(sip, pause, 0, 1));
        playback.release(sip.getSessionKey());
        when(sessions.getByKey(sip.getSessionKey())).thenReturn(mock(RtpSession.class));
        assertThrows(BizException.class, () -> service.controlPlayback(sip, pause, 0, 1));
        assertFalse(service.stopPlayback(new PlaybackTarget.Sip(sip)));
        verify(platform, never()).mediaService();
    }

    @Test
    void persistenceFailureReleasesNewProxyButDoesNotTouchLive() {
        var device = new GbDevice();
        device.setDeviceId("A");
        device.setRemoteIp("127.0.0.1");
        device.setRemotePort(554);
        device.setSource("dahua");
        var accessProvider = mock(DeviceAccessProvider.class);
        when(access.provider(DeviceKind.DAHUA)).thenReturn(Optional.of(accessProvider));
        when(accessProvider.playbackStreamUri(any(), eq("1"), any(), any())).thenReturn("test");
        when(media.startProxy("A", "1_playback", "test", false)).thenReturn(true);
        when(mapper.register(any())).thenThrow(new IllegalStateException("write failed"));
        var segment = RecordItem.ofRange("A", new Date(0), new Date(30000), "test");
        assertThrows(IllegalStateException.class, () -> gateway.playback(device, "1", segment));
        verify(media).stopProxy("A", "1_playback");
        verify(media, never()).stopProxy("A", "1");
    }

    @Test
    void olderSdkOfflineEventDoesNotClearNewPublisher() {
        var row = new GbStream();
        row.setDeviceId("B");
        row.setChannelId("1");
        row.setStreamType(GbStream.TYPE_LIVE);
        row.setTransport("ISUP");
        row.setState(GbStream.STATE_ONLINE);
        var device = new GbDevice();
        device.setSource("isup");
        var provider = mock(DeviceMediaProvider.class);
        when(devices.findDevice("B")).thenReturn(device);
        when(providers.find(DeviceKind.HIKVISION)).thenReturn(provider);
        when(provider.running("B", "1")).thenReturn(true);
        when(mapper.selectOne(any())).thenReturn(row);
        service.sourceOffline("B", "1");
        verify(mapper, never()).transition(any(), any(), any());
        verify(devices, never()).setChannelStream(any(), any(), any());
    }

    @Test
    void onlyRendersPageAndSearchesWithinOwner() {
        var first = proxy("A");
        var second = proxy("B");
        var entries = List.of(views.entry(first), views.entry(second));
        var channel = new GbChannel();
        channel.setName("SECOND");
        when(devices.streamChannels(any())).thenReturn(Map.of(new ChannelKey("B", "1"), channel));
        var page = views.page(entries, 1, 1, null, null, null);
        assertEquals(2, page.getStreamCount());
        assertEquals("SECOND", page.getStreams().get(0).getChannelName());
        verify(devices).streamChannels(List.of(new ChannelKey("B", "1")));
        verify(devices).channelDevices(List.of("B"));
        verify(media, never()).readerCount("A", "1_playback");
        assertEquals(1, views.page(entries, 0, 0, null, null, "second").getStreamCount());
        assertEquals(0, views.page(entries, 0, 0, "A", null, "second").getStreamCount());
        verify(devices, never()).findDevice(any());
        verify(devices, never()).findChannel(any(), any());
    }

    @Test
    void countsStreamsWithoutRenderingOrLoadingNames() {
        var live = new GbStream();
        live.setStreamKey("A/1");
        when(mapper.selectList(any())).thenReturn(List.of(live));
        assertEquals(1, service.liveStreamCount());
        verifyNoInteractions(devices);
        verify(media, never()).readerCount(any(), any());
    }

    @Test
    void countsReadersInOneSnapshotForMultipleSources() {
        var rows = List.of(views.entry(proxy("A")), views.entry(proxy("B")));
        var counts = Map.of(new ZlmMediaServer.Source("A", "1_playback"), 3,
                new ZlmMediaServer.Source("B", "1_playback"), 5);
        when(media.readerSnapshot()).thenReturn(new ZlmMediaServer.ReaderSnapshot(counts, true));
        var page = views.page(rows, 0, 0, null, null, null);
        assertEquals(3, page.getStreams().get(0).getReaders());
        assertEquals(5, page.getStreams().get(1).getReaders());
        verify(media).readerSnapshot();
        verify(media, never()).readerCount(any(), any());
    }

    @Test
    void incompleteSampleOrActiveViewerPreventsIdleStop() {
        var row = proxy("A");
        row.setStartTime(LocalDateTime.now().minusHours(1));
        when(mapper.selectList(any())).thenReturn(List.of(row));
        when(mapper.selectOne(any())).thenReturn(row);
        when(media.hasProxies()).thenReturn(true);
        var source = new ZlmMediaServer.Source("A", "1_playback");
        when(media.readerSnapshot()).thenReturn(new ZlmMediaServer.ReaderSnapshot(Map.of(), false))
                .thenReturn(new ZlmMediaServer.ReaderSnapshot(Map.of(source, 1), true))
                .thenReturn(new ZlmMediaServer.ReaderSnapshot(Map.of(), true));
        assertEquals(0, service.reapIdleStreams(20000));
        assertEquals(0, service.reapIdleStreams(20000));
        assertEquals(0, service.reapIdleStreams(20000));
        verify(media, never()).stopProxy(any(), any());
        service.forgetViewers(row.getStreamKey());
        assertEquals(1, service.reapIdleStreams(20000));
        verify(media).stopProxy("A", "1_playback");
    }
}
