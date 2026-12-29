package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.deviceaccess.DeviceExtension;
import io.github.rurulalanana.deviceaccess.DeviceKind;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 厂商扩展能力的统一分发器：按「接口 + kind」找实现。
 *
 * <p>为什么不像 {@code DeviceMediaRegistry} 那样每个契约一个注册表：
 * 扩展能力会越来越多（抓图、录像检索、预置位、配置、对讲…），
 * 每个都写一份注册表是纯样板。这里用一个泛型索引代替。
 *
 * <p>用法：
 * <pre>
 *   extensions.find(kind, DeviceSnapshot.class)
 *             .ifPresent(s -&gt; s.jpeg(deviceId, channelId));
 * </pre>
 * 查不到 = 该厂商不支持这项能力，调用方回落到通用路径或明确报不支持。
 */
@Component
public class DeviceExtensionRegistry {

    /** 接口类型 → (kind → 实现)。 */
    private final Map<Class<?>, Map<DeviceKind, DeviceExtension>> index = new HashMap<>();

    public DeviceExtensionRegistry(List<DeviceExtension> extensions) {
        Map<Class<?>, List<DeviceExtension>> byContract = new HashMap<>();
        for (DeviceExtension extension : extensions) {
            if (extension == null) continue;
            Set<Class<?>> contracts = new LinkedHashSet<>();
            collectContracts(extension.getClass(), contracts);
            for (Class<?> type : contracts) {
                byContract.computeIfAbsent(type, k -> new java.util.ArrayList<>()).add(extension);
            }
        }
        byContract.forEach((contract, providers) -> index.put(contract,
                DeviceProviderIndex.build(contract, providers, DeviceExtension::kind)));
    }

    /**
     * 取实现。
     *
     * @return 该厂商不支持这项能力时返回 {@link Optional#empty()}
     */
    public <T> Optional<T> find(DeviceKind kind, Class<T> contract) {
        if (kind == null || contract == null) {
            return Optional.empty();
        }
        Map<DeviceKind, DeviceExtension> byKind = index.get(contract);
        if (byKind == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(contract.cast(byKind.get(kind)));
    }

    /** 该厂商是否支持某项扩展能力。 */
    public boolean supports(DeviceKind kind, Class<?> contract) {
        return find(kind, contract).isPresent();
    }

    /**
     * 某项能力的全部实现（不区分厂商）。
     *
     * <p>用于「不针对具体设备、问所有厂商一遍」的场景，例如局域网发现 ——
     * 调用方并不知道要找哪家的设备，只能挨个问。
     */
    public <T> List<T> all(Class<T> contract) {
        Map<DeviceKind, DeviceExtension> byKind = index.get(contract);
        if (byKind == null || byKind.isEmpty()) {
            return List.of();
        }
        List<T> out = new java.util.ArrayList<>(byKind.size());
        for (Object impl : byKind.values()) {
            out.add(contract.cast(impl));
        }
        return out;
    }

    /** 子接口、父类以及 Spring 代理暴露的扩展能力均参与注册。菱形继承只注册一次。 */
    private static void collectContracts(Class<?> type, Set<Class<?>> out) {
        if (type == null || type == Object.class) return;
        for (Class<?> contract : type.getInterfaces()) {
            if (contract != DeviceExtension.class && DeviceExtension.class.isAssignableFrom(contract)
                    && out.add(contract)) {
                collectContracts(contract, out);
            }
        }
        collectContracts(type.getSuperclass(), out);
    }
}
