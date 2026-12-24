package com.teaplayer.teahome.api.download;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Phase 1 HLS 解析：支持未加密与 AES-128(CBC) 点播、单变体音画复用、TS 或 fMP4(MAP) 清单。 */
public final class HlsParser {

    private static final Pattern ATTR = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    private HlsParser() {
    }

    public record Variant(String url, long bandwidth) {
    }

    public record KeyInfo(String method, String url, String ivHex) {
    }

    public record Segment(String url, double duration, Long rangeStart, Long rangeLength,
                          KeyInfo key, long sequence) {
    }

    public record Media(String playlistUrl, List<Segment> segments, String mapUrl,
                        Long mapRangeStart, Long mapRangeLength, double durationSeconds,
                        boolean fmp4) {
    }

    public static boolean isMaster(String text) {
        return text.contains("#EXT-X-STREAM-INF");
    }

    public static String bestVariant(String text, String baseUrl) {
        List<Variant> variants = new ArrayList<>();
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) {
                continue;
            }
            String attrs = line.substring("#EXT-X-STREAM-INF:".length());
            if (!attr(attrs, "AUDIO").isEmpty()) {
                throw new DownloadSafeHttp.DownloadFailure(
                        "E_DL_AUDIO_RENDITION_UNSUPPORTED", "分离音轨暂不支持", false);
            }
            String next = nextUri(lines, i + 1);
            if (next == null) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "master 缺少变体 URI", false);
            }
            long bandwidth = parseLong(attr(attrs, "BANDWIDTH"), 0L);
            String resolved = resolve(baseUrl, next);
            variants.add(new Variant(resolved, bandwidth));
        }
        if (variants.isEmpty()) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "master 没有可用变体", false);
        }
        return variants.stream().max((a, b) -> Long.compare(a.bandwidth(), b.bandwidth()))
                .map(Variant::url).orElseThrow();
    }

    public static Media parseMedia(String text, String playlistUrl, int maxSegments, int maxDurationSeconds) {
        if (text == null || !text.stripLeading().startsWith("#EXTM3U")) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "清单格式不正确", false);
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n");
        if (!normalized.contains("#EXT-X-ENDLIST")) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_LIVE_UNSUPPORTED", "直播清单暂不支持", false);
        }
        if (normalized.contains("#EXT-X-DEFINE")) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_HLS_UNSUPPORTED", "清单使用了变量定义", false);
        }
        if (normalized.contains("#EXT-X-SESSION-KEY")) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_ENCRYPTED_UNSUPPORTED", "SESSION-KEY 加密暂不支持服务端下载", false);
        }
        if (normalized.contains("#EXT-X-MEDIA:")) {
            throw new DownloadSafeHttp.DownloadFailure(
                    "E_DL_AUDIO_RENDITION_UNSUPPORTED", "分离音轨暂不支持", false);
        }
        List<Segment> segments = new ArrayList<>();
        String mapUrl = null;
        Long mapStart = null;
        Long mapLength = null;
        double totalDuration = 0;
        double pendingDuration = -1;
        String pendingByterange = null;
        boolean hasM4s = false;
        KeyInfo currentKey = null;
        long mediaSequence = 0;
        long sequence = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    mediaSequence = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                    if (mediaSequence < 0) {
                        throw new NumberFormatException();
                    }
                } catch (NumberFormatException e) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "MEDIA-SEQUENCE 不合法", false);
                }
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                String attrs = line.substring("#EXT-X-KEY:".length());
                String method = attr(attrs, "METHOD").trim().toUpperCase(Locale.ROOT);
                if (method.isEmpty() || "NONE".equals(method)) {
                    currentKey = null;
                    continue;
                }
                if (!"AES-128".equals(method)) {
                    throw new DownloadSafeHttp.DownloadFailure(
                            "E_DL_ENCRYPTED_UNSUPPORTED", "仅支持 AES-128 加密的 HLS", false);
                }
                String uri = unquote(attr(attrs, "URI")).trim();
                if (uri.isEmpty()) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "加密清单缺少密钥 URI", false);
                }
                String iv = unquote(attr(attrs, "IV")).trim();
                if (!iv.isEmpty() && !iv.matches("(?i)^0x[0-9a-f]{32}$")) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "加密 IV 不合法", false);
                }
                currentKey = new KeyInfo("AES-128", resolve(playlistUrl, uri), iv);
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                String value = line.substring("#EXTINF:".length());
                int comma = value.indexOf(',');
                if (comma >= 0) {
                    value = value.substring(0, comma);
                }
                try {
                    pendingDuration = Double.parseDouble(value.trim());
                } catch (NumberFormatException e) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "EXTINF 不合法", false);
                }
                if (pendingDuration < 0) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "EXTINF 不合法", false);
                }
                continue;
            }
            if (line.startsWith("#EXT-X-MAP:")) {
                if (mapUrl != null) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_HLS_UNSUPPORTED", "多 MAP 暂不支持", false);
                }
                String attrs = line.substring("#EXT-X-MAP:".length());
                String uri = unquote(attr(attrs, "URI"));
                if (uri.isBlank()) {
                    throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "MAP 缺少 URI", false);
                }
                mapUrl = resolve(playlistUrl, uri);
                Long[] range = parseByterange(attr(attrs, "BYTERANGE"));
                if (range != null) {
                    mapStart = range[0];
                    mapLength = range[1];
                }
                hasM4s = true;
                continue;
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                pendingByterange = line.substring("#EXT-X-BYTERANGE:".length()).trim();
                continue;
            }
            if (line.startsWith("#")) {
                String tag = line.contains(":") ? line.substring(0, line.indexOf(':')) : line;
                if (line.contains("URI=") && !tag.equals("#EXT-X-MAP") && !tag.equals("#EXT-X-KEY")
                        && !tag.equals("#EXT-X-SESSION-KEY") && !tag.equals("#EXT-X-I-FRAME-STREAM-INF")
                        && !tag.equals("#EXT-X-MEDIA")) {
                    throw new DownloadSafeHttp.DownloadFailure(
                            "E_DL_HLS_UNSUPPORTED", "清单包含不支持的 URI 标签", false);
                }
                continue;
            }
            if (pendingDuration < 0) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "分片缺少 EXTINF", false);
            }
            String url = resolve(playlistUrl, line);
            if (url.toLowerCase(Locale.ROOT).contains(".m4s")) {
                hasM4s = true;
            }
            Long[] range = pendingByterange == null ? null : parseByterange(pendingByterange);
            segments.add(new Segment(url, pendingDuration, range == null ? null : range[0],
                    range == null ? null : range[1], currentKey, mediaSequence + sequence));
            sequence++;
            totalDuration += pendingDuration;
            pendingDuration = -1;
            pendingByterange = null;
            if (segments.size() > maxSegments) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_TOO_MANY_SEGMENTS", "分片数量超过上限", false);
            }
            if (totalDuration > maxDurationSeconds) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_TOO_LONG", "视频时长超过上限", false);
            }
        }
        if (segments.isEmpty()) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "清单没有分片", false);
        }
        if (hasM4s && currentKey != null) {
            throw new DownloadSafeHttp.DownloadFailure(
                    "E_DL_ENCRYPTED_UNSUPPORTED", "加密 fMP4 暂不支持服务端下载", false);
        }
        return new Media(playlistUrl, segments, mapUrl, mapStart, mapLength, totalDuration, hasM4s);
    }

    private static String nextUri(String[] lines, int from) {
        for (int i = from; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.isEmpty() && !line.startsWith("#")) {
                return line;
            }
        }
        return null;
    }

    private static String resolve(String baseUrl, String reference) {
        try {
            String encoded = reference.replace(" ", "%20");
            URI base = URI.create(baseUrl);
            URI resolved = base.resolve(encoded);
            String value = resolved.toString();
            DownloadSafeHttp.checkedUri(value);
            return value;
        } catch (DownloadSafeHttp.DownloadFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "清单 URI 不合法", false);
        }
    }

    private static Long[] parseByterange(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = unquote(value).trim();
        if (trimmed.contains(",")) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_HLS_UNSUPPORTED", "多区间 BYTERANGE 暂不支持", false);
        }
        String[] parts = trimmed.split("@", -1);
        if (parts.length == 2) {
            try {
                long length = Long.parseLong(parts[0]);
                long start = Long.parseLong(parts[1]);
                if (length <= 0 || start < 0) {
                    throw new NumberFormatException();
                }
                return new Long[]{start, length};
            } catch (NumberFormatException e) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_PLAYLIST_INVALID", "BYTERANGE 不合法", false);
            }
        }
        // 文档 Phase 1 只支持单区间；无 @offset 的 BYTERANGE 依赖上一区间，拒绝。
        throw new DownloadSafeHttp.DownloadFailure("E_DL_HLS_UNSUPPORTED", "不支持的 BYTERANGE", false);
    }

    private static String attr(String attrs, String name) {
        Matcher m = ATTR.matcher(attrs);
        while (m.find()) {
            if (m.group(1).equals(name)) {
                return unquote(m.group(2).trim());
            }
        }
        return "";
    }

    private static String unquote(String value) {
        String v = value == null ? "" : value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
