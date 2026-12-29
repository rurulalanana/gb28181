package io.github.rurulalanana.starter.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaLocationTest {

    private final Pattern media = Pattern.compile(TlsCertificateService.MEDIA_LOCATION);

    @Test
    void proxiesZlmSinglePortAndPerDevicePaths() {
        for (String path : List.of("/rtp/cam_1.live.flv", "/rtp/cam_1/hls.m3u8",
                "/cam/1.live.flv", "/cam/1/hls.m3u8", "/cam/1/2026/12/28/0001.ts",
                "/cam/1_playback/0002.m4s")) {
            assertTrue(media.matcher(path).find(), path);
        }
    }

    @Test
    void leavesPlatformAndRecordPathsAlone() {
        for (String path : List.of("/api/v1/stream/start", "/api/v1/test/0001.ts",
                "/record/a/b/segment.ts", "/assets/js/app.ts", "/play", "/share/id",
                "/cam/1.live.flv.txt", "/cam/1/hls.m3u8/other")) {
            assertFalse(media.matcher(path).find(), path);
        }
    }
}
