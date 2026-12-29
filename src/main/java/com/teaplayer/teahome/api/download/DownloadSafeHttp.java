package com.teaplayer.teahome.api.download;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

/**
 * Worker 专用的受控 HTTP 客户端：只访问公网单播、端口 80/443、禁止重定向和代理、DNS 钉扎。
 * 所有 HLS 清单、变体、分片、init 段都必须经过这里，禁止把远程 URL 交给 ffmpeg。
 */
@Component
public class DownloadSafeHttp {

    private static final Set<Integer> ALLOWED_PORTS = Set.of(80, 443);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(45);
    private static final String USER_AGENT = "TeaHomeDownloader/0.1 (+lan)";

    private final CloseableHttpClient http;

    public DownloadSafeHttp() {
        ConnectionConfig connection = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.of(CONNECT_TIMEOUT))
                .setSocketTimeout(Timeout.of(RESPONSE_TIMEOUT))
                .build();
        PoolingHttpClientConnectionManager manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new PublicDnsResolver())
                .setDefaultConnectionConfig(connection)
                .setMaxConnTotal(32)
                .setMaxConnPerRoute(8)
                .setConnectionTimeToLive(TimeValue.ofSeconds(120))
                .setValidateAfterInactivity(TimeValue.ofSeconds(10))
                .build();
        this.http = HttpClients.custom()
                .setConnectionManager(manager)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(10))
                        .setResponseTimeout(Timeout.of(RESPONSE_TIMEOUT))
                        .setRedirectsEnabled(false)
                        .build())
                .build();
    }

    /** 发送客户端提交的 Referer/Origin/User-Agent（已由 DownloadRequestHeaders 白名单校验）；默认 UA 兜底。 */
    private static void applyHeaders(HttpGet get, Map<String, String> headers) {
        String ua = USER_AGENT;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(e.getKey()) && e.getValue() != null && !e.getValue().isBlank()) {
                    ua = e.getValue();
                }
            }
        }
        get.setHeader("User-Agent", ua);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (("Referer".equalsIgnoreCase(e.getKey()) || "Origin".equalsIgnoreCase(e.getKey()))
                        && e.getValue() != null && !e.getValue().isBlank()) {
                    get.setHeader(e.getKey(), e.getValue());
                }
            }
        }
        get.setHeader("Accept", "*/*");
    }

    public static URI checkedUri(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (RuntimeException e) {
            throw new DownloadFailure("E_DL_URL_INVALID", "链接不合法", false);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new DownloadFailure("E_DL_URL_INVALID", "只支持 http/https 链接", false);
        }
        if (uri.getRawUserInfo() != null) {
            throw new DownloadFailure("E_DL_URL_BLOCKED", "链接不能包含账号信息", false);
        }
        int port = uri.getPort();
        if (port != -1 && !ALLOWED_PORTS.contains(port)) {
            throw new DownloadFailure("E_DL_URL_BLOCKED", "链接端口不被允许", false);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new DownloadFailure("E_DL_URL_INVALID", "链接缺少主机名", false);
        }
        if (blockedHostname(host)) {
            throw new DownloadFailure("E_DL_URL_BLOCKED", "链接主机不被允许", false);
        }
        return uri;
    }

    public String fetchText(String url, long maxBytes) {
        return fetchText(url, maxBytes, Map.of());
    }

    public String fetchText(String url, long maxBytes, Map<String, String> headers) {
        URI uri = checkedUri(url);
        HttpGet get = new HttpGet(uri);
        applyHeaders(get, headers);
        try (CloseableHttpResponse response = http.execute(get)) {
            int status = response.getCode();
            if (status >= 300 && status < 400) {
                throw new DownloadFailure("E_DL_UPSTREAM_REDIRECT", "源站返回了重定向", false);
            }
            if (status != 200) {
                boolean retryable = status == 408 || status == 429 || status >= 500;
                throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站返回 " + status, retryable);
            }
            HttpEntity entity = response.getEntity();
            if (entity == null) {
                throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站没有响应体", true);
            }
            long length = entity.getContentLength();
            if (length > maxBytes) {
                throw new DownloadFailure("E_DL_PLAYLIST_TOO_LARGE", "清单过大", false);
            }
            try (InputStream in = entity.getContent()) {
                byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE, maxBytes + 1));
                if (bytes.length > maxBytes) {
                    throw new DownloadFailure("E_DL_PLAYLIST_TOO_LARGE", "清单过大", false);
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "抓取源站失败", true);
        }
    }

    /** 下载到目标文件（先写 .part 再原子替换）；返回字节数。 */
    public long fetchToFile(String url, Path target, long maxBytes, String range) {
        return fetchToFile(url, target, maxBytes, range, Map.of());
    }

    public long fetchToFile(String url, Path target, long maxBytes, String range, Map<String, String> headers) {
        URI uri = checkedUri(url);
        HttpGet get = new HttpGet(uri);
        applyHeaders(get, headers);
        if (range != null && !range.isBlank()) {
            get.setHeader("Range", range);
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try {
            Files.createDirectories(target.getParent());
            try (CloseableHttpResponse response = http.execute(get)) {
                int status = response.getCode();
                if (status >= 300 && status < 400) {
                    throw new DownloadFailure("E_DL_UPSTREAM_REDIRECT", "源站返回了重定向", false);
                }
                if (range != null && !range.isBlank() && status != 206) {
                    throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站不支持 Range 请求", true);
                }
                boolean partial = status == 206 && range != null;
                if (status != 200 && !partial) {
                    boolean retryable = status == 408 || status == 429 || status >= 500;
                    throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站返回 " + status, retryable);
                }
                if (partial) {
                    String contentRange = response.getFirstHeader("Content-Range") == null
                            ? "" : response.getFirstHeader("Content-Range").getValue();
                    if (!rangeResponseMatches(range, contentRange)) {
                        throw new DownloadFailure("E_DL_SEGMENT_REJECTED",
                                "源站返回的分片范围与请求不一致", false);
                    }
                }
                HttpEntity entity = response.getEntity();
                if (entity == null) {
                    throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站没有响应体", true);
                }
                long declared = entity.getContentLength();
                if (declared > maxBytes) {
                    throw new DownloadFailure("E_DL_SEGMENT_TOO_LARGE", "分片过大", false);
                }
                long total = 0;
                try (InputStream in = entity.getContent();
                     OutputStream out = Files.newOutputStream(part)) {
                    byte[] buf = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buf)) >= 0) {
                        total += read;
                        if (total > maxBytes) {
                            throw new DownloadFailure("E_DL_SEGMENT_TOO_LARGE", "分片过大", false);
                        }
                        out.write(buf, 0, read);
                    }
                }
                if (total == 0) {
                    throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "源站返回空内容", true);
                }
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                return total;
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // best effort
            }
            throw new DownloadFailure("E_DL_UPSTREAM_ERROR", "抓取分片失败", true);
        } catch (DownloadFailure e) {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // best effort
            }
            throw e;
        }
    }

    private static boolean blockedHostname(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(lower) || lower.endsWith(".local") || lower.endsWith(".internal")
                || lower.endsWith(".localhost") || lower.contains("..");
    }

    private static boolean rangeResponseMatches(String requestedRange, String contentRange) {
        if (requestedRange == null || contentRange == null) {
            return false;
        }
        String requested = requestedRange.trim().toLowerCase(Locale.ROOT);
        String actual = contentRange.trim().toLowerCase(Locale.ROOT);
        if (!requested.startsWith("bytes=") || !actual.startsWith("bytes ")) {
            return false;
        }
        String spec = requested.substring("bytes=".length()).trim();
        String[] parts = spec.split("-", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return false;
        }
        String expectedPrefix = "bytes " + parts[0] + "-" + parts[1] + "/";
        if (actual.startsWith(expectedPrefix)) {
            return true;
        }
        // 源站可能按资源总长度截断末端；至少要求起点一致，且结束点覆盖请求结束。
        String body = actual.substring("bytes ".length());
        int slash = body.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String span = body.substring(0, slash);
        String[] spanParts = span.split("-", -1);
        if (spanParts.length != 2) {
            return false;
        }
        try {
            long start = Long.parseLong(spanParts[0]);
            long end = Long.parseLong(spanParts[1]);
            long wantStart = Long.parseLong(parts[0]);
            long wantEnd = Long.parseLong(parts[1]);
            return start == wantStart && end >= wantEnd;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static final class DownloadFailure extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public DownloadFailure(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }

        public String code() {
            return code;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    static final class PublicDnsResolver implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (host == null || host.isBlank() || blockedHostname(host)) {
                throw new UnknownHostException("host blocked");
            }
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw new UnknownHostException("host not resolved");
            }
            if (addresses.length == 0) {
                throw new UnknownHostException("host not resolved");
            }
            for (InetAddress address : addresses) {
                if (!isPublic(address)) {
                    throw new UnknownHostException("host not public");
                }
            }
            return addresses;
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }

        private static boolean isPublic(InetAddress address) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                    || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                    || address.isMulticastAddress()) {
                return false;
            }
            byte[] raw = address.getAddress();
            if (raw.length == 4) {
                int a = raw[0] & 0xFF;
                int b = raw[1] & 0xFF;
                return !(a == 0 || a == 10 || a == 127 || (a == 172 && b >= 16 && b <= 31)
                        || (a == 192 && b == 168) || (a == 169 && b == 254)
                        || (a == 100 && b >= 64 && b <= 127)
                        || (a == 198 && (b == 18 || b == 19)) || a >= 224);
            }
            String text = address.getHostAddress().toLowerCase(Locale.ROOT);
            return !(text.startsWith("fc") || text.startsWith("fd") || text.startsWith("fe80")
                    || text.equals("::") || text.equals("::1") || text.startsWith("ff"));
        }
    }
}
