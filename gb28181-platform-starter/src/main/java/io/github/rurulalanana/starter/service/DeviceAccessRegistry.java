package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.deviceaccess.DeviceAccessProvider;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 接入方式 → 实现的注册表。
 *
 * <p>首次访问才解析 SDK。正常路径沿用容器排序；可选模块加载失败时，
 * 逐个加载其余实现，避免一个厂商的原生依赖缺失导致其他厂商也不可用。
 *
 * <h3>为什么不在这里查数据库判类型</h3>
 * 调用方本来就要查设备（否则拿不到 IP/端口/凭据），顺手把 {@code source}
 * 传进来即可。这里再查一次会引入 {@code DeviceService} → 注册表 →
 * {@code DeviceService} 的循环依赖。
 */
@Slf4j
@Component
public class DeviceAccessRegistry {

    private final ListableBeanFactory beans;
    /** 惰性构建的映射表：首次使用时解析，之后直接用。 */
    private volatile Map<DeviceKind, DeviceAccessProvider> index;

    public DeviceAccessRegistry(ListableBeanFactory beans) {
        this.beans = beans;
    }

    /**
     * 取某接入方式的实现。
     *
     * @return 国标、或对应 provider 未装（SDK 缺失）时返回 {@link Optional#empty()}
     */
    public Optional<DeviceAccessProvider> provider(DeviceKind kind) {
        if (kind == null || kind == DeviceKind.GB28181) {
            // 国标走平台原生链路，没有 SPI 实现
            return Optional.empty();
        }
        return Optional.ofNullable(index().get(kind));
    }

    /** 该接入方式当前是否可用（供接口层给出明确提示）。 */
    public boolean available(DeviceKind kind) {
        return provider(kind).isPresent();
    }

    /**
     * 取实现，否则给出可操作的错误信息。
     *
     * <p>错误信息必须说清「缺什么」，否则运维只会看到一句
     * 「不支持该设备类型」，无从下手。
     */
    public DeviceAccessProvider require(DeviceKind kind) {
        return provider(kind).orElseThrow(() -> new IllegalStateException(
                "设备接入方式 " + (kind == null ? "未知" : kind.code()) + " 不可用，请检查对应的 SDK 模块"));
    }

    private Map<DeviceKind, DeviceAccessProvider> index() {
        Map<DeviceKind, DeviceAccessProvider> m = index;
        if (m != null) {
            return m;
        }
        synchronized (this) {
            if (index != null) {
                return index;
            }
            var built = DeviceProviderIndex.build(DeviceAccessProvider.class, load(), DeviceAccessProvider::kind);
            index = built;
            return built;
        }
    }

    private List<DeviceAccessProvider> load() {
        try {
            return beans.getBeanProvider(DeviceAccessProvider.class).orderedStream().toList();
        } catch (RuntimeException | LinkageError e) {
            log.warn("批量加载设备接入实现失败，改为独立加载", e);
        }
        List<DeviceAccessProvider> loaded = new ArrayList<>();
        for (String name : beans.getBeanNamesForType(DeviceAccessProvider.class, true, false)) {
            try {
                loaded.add(beans.getBean(name, DeviceAccessProvider.class));
            } catch (RuntimeException | LinkageError e) {
                log.warn("跳过不可用的设备接入实现 {}", name, e);
            }
        }
        AnnotationAwareOrderComparator.sort(loaded);
        return loaded;
    }
}
