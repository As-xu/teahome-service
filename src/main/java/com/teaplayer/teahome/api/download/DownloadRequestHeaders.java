package com.teaplayer.teahome.api.download;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 客户端提交远程下载时附带的播放请求头。只允许 Referer / Origin / User-Agent 三个字段；
 * 落库为 JSON 文本，worker 抓取清单/密钥/init/分片时原样发送，用来通过需要来源校验的 CDN。
 */
public final class DownloadRequestHeaders {

    public static final int MAX_HEADERS = 3;
    public static final int MAX_VALUE_LEN = 1024;
    private static final Map<String, String> CANONICAL = Map.of(
            "referer", "Referer",
            "origin", "Origin",
            "user-agent", "User-Agent");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DownloadRequestHeaders() {
    }

    /** 校验并规范化；非法输入抛 IllegalArgumentException（Service 转成 400 E_DL_BAD_REQUEST）。 */
    public static Map<String, String> normalize(Map<String, String> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        if (input.size() > MAX_HEADERS) {
            throw new IllegalArgumentException("headers 字段过多");
        }
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : input.entrySet()) {
            String key = e.getKey() == null ? null
                    : CANONICAL.get(e.getKey().trim().toLowerCase(Locale.ROOT));
            if (key == null) {
                throw new IllegalArgumentException("headers 含不支持的字段");
            }
            String value = e.getValue() == null ? "" : e.getValue().trim();
            if (value.isEmpty() || value.length() > MAX_VALUE_LEN
                    || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf(0) >= 0) {
                throw new IllegalArgumentException("headers 字段值不合法");
            }
            out.put(key, value);
        }
        return out;
    }

    public static String toJson(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(e.getKey()).append("\":\"");
            for (int i = 0; i < e.getValue().length(); i++) {
                char c = e.getValue().charAt(i);
                if (c == '"' || c == '\\') {
                    sb.append('\\');
                }
                sb.append(c);
            }
            sb.append('"');
        }
        return sb.append('}').toString();
    }

    public static Map<String, String> parse(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            LinkedHashMap<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String key = CANONICAL.get(e.getKey().toLowerCase(Locale.ROOT));
                if (key != null) {
                    out.put(key, e.getValue().asString(""));
                }
            }
            return out;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }
}
