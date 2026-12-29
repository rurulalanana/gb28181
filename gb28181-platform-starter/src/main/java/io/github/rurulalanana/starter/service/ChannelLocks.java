package io.github.rurulalanana.starter.service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** 同一会话的检查、创建与释放必须串行。等待者也持有引用，最后一人退出时回收锁。 */
final class ChannelLocks {
    private static final class Entry {
        final ReentrantLock lock = new ReentrantLock();
        int users;
    }
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    <T> T with(String key, Supplier<T> action) {
        Entry entry = entries.compute(key, (k, current) -> {
            Entry value = current == null ? new Entry() : current;
            value.users++;
            return value;
        });
        entry.lock.lock();
        try {
            return action.get();
        } finally {
            entry.lock.unlock();
            entries.computeIfPresent(key, (k, value) -> --value.users == 0 ? null : value);
        }
    }
}
