package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.deviceaccess.DeviceKind;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Function;

/** 按容器给出的优先级注册厂商策略。首个实现优先，发布后只读，遍历顺序固定。 */
@Slf4j
public final class DeviceProviderIndex {
    private DeviceProviderIndex() {}

    public static <T> Map<DeviceKind, T> build(Class<?> contract, Iterable<? extends T> providers,
                                                Function<T, DeviceKind> kindOf) {
        Map<DeviceKind, T> index = new EnumMap<>(DeviceKind.class);
        for (T provider : providers) {
            if (provider == null) continue;
            DeviceKind kind = kindOf.apply(provider);
            if (kind == null) continue;
            T first = index.putIfAbsent(kind, provider);
            if (first != null) {
                log.warn("{} 的 {} 实现重复，保留 {}，忽略 {}", contract.getSimpleName(), kind.code(),
                        first.getClass().getName(), provider.getClass().getName());
            }
        }
        if (!index.isEmpty()) log.info("已注册 {}: {}", contract.getSimpleName(), index.keySet());
        return Collections.unmodifiableMap(index);
    }
}
