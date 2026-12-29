package io.github.rurulalanana.starter.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import io.github.rurulalanana.deviceaccess.DeviceMediaProvider;
import io.github.rurulalanana.gb28181.sip.zlm.*;
import io.github.rurulalanana.starter.common.BizException;
import io.github.rurulalanana.starter.common.StreamIndex;
import io.github.rurulalanana.starter.config.Gb28181Properties;
import io.github.rurulalanana.starter.entity.GbDevice;
import io.github.rurulalanana.starter.mapper.GbStreamMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaIsolationTest {
    private final Gb28181MediaPlatform platform = mock(Gb28181MediaPlatform.class);
    private final DeviceService devices = mock(DeviceService.class);
    private final DeviceMediaRegistry providers = mock(DeviceMediaRegistry.class);
    private final GbStreamMapper mapper = mock(GbStreamMapper.class);
    private final StreamService streams = new StreamService(platform, null, mapper, devices, null, new PlaybackCoordinator(),
            new VendorStreamGateway(platform, providers, null, mapper), null);

    @Test
    void policyKeepsOwnersAndManualSettingsIndependent() {
        ChannelRecordPolicy policy = new ChannelRecordPolicy(devices);
        policy.set("A/1", true);
        assertFalse(policy.isEnabled("B/1"));
        assertEquals(Set.of("B/1"), policy.replacePlanActive(Set.of("B/1")));
        assertEquals(Set.of("A/1", "B/1"), policy.enabledChannels());
        policy.replacePlanActive(Set.of());
        assertEquals(Set.of("A/1"), policy.enabledChannels());
    }

    @Test
    void streamPreferenceHasExplicitOverrideAndSafeDefaults() {
        assertEquals(-1, StreamIndex.resolve("auto", null, false));
        assertEquals(0, StreamIndex.resolve("auto", null, true));
        assertEquals(1, StreamIndex.resolve("streamnumber:1", null, true));
        assertEquals(0, StreamIndex.resolve("streamnumber:1", 0, true));
        assertThrows(BizException.class, () -> StreamIndex.resolve("auto", 2, false));
    }

    @Test
    void vendorDispatchAppliesStoredDefaultsAndOverrides() {
        when(mapper.register(any())).thenReturn(1);
        var media = mock(ZlmMediaServer.class);
        when(platform.mediaServer()).thenReturn(media);
        when(media.playUrls(anyString(), anyString())).thenReturn(mock(PlayUrls.class));
        for (var kind : List.of(DeviceKind.HIKVISION, DeviceKind.DAHUA)) {
            String serial = kind.name().toLowerCase();
            var device = new GbDevice();
            device.setSource(serial);
            device.setStreamIndex("streamnumber:1");
            when(devices.findDevice(serial)).thenReturn(device);
            var provider = mock(DeviceMediaProvider.class);
            when(providers.require(kind)).thenReturn(provider);
            when(provider.available(serial)).thenReturn(true);
            when(provider.start(eq(serial), eq("1"), anyInt()))
                    .thenReturn(new DeviceMediaProvider.StreamHandle(serial, "1", "SDK"));
            streams.startLive(serial, "1");
            streams.startLive(serial, "1", 0);
            verify(provider).start(serial, "1", 1);
            verify(provider).start(serial, "1", 0);
        }
    }

    @Test
    void playbackNeverFallsBackToOtherOwner() {
        var manager = mock(RtpSessionManager.class);
        when(platform.sessionManager()).thenReturn(manager);
        var session = mock(RtpSession.class);
        when(session.getType()).thenReturn(MediaType.PLAYBACK);
        when(session.getChannelId()).thenReturn("1");
        when(manager.getByChannel("B", "1", MediaType.PLAYBACK)).thenReturn(session);
        assertNull(streams.playbackSession("A", "1"));
        assertSame(session, streams.playbackSession("B", "1"));
        verify(manager, never()).sessions();
    }

    @Test
    void parallelDownloadsOnlyStartOneRecorderAndReleaseOnce(@TempDir Path root) throws Exception {
        var service = mock(StreamService.class);
        var props = mock(Gb28181Properties.class);
        when(props.resolvedRecordRoot()).thenReturn(root.toString());
        var playback = spy(new PlaybackCoordinator());
        var downloads = new DownloadService(service, playback, props);
        var session = mock(RtpSession.class);
        var recorder = mock(RecordingService.class);
        String key = "B/1_playback";
        when(service.sessionByKey(key)).thenReturn(session);
        when(service.recordingService()).thenReturn(recorder);
        when(service.isReceiving(key)).thenReturn(true);
        when(session.getDeviceId()).thenReturn("B");
        when(session.getChannelId()).thenReturn("1");
        when(session.getSessionKey()).thenReturn(key);
        when(session.getZlmApp()).thenReturn("B");
        when(session.getStream()).thenReturn("1_playback");
        when(session.getType()).thenReturn(MediaType.REALTIME);
        assertThrows(BizException.class, () -> downloads.start(key, 30));
        when(session.getType()).thenReturn(MediaType.PLAYBACK);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var results = java.util.stream.IntStream.range(0, 16)
                    .mapToObj(i -> executor.submit(() -> downloads.start(key, 30))).toList();
            for (var future : results) assertEquals(key, future.get(5, TimeUnit.SECONDS));
        }
        verify(recorder).startRecordingStream(key, "B", "1_playback", 90);
        assertTrue(downloads.isDownloading("B", "1"));
        assertTrue(playback.downloading(key));
        assertFalse(downloads.isDownloading("A", "1"));
        downloads.cancel(key);
        downloads.cancel(key);
        verify(playback).release(key);
        assertFalse(playback.downloading(key));
        verify(service).stop("B", "1", MediaType.PLAYBACK);
        verify(recorder).stopRecording(key);
        assertFalse(downloads.isDownloading("B", "1"));
    }

    @Test
    void failedBackgroundProbesBackOffAndNeverUseDirectAddressAfterRegistration() {
        var access = mock(DeviceAccessRegistry.class);
        var registry = mock(DeviceRegisterRegistry.class);
        var service = new DeviceProvisionService(null, devices, access, registry);
        var provider = mock(io.github.rurulalanana.deviceaccess.DeviceAccessProvider.class);
        when(access.provider(DeviceKind.DAHUA)).thenReturn(java.util.Optional.of(provider));
        var d = new GbDevice();
        d.setSource("dahua");
        d.setDeviceId("D");
        d.setUsername("test");
        d.setPassword("test");
        d.setRemoteIp("127.0.0.1");
        d.setRemotePort(37777);
        when(devices.findDevice("D")).thenReturn(d);
        assertFalse(service.probeOnly("D"));
        assertFalse(service.probeOnly("D"));
        service.noteRegistered("D");
        assertFalse(service.probeOnly("D"));
        verify(provider, times(1)).probe(any());
        DeviceProvisionService.ProbeFailure previous = null;
        for (int seconds : List.of(60, 120, 240, 300, 300)) {
            previous = DeviceProvisionService.ProbeFailure.next(previous, 0L);
            assertEquals(TimeUnit.SECONDS.toNanos(seconds), previous.nextAttempt());
        }
    }

    @Test
    void startupSkipsEmptyBatchesAndSeparatesOnlineDevices() {
        // 模拟 Mapper 没有 Spring 初始化阶段，lambda 投影仍需要实体元数据。
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), GbDevice.class);
        var db = mock(io.github.rurulalanana.starter.mapper.GbDeviceMapper.class);
        var channels = mock(io.github.rurulalanana.starter.mapper.GbChannelMapper.class);
        var service = new DeviceService(db, channels, null, null, null, null);
        var a = new GbDevice();
        a.setDeviceId("A");
        a.setOnline(true);
        var b = new GbDevice();
        b.setDeviceId("B");
        b.setOnline(false);
        when(db.selectList(any())).thenReturn(List.of()).thenReturn(List.of(a)).thenReturn(List.of(a, b));
        assertEquals(0, service.resetStaleChannelStates());
        verifyNoInteractions(channels);
        service.resetStaleChannelStates();
        verify(channels, never()).resetByDeviceIds(any());
        service.resetStaleChannelStates();
        verify(channels).resetByDeviceIds(List.of("B"));
        verify(channels, times(2)).clearStreamIdsByDeviceIds(List.of("A"));
    }
}
