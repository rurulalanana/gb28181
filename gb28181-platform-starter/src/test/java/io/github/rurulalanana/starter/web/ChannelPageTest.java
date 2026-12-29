package io.github.rurulalanana.starter.web;

import cn.dev33.satoken.stp.StpUtil;
import io.github.rurulalanana.starter.dto.ChannelListQuery;
import io.github.rurulalanana.starter.entity.GbChannel;
import io.github.rurulalanana.starter.entity.GbDevice;
import io.github.rurulalanana.starter.service.DeviceService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelPageTest {
    private static GbChannel channel(String device, String code) {
        GbChannel c = new GbChannel();
        c.setDeviceId(device);
        c.setChannelId(code);
        return c;
    }

    @Test
    void onlyLoadsDeviceDataForCurrentPage() {
        DeviceService devices = mock(DeviceService.class);
        var controller = new DeviceController(devices, null, null, null, null, null, null, null, null, null, null);
        var d = new GbDevice();
        d.setName("Recorder");
        d.setSource("dahua");
        var result = new com.baomidou.mybatisplus.extension.plugins.pagination.Page<GbChannel>(1, 2, 4);
        result.setRecords(List.of(channel("B", "1"), channel("C", "1")));
        when(devices.pageChannels(any())).thenReturn(result);
        when(devices.channelDevices(List.of("B", "C"))).thenReturn(Map.of("B", d));
        var query = new ChannelListQuery();
        query.setStart(1);
        query.setLimit(2);
        try (var login = mockStatic(StpUtil.class)) {
            var page = controller.channelList(query).getData();
            assertEquals(4, page.getChannelCount());
            assertEquals(2, page.getChannelList().size());
            assertEquals("Recorder", page.getChannelList().get(0).getDeviceName());
            assertEquals("C", page.getChannelList().get(1).getDeviceId());
            assertNull(page.getChannelList().get(1).getDeviceName());
            verify(devices).channelDevices(List.of("B", "C"));
            verify(devices, never()).findDevice(anyString());
        }
    }

    @Test
    void lookupUsesDeviceAndChannelTogether() {
        var devices = spy(new DeviceService(null, null, null, null, null, null));
        var expected = channel("B", "1");
        doReturn(expected).when(devices).findChannel("B", "1");
        doReturn(null).when(devices).findChannel("A", "1");
        assertSame(expected, devices.resolveChannel("B", "1"));
        assertNull(devices.resolveChannel("A", "1"));
        verify(devices, never()).findChannel("1");
        verify(devices, never()).findDevice("1");
    }
}
