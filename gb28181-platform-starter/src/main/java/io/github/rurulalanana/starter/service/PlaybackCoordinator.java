package io.github.rurulalanana.starter.service;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 同一通道的回放切换、控制和下载共用会话。互斥范围为单个应用上下文中的一个会话键。 */
@Component
final class PlaybackCoordinator {
    private final ChannelLocks locks = new ChannelLocks();
    private final Set<String> downloads = ConcurrentHashMap.newKeySet();

    <T> T with(String key, Supplier<T> operation) {
        return locks.with(key, operation);
    }

    void reserve(String key) {
        downloads.add(key);
    }

    void release(String key) {
        downloads.remove(key);
    }

    boolean downloading(String key) {
        return key != null && downloads.contains(key);
    }
}
