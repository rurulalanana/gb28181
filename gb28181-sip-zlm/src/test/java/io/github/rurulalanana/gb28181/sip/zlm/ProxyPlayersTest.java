package io.github.rurulalanana.gb28181.sip.zlm;

import com.aizuda.zlm4j.core.ZLMApi;
import com.aizuda.zlm4j.structure.MK_PROXY_PLAYER;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ProxyPlayersTest {
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicInteger releases = new AtomicInteger();
    private final AtomicInteger creations = new AtomicInteger();

    private ProxyPlayers players(Runnable play) {
        ZLMApi api = (ZLMApi) Proxy.newProxyInstance(ZLMApi.class.getClassLoader(),
                new Class<?>[]{ZLMApi.class}, (obj, method, args) -> {
                    switch (method.getName()) {
                        case "mk_proxy_player_create":
                            creations.incrementAndGet();
                            return new MK_PROXY_PLAYER();
                        case "mk_proxy_player_play":
                            play.run();
                            return null;
                        case "mk_proxy_player_release":
                            releases.incrementAndGet();
                            return null;
                        default: throw new AssertionError(method);
                    }
                });
        return new ProxyPlayers(() -> api, () -> "test", running::get, (a, s) -> {});
    }

    @Test
    public void failedPlayReleasesUnpublishedHandle() {
        var players = players(() -> { throw new UnsatisfiedLinkError("test"); });
        assertFalse(players.start("D", "1", "test", false));
        assertFalse(players.contains("D", "1"));
        players.stop("D", "1");
        assertEquals(1, releases.get());
    }

    @Test
    public void closingPlaybackDoesNotCloseLiveOrOtherDevices() {
        var players = players(() -> {});
        assertTrue(players.start("A", "1", "test", false));
        assertTrue(players.start("B", "1", "test", false));
        assertTrue(players.start("B", "1_playback", "test", false));
        assertTrue(players.start("B", "1_playback", "test", false));
        players.stop("B", "1_playback");
        players.stop("B", "1_playback");
        assertTrue(players.contains("A", "1"));
        assertTrue(players.contains("B", "1"));
        assertEquals(2, releases.get());
        running.set(false);
        players.releaseAll();
        assertEquals(4, releases.get());
        assertFalse(players.start("A", "1", "test", false));
        assertEquals(4, creations.get());
    }

    @Test
    public void shutdownWaitsForInFlightPlayer() throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var players = players(() -> {
            entered.countDown();
            try {
                assertTrue(proceed.await(4, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = pool.submit(() -> players.start("A", "1", "test", false));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            running.set(false);
            var shutdown = pool.submit(players::releaseAll);
            proceed.countDown();
            assertTrue(start.get(5, TimeUnit.SECONDS));
            shutdown.get(5, TimeUnit.SECONDS);
            assertEquals(1, releases.get());
            assertFalse(players.contains("A", "1"));
        } finally {
            proceed.countDown();
            pool.shutdownNow();
        }
    }
}
