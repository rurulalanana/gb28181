package io.github.rurulalanana.gb28181.sip.zlm;

import com.aizuda.zlm4j.core.ZLMApi;
import com.aizuda.zlm4j.structure.MK_PROXY_PLAYER;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 管理 ZLM 原生代理句柄。从创建到释放只允许一个所有者，日志不记录含凭据的地址。 */
final class ProxyPlayers {
    private static final Logger log = LoggerFactory.getLogger(ProxyPlayers.class);
    private final Map<Key, MK_PROXY_PLAYER> players = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[64];
    private final Supplier<ZLMApi> api;
    private final Supplier<String> vhost;
    private final BooleanSupplier running;
    private final BiConsumer<String, String> closeSource;

    private record Key(String app, String stream) {}

    ProxyPlayers(Supplier<ZLMApi> api, Supplier<String> vhost, BooleanSupplier running,
                 BiConsumer<String, String> closeSource) {
        this.api = api;
        this.vhost = vhost;
        this.running = running;
        this.closeSource = closeSource;
        java.util.Arrays.setAll(locks, i -> new Object());
    }

    private Object lock(Key key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    boolean isEmpty() {
        return players.isEmpty();
    }

    boolean contains(String app, String stream) {
        return players.containsKey(new Key(app, stream));
    }

    boolean start(String app, String stream, String url, boolean enableMp4) {
        Key key = new Key(app, stream);
        synchronized (lock(key)) {
            if (!running.getAsBoolean()) return false;
            // 旧玩家持有拉流会话，需要先释放再关源，避免两路玩家争用同一媒体源。
            release(players.remove(key));
            closeSource.accept(app, stream);
            ZLMApi nativeApi = api.get();
            MK_PROXY_PLAYER player = nativeApi.mk_proxy_player_create(vhost.get(), app, stream, 0, enableMp4 ? 1 : 0);
            if (player == null) {
                log.warn("ZLM 创建代理播放器失败: {}/{}", app, stream);
                return false;
            }
            try {
                nativeApi.mk_proxy_player_play(player, url);
                players.put(key, player);
                return true;
            } catch (RuntimeException | LinkageError e) {
                log.warn("ZLM 代理拉流失败: {}/{} ({})", app, stream, e.getClass().getSimpleName());
                return false;
            } finally {
                if (players.get(key) != player) release(player);
            }
        }
    }

    void stop(String app, String stream) {
        Key key = new Key(app, stream);
        synchronized (lock(key)) {
            release(players.remove(key));
        }
    }

    /** 外层先关闭 running 开关。逐个等待在途 start，不能仅遍历当时已登记的句柄。 */
    void releaseAll() {
        for (Object stripe : locks) {
            synchronized (stripe) {
                // 获取锁后，此分片停机前的创建已全部完成。
            }
        }
        players.forEach((key, player) -> stop(key.app, key.stream));
    }

    private void release(MK_PROXY_PLAYER player) {
        if (player == null) return;
        try {
            api.get().mk_proxy_player_release(player);
        } catch (RuntimeException | LinkageError e) {
            log.warn("释放 ZLM 代理播放器失败 ({})", e.getClass().getSimpleName());
        }
    }
}
