package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.deviceaccess.DeviceAccessProvider;
import io.github.rurulalanana.deviceaccess.DeviceExtension;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import io.github.rurulalanana.deviceaccess.DeviceMediaProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeviceProviderIndexTest {
    interface Capture extends DeviceExtension {}
    interface First extends Capture {}
    interface Second extends Capture {}
    static class Base implements First, Second {
        public DeviceKind kind() { return DeviceKind.DAHUA; }
    }
    static class Derived extends Base {}

    @Test
    void registersInheritedAndDiamondContractsOnce() {
        var provider = new Derived();
        var registry = new DeviceExtensionRegistry(List.of(provider));
        for (var type : List.of(Capture.class, First.class, Second.class)) {
            assertSame(provider, registry.find(DeviceKind.DAHUA, type).orElseThrow());
            assertEquals(List.of(provider), registry.all(type));
        }
        assertFalse(registry.supports(DeviceKind.DAHUA, DeviceExtension.class));
        assertFalse(registry.supports(DeviceKind.HIKVISION, Capture.class));
    }

    @Test
    void retainsPriorityAndFreezesIndex() {
        var first = mock(DeviceMediaProvider.class);
        var second = mock(DeviceMediaProvider.class);
        when(first.kind()).thenReturn(DeviceKind.HIKVISION);
        when(second.kind()).thenReturn(DeviceKind.HIKVISION);
        var index = DeviceProviderIndex.build(DeviceMediaProvider.class,
                List.of(first, second), DeviceMediaProvider::kind);
        assertSame(first, index.get(DeviceKind.HIKVISION));
        assertThrows(UnsupportedOperationException.class, index::clear);
    }

    @Test
    void failingOptionalSdkDoesNotDisableOtherProviders() {
        var beans = new DefaultListableBeanFactory();
        var attempts = new AtomicInteger();
        beans.registerBeanDefinition("missing", new RootBeanDefinition(DeviceAccessProvider.class, () -> {
            attempts.incrementAndGet();
            throw new UnsatisfiedLinkError("missing test sdk");
        }));
        var provider = mock(DeviceAccessProvider.class);
        when(provider.kind()).thenReturn(DeviceKind.DAHUA);
        beans.registerSingleton("healthy", provider);
        var registry = new DeviceAccessRegistry(beans);
        assertFalse(registry.available(DeviceKind.GB28181));
        assertEquals(0, attempts.get());
        assertSame(provider, registry.require(DeviceKind.DAHUA));
        int initial = attempts.get();
        assertTrue(initial > 0);
        assertFalse(registry.available(DeviceKind.HIKVISION));
        assertEquals(initial, attempts.get());
    }
}
