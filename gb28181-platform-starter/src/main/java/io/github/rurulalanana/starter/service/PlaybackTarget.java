package io.github.rurulalanana.starter.service;

import io.github.rurulalanana.gb28181.sip.zlm.RtpSession;
import io.github.rurulalanana.starter.entity.GbStream;

/** 已确认归属的回放。只有国标会话能接收 SIP INFO 或启动国标下载。 */
public sealed interface PlaybackTarget {
    String key();
    String device();
    String channel();

    record Sip(RtpSession session) implements PlaybackTarget {
        public String key() { return session.getSessionKey(); }
        public String device() { return session.getDeviceId(); }
        public String channel() { return session.getChannelId(); }
    }

    record Proxy(GbStream row) implements PlaybackTarget {
        public String key() { return row.getStreamKey(); }
        public String device() { return row.getDeviceId(); }
        public String channel() { return row.getChannelId(); }
    }
}
