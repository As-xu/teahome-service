package com.teaplayer.teahome.api.download;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teaplayer.teahome.api.ApiException;
import com.teaplayer.teahome.auth.TokenPrincipal;
import com.teaplayer.teahome.config.ConfigService;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Remote-download API semantics (contract v0.5): admission, idempotency, quota and state transitions. */
@Service
public class DownloadService {

    private static final Logger log = LoggerFactory.getLogger(DownloadService.class);
    private static final ZoneOffset UTC = ZoneOffset.UTC;
    private static final Pattern CLIENT_JOB_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Pattern UUID_RE = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern SAFE_CHARS = Pattern.compile("[^\\p{L}\\p{N}._()\\-\\[\\] ]+");
    private static final long HEARTBEAT_STALE_SECONDS = 60L;
    /** 单任务默认文件上限（8 GiB）。 */
    static final long DEFAULT_MAX_FILE_BYTES = 8_589_934_592L;
    /** 全局磁盘配额默认值（64 GiB）：允许 2 条并发任务各预占 16 GiB 后仍有空间。 */
    static final long DEFAULT_GLOBAL_DISK_QUOTA = 68_719_476_736L;
    /** 单 token 磁盘配额默认值（40 GiB）：运行中任务 16 GiB + 排队任务 8 GiB 可同时成立（B3）。 */
    static final long DEFAULT_TOKEN_DISK_QUOTA = 42_949_672_960L;

    private final DownloadRepository repo;
    private final ConfigService config;
    private final ObjectMapper mapper;
    private final String downloadDir;
    private final Object streamLock = new Object();
    private final Map<Long, Integer> tokenStreams = new ConcurrentHashMap<>();
    private int globalStreams;

    public DownloadService(DownloadRepository repo, ConfigService config, ObjectMapper mapper,
                           @Value("${teahome.download.dir:/data/downloads}") String downloadDir) {
        this.repo = repo;
        this.config = config;
        this.mapper = mapper;
        this.downloadDir = downloadDir;
    }

    public record CreateResult(DownloadDtos.Job job, boolean created) {
    }

    private record Validated(
            String clientJobId,
            String playlistUrl,
            String title,
            String lineName,
            String episodeName,
            String sourceId,
            String itemId,
            String coverUrl,
            String sourceHost,
            String fileName,
            Map<String, String> requestHeaders) {
    }

    private record Heartbeat(OffsetDateTime at, String workerId, boolean ffmpeg, boolean ffprobe,
                             String ffmpegVersion, String ffprobeVersion, String state) {
    }

    public record FileInfo(UUID id, Path path, String fileName, long size, String sha256) {
    }

    public record ByteRange(long start, long end, boolean partial) {
    }

    // ---------------------------------------------------------------- capabilities

    public DownloadDtos.Capabilities capabilities(TokenPrincipal principal, HttpServletRequest request) {
        boolean enabled = config.boolValue("download.enabled", true);
        boolean tlsRequired = config.boolValue("download.require_https", true);
        boolean tlsOk = !tlsRequired || isHttps(request);
        Heartbeat heartbeat = readHeartbeat();
        boolean workerHealthy = heartbeat != null
                && heartbeat.at() != null
                && Duration.between(heartbeat.at(), OffsetDateTime.now(UTC)).abs()
                .compareTo(Duration.ofSeconds(HEARTBEAT_STALE_SECONDS)) < 0;
        boolean ffmpeg = heartbeat != null && heartbeat.ffmpeg();
        boolean ffprobe = heartbeat != null && heartbeat.ffprobe();
        String disabledReason = disabledReason(enabled, tlsOk, workerHealthy, ffmpeg, ffprobe);
        boolean hasScope = principal != null && (principal.hasScope("download") || principal.hasScope("admin"));
        boolean canCreate = enabled && tlsOk && workerHealthy && ffmpeg && ffprobe && hasScope;
        List<String> formats = List.of("hls");
        return new DownloadDtos.Capabilities(
                enabled,
                disabledReason,
                ffmpeg,
                ffprobe,
                workerHealthy,
                tlsRequired,
                canCreate,
                "download",
                formats,
                config.longValue("download.max_file_bytes", DEFAULT_MAX_FILE_BYTES),
                config.intValue("download.max_duration_seconds", 14_400),
                config.intValue("download.max_segments", 20_000),
                config.intValue("download.max_concurrent_jobs", 2),
                config.intValue("download.max_running_jobs_per_token", 1),
                config.intValue("download.max_active_jobs_per_token", 3),
                config.longValue("download.max_disk_bytes_per_token", DEFAULT_TOKEN_DISK_QUOTA),
                config.intValue("download.max_retries", 3),
                config.intValue("download.ttl_hours", 168),
                config.intValue("download.max_file_streams_global", 8),
                config.intValue("download.max_file_streams_per_token", 2),
                now());
    }

    private static String disabledReason(boolean enabled, boolean tlsOk, boolean workerHealthy,
                                         boolean ffmpeg, boolean ffprobe) {
        if (!enabled) {
            return "DISABLED";
        }
        if (!tlsOk) {
            return "TLS_REQUIRED";
        }
        if (!workerHealthy) {
            return "WORKER_UNAVAILABLE";
        }
        if (!ffmpeg) {
            return "FFMPEG_MISSING";
        }
        if (!ffprobe) {
            return "FFPROBE_MISSING";
        }
        return null;
    }

    // ---------------------------------------------------------------- create

    @Transactional
    public CreateResult create(TokenPrincipal principal, DownloadDtos.CreateRequest body,
                               HttpServletRequest request) {
        requireScope(principal);
        requireTls(request);
        Validated v = validate(body);
        String hash = requestHash(v);

        // 幂等查找在 enabled/worker/配额之前：已有任务在服务降级时仍返回 200。
        Optional<DownloadRepository.JobRow> existing = repo.findActiveByClient(principal.id(), v.clientJobId());
        if (existing.isPresent()) {
            return idempotent(existing.get(), hash);
        }

        requireEnabled();
        Heartbeat heartbeat = requireWorker();
        requireTools(heartbeat);

        repo.lockQuotaGlobal();
        repo.lockQuotaToken(principal.id());
        existing = repo.findActiveByClient(principal.id(), v.clientJobId());
        if (existing.isPresent()) {
            return idempotent(existing.get(), hash);
        }

        int active = repo.countActive(principal.id());
        int maxActive = config.intValue("download.max_active_jobs_per_token", 3);
        if (active >= maxActive) {
            throw new ApiException(429, "E_DL_QUEUE_FULL", "服务器下载队列已满，请稍后再试", 5000L);
        }

        long maxFileBytes = config.longValue("download.max_file_bytes", DEFAULT_MAX_FILE_BYTES);
        long globalMax = config.longValue("download.disk_quota_bytes", DEFAULT_GLOBAL_DISK_QUOTA);
        long tokenMax = config.longValue("download.max_disk_bytes_per_token", DEFAULT_TOKEN_DISK_QUOTA);
        long globalUsed = repo.sumReservedAndFile();
        long tokenUsed = repo.sumReservedAndFile(principal.id());
        if (!withinDiskQuota(globalUsed, maxFileBytes, globalMax)
                || !withinDiskQuota(tokenUsed, maxFileBytes, tokenMax)) {
            throw new ApiException(507, "E_DL_DISK_FULL", "服务器存储空间或下载配额不足，请稍后再试", 30_000L);
        }
        if (!hasFreeSpace(maxFileBytes)) {
            throw new ApiException(507, "E_DL_DISK_FULL", "服务器存储空间或下载配额不足，请稍后再试", 30_000L);
        }

        UUID id = UUID.randomUUID();
        DownloadRepository.JobRow row = new DownloadRepository.JobRow(
                id, principal.id(), v.clientJobId(), hash, v.playlistUrl(), sha256(v.playlistUrl()),
                v.sourceHost(), v.title(), v.lineName(), v.episodeName(), v.sourceId(), v.itemId(),
                v.coverUrl(), "queued", null, false, false, null,
                0, 0, 0, 0, maxFileBytes, v.fileName(), "", 0, 0, "", null, null, false,
                0, 0, null, null, 0, null, null, null, null, null, null, null, null,
                DownloadRequestHeaders.toJson(v.requestHeaders()));
        repo.insert(row);
        DownloadRepository.JobRow created = repo.findVisible(principal.id(), id)
                .orElseThrow(() -> new ApiException(500, "internal_error", "任务创建失败"));
        return new CreateResult(toDto(created), true);
    }

    private CreateResult idempotent(DownloadRepository.JobRow existing, String hash) {
        if (!existing.requestHash().equals(hash)) {
            throw new ApiException(409, "E_DL_IDEMPOTENCY_CONFLICT", "同一任务标识对应了不同的提交内容");
        }
        return new CreateResult(toDto(existing), false);
    }

    // ---------------------------------------------------------------- reads

    public DownloadDtos.JobList list(TokenPrincipal principal, String status, Integer limit, String cursor) {
        requireScope(principal);
        String filter = status == null || status.isBlank() ? "all" : status;
        if (!List.of("all", "active", "ready", "failed", "canceled", "expired").contains(filter)) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "status 参数不合法");
        }
        int pageSize = limit == null ? 50 : limit;
        if (pageSize < 1 || pageSize > 100) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "limit 需在 1..100 之间");
        }
        int offset = decodeCursor(cursor);
        List<DownloadRepository.JobRow> rows = repo.list(principal.id(), filter, pageSize + 1, offset);
        boolean more = rows.size() > pageSize;
        List<DownloadDtos.Job> jobs = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), pageSize); i++) {
            jobs.add(toDto(rows.get(i)));
        }
        String next = more ? encodeCursor(offset + pageSize) : null;
        return new DownloadDtos.JobList(jobs, now(), next);
    }

    public DownloadDtos.Job get(TokenPrincipal principal, String id) {
        requireScope(principal);
        return toDto(findVisible(principal, id));
    }

    // ---------------------------------------------------------------- cancel / retry / delete / ack

    @Transactional
    public DownloadDtos.Job cancel(TokenPrincipal principal, String id) {
        requireScope(principal);
        DownloadRepository.JobRow row = findVisible(principal, id);
        if ("canceled".equals(row.status())) {
            return toDto(row);
        }
        if (!isActive(row.status())) {
            throw new ApiException(409, "E_DL_NOT_CANCELABLE", "当前状态下无法取消该任务");
        }
        Optional<DownloadRepository.JobRow> updated = repo.cancel(principal.id(), row.id());
        if (updated.isEmpty()) {
            DownloadRepository.JobRow latest = findVisible(principal, id);
            if ("canceled".equals(latest.status())) {
                return toDto(latest);
            }
            throw new ApiException(409, "E_DL_NOT_CANCELABLE", "当前状态下无法取消该任务");
        }
        return toDto(updated.get());
    }

    @Transactional
    public DownloadDtos.Job retry(TokenPrincipal principal, String id) {
        requireScope(principal);
        DownloadRepository.JobRow row = findVisible(principal, id);
        requireEnabled();
        Heartbeat heartbeat = requireWorker();
        requireTools(heartbeat);

        repo.lockQuotaGlobal();
        repo.lockQuotaToken(principal.id());
        row = findVisible(principal, id);
        if (row.cleanupPending()) {
            throw new ApiException(409, "E_DL_CLEANUP_PENDING", "服务器还在清理旧任务，请稍后再试");
        }
        int maxRetries = config.intValue("download.max_retries", 3);
        if (!isActive(row.status()) && !"ready".equals(row.status())
                && row.retryCount() >= maxRetries) {
            throw new ApiException(409, "E_DL_RETRY_LIMIT", "已达到重试上限");
        }
        if ("ready".equals(row.status()) || isActive(row.status())) {
            throw new ApiException(409, "E_DL_NOT_RETRYABLE", "该任务当前不能重试");
        }
        if (!"canceled".equals(row.status()) && !"expired".equals(row.status())
                && !("failed".equals(row.status()) && row.retryable())) {
            throw new ApiException(409, "E_DL_NOT_RETRYABLE", "该任务当前不能重试");
        }
        if (row.retryCount() >= maxRetries) {
            throw new ApiException(409, "E_DL_RETRY_LIMIT", "已达到重试上限");
        }

        int active = repo.countActive(principal.id());
        int maxActive = config.intValue("download.max_active_jobs_per_token", 3);
        if (active >= maxActive) {
            throw new ApiException(429, "E_DL_QUEUE_FULL", "服务器下载队列已满，请稍后再试", 5000L);
        }
        long maxFileBytes = config.longValue("download.max_file_bytes", DEFAULT_MAX_FILE_BYTES);
        long globalMax = config.longValue("download.disk_quota_bytes", DEFAULT_GLOBAL_DISK_QUOTA);
        long tokenMax = config.longValue("download.max_disk_bytes_per_token", DEFAULT_TOKEN_DISK_QUOTA);
        long oldContribution = row.reservedBytes() + row.fileSize();
        long globalUsed = repo.sumReservedAndFile() - oldContribution;
        long tokenUsed = repo.sumReservedAndFile(principal.id()) - oldContribution;
        if (!withinDiskQuota(globalUsed, maxFileBytes, globalMax)
                || !withinDiskQuota(tokenUsed, maxFileBytes, tokenMax)
                || !hasFreeSpace(maxFileBytes)) {
            throw new ApiException(507, "E_DL_DISK_FULL", "服务器存储空间或下载配额不足，请稍后再试", 30_000L);
        }
        Optional<DownloadRepository.JobRow> updated = repo.retry(principal.id(), row.id(), maxRetries, maxFileBytes);
        if (updated.isEmpty()) {
            throw new ApiException(409, "E_DL_CLEANUP_PENDING", "服务器还在清理旧任务，请稍后再试");
        }
        return toDto(updated.get());
    }

    @Transactional
    public void delete(TokenPrincipal principal, String id) {
        requireScope(principal);
        if (id == null || !UUID_RE.matcher(id).matches()) {
            return;
        }
        repo.delete(principal.id(), UUID.fromString(id));
    }

    public DownloadDtos.Job getForFile(TokenPrincipal principal, String id) {
        requireScope(principal);
        return toDto(findVisible(principal, id));
    }

    public FileInfo fileInfo(TokenPrincipal principal, String id) {
        requireScope(principal);
        DownloadRepository.JobRow row = findVisible(principal, id);
        if ("expired".equals(row.status())) {
            throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
        }
        if (!"ready".equals(row.status())) {
            throw new ApiException(409, "E_DL_NOT_READY", "任务尚未就绪");
        }
        String output = row.outputFile();
        if (output == null || !output.matches("^output-[0-9]+\\.mp4$")) {
            throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
        }
        try {
            Path root = Path.of(downloadDir).toAbsolutePath().normalize();
            // 输出文件固定在本次 attempt 目录内；output_file 只保存文件名，路径由 id 与 lease_epoch 推导。
            Path path = root.resolve(row.id().toString())
                    .resolve("attempt-" + row.leaseEpoch())
                    .resolve(output)
                    .normalize();
            if (!path.startsWith(root) || !Files.isRegularFile(path)) {
                throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
            }
            long size = Files.size(path);
            String fileName = row.fileName() == null || row.fileName().isBlank()
                    ? safeFileName(row.title()) : row.fileName();
            return new FileInfo(row.id(), path, fileName, size, row.sha256() == null ? "" : row.sha256());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
        }
    }

    public ByteRange parseRange(String rangeHeader, String ifRange, FileInfo info) {
        long size = info.size();
        String etag = "\"" + info.sha256() + "\"";
        if (rangeHeader == null || rangeHeader.isBlank()
                || (ifRange != null && !ifRange.isBlank() && !ifRange.equals(etag))) {
            return new ByteRange(0, size - 1, false);
        }
        String value = rangeHeader.trim();
        if (!value.startsWith("bytes=") || value.contains(",")) {
            throw rangeInvalid(size);
        }
        String spec = value.substring("bytes=".length()).trim();
        Matcher m = Pattern.compile("^(\\d*)-(\\d*)$").matcher(spec);
        if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) {
            throw rangeInvalid(size);
        }
        try {
            long start;
            long end;
            if (m.group(1).isEmpty()) {
                long suffix = Long.parseLong(m.group(2));
                if (suffix <= 0 || size <= 0) {
                    throw rangeInvalid(size);
                }
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(m.group(1));
                if (start < 0 || start >= size) {
                    throw rangeInvalid(size);
                }
                end = m.group(2).isEmpty() ? size - 1 : Long.parseLong(m.group(2));
                if (end < start) {
                    throw rangeInvalid(size);
                }
                end = Math.min(end, size - 1);
            }
            return new ByteRange(start, end, true);
        } catch (NumberFormatException e) {
            throw rangeInvalid(size);
        }
    }

    private static ApiException rangeInvalid(long size) {
        return new ApiException(416, "E_DL_RANGE_INVALID", "Range 不合法",
                null, Map.of("Content-Range", "bytes */" + size));
    }

    public boolean acquireStream(long tokenId) {
        synchronized (streamLock) {
            int maxGlobal = config.intValue("download.max_file_streams_global", 8);
            int maxToken = config.intValue("download.max_file_streams_per_token", 2);
            int used = tokenStreams.getOrDefault(tokenId, 0);
            if (globalStreams >= maxGlobal || used >= maxToken) {
                return false;
            }
            globalStreams++;
            tokenStreams.put(tokenId, used + 1);
            return true;
        }
    }

    public void releaseStream(long tokenId) {
        synchronized (streamLock) {
            globalStreams = Math.max(0, globalStreams - 1);
            int used = tokenStreams.getOrDefault(tokenId, 0);
            if (used <= 1) {
                tokenStreams.remove(tokenId);
            } else {
                tokenStreams.put(tokenId, used - 1);
            }
        }
    }

    @Transactional
    public DownloadDtos.Job ack(TokenPrincipal principal, String id) {
        requireScope(principal);
        DownloadRepository.JobRow row = findVisible(principal, id);
        if ("expired".equals(row.status())) {
            throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
        }
        if (!"ready".equals(row.status())) {
            throw new ApiException(409, "E_DL_NOT_ACKABLE", "任务尚未就绪，不能确认回传");
        }
        Optional<DownloadRepository.JobRow> updated = repo.ack(principal.id(), row.id());
        if (updated.isEmpty()) {
            DownloadRepository.JobRow latest = findVisible(principal, id);
            if ("expired".equals(latest.status())) {
                throw new ApiException(410, "E_DL_EXPIRED", "服务器上的文件已过期");
            }
            throw new ApiException(409, "E_DL_NOT_ACKABLE", "任务尚未就绪，不能确认回传");
        }
        return toDto(updated.get());
    }

    // ---------------------------------------------------------------- checks

    private void requireScope(TokenPrincipal principal) {
        if (principal == null || !(principal.hasScope("download") || principal.hasScope("admin"))) {
            throw new ApiException(403, "E_DL_SCOPE_REQUIRED", "令牌缺少 download 权限");
        }
    }

    private void requireTls(HttpServletRequest request) {
        if (config.boolValue("download.require_https", true) && !isHttps(request)) {
            throw new ApiException(403, "E_DL_TLS_REQUIRED", "下载接口需要通过 HTTPS 访问");
        }
    }

    private void requireEnabled() {
        if (!config.boolValue("download.enabled", true)) {
            throw new ApiException(403, "E_DL_DISABLED", "服务器下载功能未开启");
        }
    }

    private Heartbeat requireWorker() {
        Heartbeat heartbeat = readHeartbeat();
        boolean healthy = heartbeat != null && heartbeat.at() != null
                && Duration.between(heartbeat.at(), OffsetDateTime.now(UTC)).abs()
                .compareTo(Duration.ofSeconds(HEARTBEAT_STALE_SECONDS)) < 0;
        if (!healthy) {
            throw new ApiException(503, "E_DL_WORKER_UNAVAILABLE", "服务器下载服务暂不可用", 5000L);
        }
        return heartbeat;
    }

    private static void requireTools(Heartbeat heartbeat) {
        if (!heartbeat.ffmpeg() || !heartbeat.ffprobe()) {
            throw new ApiException(503, "E_DL_FFMPEG_MISSING", "服务器缺少视频合并或探测组件", 30_000L);
        }
    }

    private DownloadRepository.JobRow findVisible(TokenPrincipal principal, String id) {
        if (id == null || !UUID_RE.matcher(id).matches()) {
            throw new ApiException(404, "E_DL_JOB_NOT_FOUND", "任务不存在");
        }
        return repo.findVisible(principal.id(), UUID.fromString(id))
                .orElseThrow(() -> new ApiException(404, "E_DL_JOB_NOT_FOUND", "任务不存在"));
    }

    private boolean isHttps(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String trusted = System.getenv("TEAHOME_TRUSTED_PROXIES");
        if (trusted == null || trusted.isBlank()) {
            return false;
        }
        boolean fromTrusted = false;
        for (String item : trusted.split(",")) {
            if (item.trim().equals(request.getRemoteAddr())) {
                fromTrusted = true;
                break;
            }
        }
        if (!fromTrusted) {
            return false;
        }
        String proto = request.getHeader("X-Forwarded-Proto");
        if (proto != null) {
            String first = proto.split(",")[0].trim();
            if ("https".equalsIgnoreCase(first)) {
                return true;
            }
        }
        String forwarded = request.getHeader("Forwarded");
        if (forwarded != null) {
            Matcher m = Pattern.compile("(?i)(?:^|[;,]\\s*)proto=(\\w+)").matcher(forwarded);
            if (m.find() && "https".equalsIgnoreCase(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- validation / hashing / dto

    private Validated validate(DownloadDtos.CreateRequest body) {
        if (body == null) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "请求体不能为空");
        }
        String clientJobId = trim(body.clientJobId());
        if (clientJobId == null || !CLIENT_JOB_ID.matcher(clientJobId).matches()) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "clientJobId 不合法");
        }
        String playlistUrl = trim(body.playlistUrl());
        if (playlistUrl == null || playlistUrl.isEmpty() || playlistUrl.length() > 4096) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "playlistUrl 不合法");
        }
        String title = trim(body.title());
        if (title == null || title.isEmpty() || title.length() > 200) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "title 需为 1..200 个字符");
        }
        String lineName = opt(body.lineName(), "", 80);
        String episodeName = opt(body.episodeName(), "", 120);
        String sourceId = opt(body.sourceId(), "", 120);
        String itemId = opt(body.itemId(), "", 120);
        String coverUrl = body.coverUrl();
        if (coverUrl != null) {
            if (coverUrl.length() > 1024) {
                throw new ApiException(400, "E_DL_BAD_REQUEST", "coverUrl 过长");
            }
            URI cover = parseUri(coverUrl, "coverUrl");
            if (!isHttpScheme(cover.getScheme())) {
                throw new ApiException(400, "E_DL_BAD_REQUEST", "coverUrl 必须是 http/https");
            }
        }

        URI uri = parseUri(playlistUrl, "playlistUrl");
        if (!isHttpScheme(uri.getScheme())) {
            throw new ApiException(400, "E_DL_URL_INVALID", "只支持 http/https 链接");
        }
        if (uri.getRawUserInfo() != null) {
            throw new ApiException(400, "E_DL_URL_BLOCKED", "链接不能包含账号信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ApiException(400, "E_DL_URL_INVALID", "链接缺少主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port != -1 && port != 80 && port != 443) {
            throw new ApiException(400, "E_DL_URL_BLOCKED", "链接端口不被允许");
        }
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".local")
                || lowerHost.endsWith(".internal") || lowerHost.endsWith(".localhost")
                || isBlockedIpLiteral(lowerHost) || lowerHost.contains("..")) {
            throw new ApiException(400, "E_DL_URL_BLOCKED", "链接主机不被允许");
        }
        String fileName = safeFileName(title);
        Map<String, String> headers;
        try {
            headers = DownloadRequestHeaders.normalize(body.headers());
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", e.getMessage());
        }
        return new Validated(clientJobId, playlistUrl, title, lineName, episodeName, sourceId, itemId,
                coverUrl, lowerHost, fileName, headers);
    }

    private static URI parseUri(String value, String field) {
        try {
            URI uri = new URI(value);
            if (!uri.isAbsolute()) {
                throw new ApiException(400, "E_DL_URL_INVALID", field + " 需要绝对地址");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new ApiException(400, "E_DL_URL_INVALID", field + " 格式不正确");
        }
    }

    private static boolean isHttpScheme(String scheme) {
        return scheme != null && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
    }

    private static boolean isBlockedIpLiteral(String host) {
        if (host.contains(":")) {
            return host.equals("::1") || host.startsWith("fe80:") || host.startsWith("fc")
                    || host.startsWith("fd") || host.equals("::") || host.startsWith("ff");
        }
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] octets = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                if (!parts[i].matches("\\d{1,3}")) {
                    return false;
                }
                octets[i] = Integer.parseInt(parts[i]);
                if (octets[i] > 255) {
                    return true;
                }
            }
        } catch (NumberFormatException e) {
            return false;
        }
        return octets[0] == 10 || octets[0] == 127 || octets[0] == 0
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168)
                || (octets[0] == 169 && octets[1] == 254)
                || (octets[0] == 100 && octets[1] >= 64 && octets[1] <= 127)
                || (octets[0] == 198 && (octets[1] == 18 || octets[1] == 19))
                || octets[0] >= 224;
    }

    private static String opt(String value, String fallback, int max) {
        if (value == null) {
            return fallback;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "字段过长");
        }
        return trimmed;
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private static String safeFileName(String title) {
        String name = SAFE_CHARS.matcher(title).replaceAll(" ").trim();
        if (name.isEmpty()) {
            name = "TeaPlayer";
        }
        if (name.length() > 180) {
            name = name.substring(0, 180).trim();
        }
        return name + ".mp4";
    }

    static String requestHash(Validated v) {
        String canonical = "{"
                + "\"playlistUrl\":" + json(v.playlistUrl()) + ","
                + "\"title\":" + json(v.title()) + ","
                + "\"lineName\":" + json(v.lineName()) + ","
                + "\"episodeName\":" + json(v.episodeName()) + ","
                + "\"sourceId\":" + json(v.sourceId()) + ","
                + "\"itemId\":" + json(v.itemId()) + ","
                + "\"coverUrl\":" + (v.coverUrl() == null ? "null" : json(v.coverUrl())) + ","
                + "\"headers\":" + json(DownloadRequestHeaders.toJson(v.requestHeaders()) == null
                        ? "" : DownloadRequestHeaders.toJson(v.requestHeaders()))
                + "}";
        return sha256(canonical);
    }

    private static String json(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isActive(String status) {
        return "queued".equals(status) || "resolving".equals(status)
                || "downloading".equals(status) || "merging".equals(status);
    }

    /**
     * 创建/重试时的磁盘配额判定：已有占用 + 本次预占（max_file_bytes）是否不超过上限。
     * 用减法写法避免大数相加溢出，并保证「恰好等于上限」允许通过。
     */
    static boolean withinDiskQuota(long used, long reserve, long limit) {
        return reserve <= limit - used;
    }

    private DownloadDtos.Job toDto(DownloadRepository.JobRow r) {
        double percent = switch (r.status()) {
            case "merging", "ready" -> 100.0;
            case "failed", "canceled", "expired" -> r.segmentsTotal() > 0
                    ? Math.round(1000.0 * r.segmentsDone() / r.segmentsTotal()) / 10.0 : 0.0;
            default -> r.segmentsTotal() > 0
                    ? Math.round(1000.0 * r.segmentsDone() / r.segmentsTotal()) / 10.0 : 0.0;
        };
        DownloadDtos.Error error = null;
        if ("failed".equals(r.status())) {
            error = new DownloadDtos.Error(
                    r.errorCode() == null ? "E_DL_FAILED" : r.errorCode(),
                    r.errorMessage() == null ? "服务器下载失败" : r.errorMessage(),
                    r.retryable());
        } else if ("expired".equals(r.status())) {
            error = new DownloadDtos.Error(
                    r.errorCode() == null ? "E_DL_EXPIRED" : r.errorCode(),
                    r.errorMessage() == null ? "服务器上的文件已过期" : r.errorMessage(),
                    r.retryable());
        }
        return new DownloadDtos.Job(
                r.id().toString(),
                r.clientJobId(),
                r.status(),
                r.title(),
                r.lineName(),
                r.episodeName(),
                r.sourceId(),
                r.itemId(),
                r.sourceHost(),
                r.coverUrl(),
                new DownloadDtos.Progress(r.segmentsTotal(), r.segmentsDone(), r.bytesDownloaded(),
                        r.bytesTotal(), percent),
                r.fileName() == null || r.fileName().isBlank() ? safeFileName(r.title()) : r.fileName(),
                r.fileSize(),
                r.durationMs(),
                r.sha256() == null ? "" : r.sha256(),
                error,
                r.retryCount(),
                utc(r.createdAt()),
                utc(r.startedAt()),
                utc(r.finishedAt()),
                utc(r.updatedAt()),
                utc(r.expiresAt()),
                utc(r.acknowledgedAt()),
                r.serverPaused(),
                r.pauseReason(),
                r.cleanupPending());
    }

    private static OffsetDateTime utc(OffsetDateTime value) {
        return value == null ? null : value.withOffsetSameInstant(UTC);
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(UTC);
    }

    private boolean hasFreeSpace(long neededBytes) {
        try {
            java.nio.file.Path dir = java.nio.file.Path.of(downloadDir);
            if (!java.nio.file.Files.exists(dir)) {
                return true;
            }
            long margin = config.longValue("download.disk_safety_margin_bytes", 1_073_741_824L);
            return java.nio.file.Files.getFileStore(dir).getUsableSpace() >= neededBytes + margin;
        } catch (Exception e) {
            log.debug("无法检查下载目录可用空间：{}", e.toString());
            return true;
        }
    }

    private Heartbeat readHeartbeat() {
        try {
            Optional<String> raw = repo.heartbeat();
            if (raw.isEmpty() || raw.get().isBlank()) {
                return null;
            }
            JsonNode node = mapper.readTree(raw.get());
            String at = node.path("at").asString("");
            OffsetDateTime atTime = at.isBlank() ? null : OffsetDateTime.parse(at).withOffsetSameInstant(UTC);
            return new Heartbeat(
                    atTime,
                    node.path("workerId").asString(""),
                    node.path("ffmpeg").asBoolean(false),
                    node.path("ffprobe").asBoolean(false),
                    node.path("ffmpegVersion").asString(""),
                    node.path("ffprobeVersion").asString(""),
                    node.path("state").asString(""));
        } catch (Exception e) {
            log.warn("下载 worker 心跳解析失败：{}", e.toString());
            return null;
        }
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("off:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith("off:")) {
                throw new IllegalArgumentException();
            }
            int value = Integer.parseInt(decoded.substring(4));
            if (value < 0) {
                throw new IllegalArgumentException();
            }
            return value;
        } catch (Exception e) {
            throw new ApiException(400, "E_DL_BAD_REQUEST", "cursor 不合法");
        }
    }
}
