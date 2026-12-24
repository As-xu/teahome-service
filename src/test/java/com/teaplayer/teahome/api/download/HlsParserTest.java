package com.teaplayer.teahome.api.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HlsParserTest {

    @Test
    void picksHighestBandwidthVariant() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
                low/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720
                high/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480
                mid/index.m3u8
                """;
        assertEquals("https://cdn.example.com/high/index.m3u8",
                HlsParser.bestVariant(master, "https://cdn.example.com/master.m3u8"));
    }

    @Test
    void rejectsSeparateAudioRendition() {
        String master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000,AUDIO="audio"
                video.m3u8
                """;
        var error = assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> HlsParser.bestVariant(master, "https://cdn.example.com/master.m3u8"));
        assertEquals("E_DL_AUDIO_RENDITION_UNSUPPORTED", error.code());
    }

    @Test
    void parsesFmp4MediaPlaylistWithMapAndByterange() {
        String playlist = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:4
                #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
                #EXTINF:4.0,
                #EXT-X-BYTERANGE:120000@720
                seg1.m4s
                #EXTINF:3.5,
                seg2.m4s
                #EXT-X-ENDLIST
                """;
        var media = HlsParser.parseMedia(playlist, "https://cdn.example.com/media/index.m3u8", 100, 600);
        assertEquals(2, media.segments().size());
        assertEquals(7.5, media.durationSeconds());
        assertTrue(media.fmp4());
        assertEquals("https://cdn.example.com/media/init.mp4", media.mapUrl());
        assertEquals(0L, media.mapRangeStart());
        assertEquals(720L, media.mapRangeLength());
        assertEquals("https://cdn.example.com/media/seg1.m4s", media.segments().get(0).url());
        assertEquals(720L, media.segments().get(0).rangeStart());
        assertEquals(120000L, media.segments().get(0).rangeLength());
        assertNull(media.segments().get(1).rangeStart());
    }

    @Test
    void rejectsLivePlaylist() {
        String playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.0,
                seg1.ts
                """;
        var error = assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> HlsParser.parseMedia(playlist, "https://cdn.example.com/live.m3u8", 100, 600));
        assertEquals("E_DL_LIVE_UNSUPPORTED", error.code());
    }

    @Test
    void parsesAes128EncryptedPlaylist() {
        String playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
                #EXTINF:4.0,
                seg1.ts
                #EXT-X-ENDLIST
                """;
        var media = HlsParser.parseMedia(playlist, "https://cdn.example.com/enc.m3u8", 100, 600);
        assertEquals("https://cdn.example.com/key.bin", media.segments().get(0).key().url());
        assertEquals("AES-128", media.segments().get(0).key().method());
        assertEquals(0L, media.segments().get(0).sequence());
        assertEquals("", media.segments().get(0).key().ivHex());
    }

    @Test
    void rejectsUnsupportedEncryptionMethod() {
        String playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="key.bin"
                #EXTINF:4.0,
                seg1.ts
                #EXT-X-ENDLIST
                """;
        var error = assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> HlsParser.parseMedia(playlist, "https://cdn.example.com/enc.m3u8", 100, 600));
        assertEquals("E_DL_ENCRYPTED_UNSUPPORTED", error.code());
    }

    @Test
    void rejectsTooManySegments() {
        String playlist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.0,
                seg1.ts
                #EXTINF:4.0,
                seg2.ts
                #EXT-X-ENDLIST
                """;
        var error = assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> HlsParser.parseMedia(playlist, "https://cdn.example.com/a.m3u8", 1, 600));
        assertEquals("E_DL_TOO_MANY_SEGMENTS", error.code());
        assertFalse(error.retryable());
    }
}
