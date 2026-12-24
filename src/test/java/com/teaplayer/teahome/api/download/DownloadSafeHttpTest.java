package com.teaplayer.teahome.api.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import org.junit.jupiter.api.Test;

class DownloadSafeHttpTest {

    @Test
    void acceptsPublicHttpsUrl() {
        URI uri = DownloadSafeHttp.checkedUri("https://cdn.example.com/master.m3u8?token=a");
        assertEquals("cdn.example.com", uri.getHost());
        assertTrue(uri.getScheme().equals("https"));
    }

    @Test
    void rejectsUserInfoAndNonHttpSchemes() {
        assertEquals("E_DL_URL_BLOCKED", assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> DownloadSafeHttp.checkedUri("https://user:pass@cdn.example.com/a.m3u8")).code());
        assertEquals("E_DL_URL_INVALID", assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> DownloadSafeHttp.checkedUri("file:///tmp/a.m3u8")).code());
    }

    @Test
    void rejectsLocalhostAndUnusualPorts() {
        assertEquals("E_DL_URL_BLOCKED", assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> DownloadSafeHttp.checkedUri("https://localhost/a.m3u8")).code());
        assertEquals("E_DL_URL_BLOCKED", assertThrows(DownloadSafeHttp.DownloadFailure.class,
                () -> DownloadSafeHttp.checkedUri("https://cdn.example.com:8443/a.m3u8")).code());
    }
}
