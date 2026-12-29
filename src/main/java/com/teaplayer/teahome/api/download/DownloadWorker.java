package com.teaplayer.teahome.api.download;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.nio.file.StandardCopyOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.teaplayer.teahome.api.download.DownloadSafeHttp.DownloadFailure;
import com.teaplayer.teahome.api.download.DownloadRepository.JobRow;
import com.teaplayer.teahome.config.ConfigService;

import jakarta.annotation.PreDestroy;
import tools.jackson.databind.ObjectMapper;

/**
 * 单实例 downloader worker：心跳、租约认领、HLS 抓取、ffmpeg remux、清理与 TTL。
 * API 进程不执行下载；只有显式开启 worker-enabled 的 downloader 角色运行本组件。
 */
@Component
@ConditionalOnProperty(prefix = "teahome.download", name = "worker-enabled", havingValue = "true")
public class DownloadWorker {

    private static final Logger log = LoggerFactory.getLogger(DownloadWorker.class);
    private static final int MAX_PLAYLIST_BYTES = 5 * 1024 * 1024;
    private static final int MAX_SEGMENT_RETRIES = 3;

    private final DownloadRepository repo;
    private final ConfigService config;
    private final DownloadSafeHttp http;
    private final Mp4Merger merger;
    private final ObjectMapper mapper;
    private final DataSource dataSource;
    private final String downloadDir;
    private final String workerId = "dl-" + UUID.randomUUID().toString().substring(0, 8);
    private final ExecutorService executor;
    private final Map<UUID, Long> running = new ConcurrentHashMap<>();
    private volatile Mp4Merger.ToolStatus tools = new Mp4Merger.ToolStatus(false, false, "", "");
    private volatile long lastToolsCheck;
    private Connection singleInstanceLock;
    private volatile long lastLockLogAt;

    public DownloadWorker(DownloadRepository repo, ConfigService config, DownloadSafeHttp http,
                          Mp4Merger merger, ObjectMapper mapper, DataSource dataSource,
                          @Value("${teahome.download.dir:/data/downloads}") String downloadDir) {
        this.repo = repo;
        this.config = config;
        this.http = http;
        this.merger = merger;
        this.mapper = mapper;
        this.dataSource = dataSource;
        this.downloadDir = downloadDir;
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "download-worker-" + r.hashCode());
            t.setDaemon(true);
            return t;
        };
        this.executor = Executors.newFixedThreadPool(8, tf);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
        releaseSingleInstanceLock();
    }

    @Scheduled(fixedDelayString = "${teahome.download.heartbeat-ms:15000}", initialDelayString = "0")
    public void heartbeat() {
        if (!ensureSingleInstance()) {
            return;
        }
        refreshTools();
        for (Map.Entry<UUID, Long> entry : running.entrySet()) {
            try {
                repo.renewLease(entry.getKey(), workerId, entry.getValue());
            } catch (Exception e) {
                log.warn("下载租约续租失败 jobId={} type={}", entry.getKey(), e.getClass().getSimpleName());
            }
        }
        try {
            Map<String, Object> body = Map.of(
                    "at", OffsetDateTime.now(ZoneOffset.UTC).toString(),
                    "workerId", workerId,
                    "ffmpeg", tools.ffmpeg(),
                    "ffprobe", tools.ffprobe(),
                    "ffmpegVersion", tools.ffmpegVersion(),
                    "ffprobeVersion", tools.ffprobeVersion(),
                    "state", running.isEmpty() ? "idle" : "running");
            repo.upsertHeartbeat(mapper.writeValueAsString(body));
        } catch (Exception e) {
            log.warn("下载 worker 心跳写入失败：{}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${teahome.download.poll-ms:1000}", initialDelayString = "1000")
    public void poll() {
        try {
            if (!ensureSingleInstance()) {
                return;
            }
            refreshTools();
            if (!config.boolValue("download.enabled", true) || !tools.ffmpeg() || !tools.ffprobe()) {
                return;
            }
            int maxConcurrent = config.intValue("download.max_concurrent_jobs", 2);
            int maxRunningPerToken = config.intValue("download.max_running_jobs_per_token", 1);
            long maxFileBytes = config.longValue("download.max_file_bytes", DownloadService.DEFAULT_MAX_FILE_BYTES);
            long globalQuota = config.longValue("download.disk_quota_bytes", DownloadService.DEFAULT_GLOBAL_DISK_QUOTA);
            long tokenQuota = config.longValue("download.max_disk_bytes_per_token", DownloadService.DEFAULT_TOKEN_DISK_QUOTA);
            while (running.size() < maxConcurrent) {
                var claimed = repo.claim(workerId, maxConcurrent, maxRunningPerToken,
                        maxFileBytes, globalQuota, tokenQuota);
                if (claimed.isEmpty()) {
                    break;
                }
                JobRow job = claimed.get();
                running.put(job.id(), job.leaseEpoch());
                executor.submit(() -> {
                    try {
                        process(job);
                    } finally {
                        running.remove(job.id());
                    }
                });
            }
        } catch (Exception e) {
            log.warn("下载 worker 轮询失败：{}", e.getClass().getSimpleName());
        }
    }

    private void refreshTools() {
        long now = System.currentTimeMillis();
        if (now - lastToolsCheck < 60_000L) {
            return;
        }
        tools = merger.tools();
        lastToolsCheck = now;
    }

    private void process(JobRow job) {
        Path root = Path.of(downloadDir).toAbsolutePath().normalize();
        Path jobDir = root.resolve(job.id().toString());
        Path attemptDir = jobDir.resolve("attempt-" + job.leaseEpoch());
        String outputName = "output-" + job.leaseEpoch() + ".mp4";
        String tmpOutputName = "output-" + job.leaseEpoch() + ".tmp.mp4";
        Path output = attemptDir.resolve(outputName);
        try {
            Files.createDirectories(attemptDir);
            Map<String, String> headers = DownloadRequestHeaders.parse(job.requestHeaders());
            HlsParser.Media media = fetchPlaylist(job, headers);
            int maxSegments = config.intValue("download.max_segments", 20_000);
            int maxDuration = config.intValue("download.max_duration_seconds", 14_400);
            int maxSegmentsConcurrency = config.intValue("download.max_segments_concurrency", 8);
            if (media.segments().size() > maxSegments || media.durationSeconds() > maxDuration) {
                throw new DownloadFailure(media.segments().size() > maxSegments
                        ? "E_DL_TOO_MANY_SEGMENTS" : "E_DL_TOO_LONG", "清单超过限制", false);
            }
            repo.updateProgress(job.id(), workerId, job.leaseEpoch(), "downloading",
                    media.segments().size(), 0, 0, 0, System.currentTimeMillis());

            String segmentExt = media.fmp4() ? ".m4s" : ".ts";
            long maxSegmentBytes = config.longValue("download.max_segment_bytes", 134_217_728L);
            long maxFileBytes = config.longValue("download.max_file_bytes", 8_589_934_592L);
            long totalBytes = 0;
            if (media.mapUrl() != null) {
                String range = byteRange(media.mapRangeStart(), media.mapRangeLength());
                totalBytes += http.fetchToFile(media.mapUrl(), attemptDir.resolve("init.m4s"),
                        maxSegmentBytes, range, headers);
            }
            AtomicInteger done = new AtomicInteger();
            AtomicLong bytes = new AtomicLong(totalBytes);
            AtomicLong budget = new AtomicLong(Math.max(0L, maxFileBytes - totalBytes));
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicLong lastProgress = new AtomicLong(System.currentTimeMillis());
            Map<String, byte[]> aesKeys = prepareAesKeys(attemptDir, media, headers);
            int window = Math.max(2, Math.min(maxSegmentsConcurrency, 8));
            ExecutorService segmentPool = Executors.newFixedThreadPool(window, r -> {
                Thread t = new Thread(r, "download-seg-" + job.id().toString().substring(0, 8));
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < media.segments().size(); i++) {
                    final int index = i;
                    futures.add(segmentPool.submit(() -> {
                        if (failure.get() != null) {
                            return;
                        }
                        try {
                            ensureActive(job);
                            HlsParser.Segment segment = media.segments().get(index);
                            String name = String.format("seg-%06d%s", index, segmentExt);
                            String range = byteRange(segment.rangeStart(), segment.rangeLength());
                            long allowance = reserveBudget(budget, maxSegmentBytes);
                            if (allowance <= 0) {
                                throw new DownloadFailure("E_DL_TOO_LARGE", "下载文件超过大小限制", false);
                            }
                            long written;
                            try {
                                written = downloadSegment(segment.url(), attemptDir.resolve(name),
                                        maxSegmentBytes, range, allowance, job);
                            } catch (Throwable t) {
                                budget.addAndGet(allowance);
                                throw t;
                            }
                            if (segment.key() != null) {
                                decryptSegmentIfNeeded(attemptDir.resolve(name), segment, aesKeys);
                            }
                            budget.addAndGet(allowance - written);
                            bytes.addAndGet(written);
                            done.incrementAndGet();
                            long now = System.currentTimeMillis();
                            long last = lastProgress.get();
                            if (now - last > 1000 && lastProgress.compareAndSet(last, now)) {
                                ensureActive(job);
                                repo.updateProgress(job.id(), workerId, job.leaseEpoch(), "downloading",
                                        media.segments().size(), done.get(), bytes.get(), bytes.get(), now);
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new DownloadFailure("E_DL_TIMEOUT", "下载被中断", true);
                    } catch (java.util.concurrent.ExecutionException e) {
                        failure.compareAndSet(null, e.getCause());
                    }
                }
            } finally {
                segmentPool.shutdownNow();
            }
            if (failure.get() != null) {
                Throwable t = failure.get();
                if (t instanceof DownloadFailure df) {
                    throw df;
                }
                if (t instanceof JobAborted) {
                    throw (JobAborted) t;
                }
                throw new DownloadFailure("E_DL_INTERNAL", "下载分片失败", true);
            }
            ensureActive(job);
            repo.updateProgress(job.id(), workerId, job.leaseEpoch(), "downloading",
                    media.segments().size(), done.get(), bytes.get(), bytes.get(), System.currentTimeMillis());
            writeLocalPlaylist(attemptDir, media, segmentExt);
            ensureActive(job);
            if (!repo.markMerging(job.id(), workerId, job.leaseEpoch())) {
                throw new JobAborted();
            }
            int timeoutSeconds = Math.max(60, config.intValue("download.job_timeout_minutes", 300) * 60);
            Mp4Merger.Result result = merger.remux(attemptDir, "local.m3u8", tmpOutputName,
                    output, maxFileBytes, Math.round(media.durationSeconds() * 1000.0), timeoutSeconds);
            ensureActive(job);
            // ready 发布前只保留最终成品，避免 staging 文件继续占目录。
            deleteStaging(attemptDir, output);
            boolean published = repo.publishReady(job.id(), workerId, job.leaseEpoch(), outputName,
                    result.fileSize(), result.durationMs(), result.sha256(),
                    media.segments().size(), bytes.get(), config.intValue("download.ttl_hours", 168));
            if (!published) {
                Files.deleteIfExists(output);
                throw new JobAborted();
            }
            log.info("下载任务完成 jobId={} bytes={} segments={}", job.id(), result.fileSize(),
                    media.segments().size());
        } catch (JobAborted e) {
            handleAborted(job, attemptDir);
        } catch (DownloadFailure e) {
            handleFailure(job, attemptDir, e.code(), e.getMessage(), e.retryable());
        } catch (Throwable e) {
            log.warn("下载任务异常 jobId={} type={}", job.id(), e.getClass().getSimpleName());
            handleFailure(job, attemptDir, "E_DL_INTERNAL", "服务器下载任务异常", true);
        }
    }

    private HlsParser.Media fetchPlaylist(JobRow job, Map<String, String> headers) {
        String url = job.playlistUrl();
        requireAllowedScheme(url);
        String text = http.fetchText(url, MAX_PLAYLIST_BYTES, headers);
        int depth = 0;
        while (HlsParser.isMaster(text)) {
            if (++depth > 2) {
                throw new DownloadFailure("E_DL_PLAYLIST_INVALID", "播放列表层级过深", false);
            }
            url = HlsParser.bestVariant(text, url);
            requireAllowedScheme(url);
            ensureActive(job);
            text = http.fetchText(url, MAX_PLAYLIST_BYTES, headers);
        }
        HlsParser.Media media = HlsParser.parseMedia(text, url,
                config.intValue("download.max_segments", 20_000),
                config.intValue("download.max_duration_seconds", 14_400));
        requireAllowedScheme(media.mapUrl());
        for (HlsParser.Segment segment : media.segments()) {
            requireAllowedScheme(segment.url());
            if (segment.key() != null) {
                requireAllowedScheme(segment.key().url());
            }
        }
        return media;
    }

    private Map<String, byte[]> prepareAesKeys(Path attemptDir, HlsParser.Media media, Map<String, String> headers) {
        Map<String, byte[]> keys = new ConcurrentHashMap<>();
        for (HlsParser.Segment segment : media.segments()) {
            HlsParser.KeyInfo key = segment.key();
            if (key == null || "NONE".equalsIgnoreCase(key.method())) {
                continue;
            }
            if (!"AES-128".equalsIgnoreCase(key.method())) {
                throw new DownloadFailure("E_DL_ENCRYPTED_UNSUPPORTED", "仅支持 AES-128 加密的 HLS", false);
            }
            requireAllowedScheme(key.url());
            keys.computeIfAbsent(key.url(), url -> {
                try {
                    Path keyFile = attemptDir.resolve("key-" + Integer.toHexString(url.hashCode()) + ".bin");
                    http.fetchToFile(url, keyFile, 64, null, headers);
                    byte[] bytes = Files.readAllBytes(keyFile);
                    if (bytes.length != 16) {
                        throw new DownloadFailure("E_DL_DECRYPT_FAILED", "AES-128 密钥长度不正确", false);
                    }
                    return bytes;
                } catch (DownloadFailure e) {
                    throw e;
                } catch (Exception e) {
                    throw new DownloadFailure("E_DL_DECRYPT_FAILED", "获取加密密钥失败", true);
                }
            });
        }
        return keys;
    }

    private void decryptSegmentIfNeeded(Path target, HlsParser.Segment segment, Map<String, byte[]> keys) {
        HlsParser.KeyInfo key = segment.key();
        if (key == null || "NONE".equalsIgnoreCase(key.method())) {
            return;
        }
        byte[] keyBytes = keys.get(key.url());
        if (keyBytes == null) {
            throw new DownloadFailure("E_DL_DECRYPT_FAILED", "缺少加密密钥", false);
        }
        byte[] iv = parseIv(key.ivHex(), segment.sequence());
        Path plain = target.resolveSibling(target.getFileName() + ".plain");
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            try (InputStream in = Files.newInputStream(target);
                 OutputStream out = Files.newOutputStream(plain)) {
                byte[] buf = new byte[64 * 1024];
                int read;
                while ((read = in.read(buf)) >= 0) {
                    byte[] decoded = cipher.update(buf, 0, read);
                    if (decoded != null && decoded.length > 0) {
                        out.write(decoded);
                    }
                }
                byte[] tail = cipher.doFinal();
                if (tail != null && tail.length > 0) {
                    out.write(tail);
                }
            }
            Files.move(plain, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (GeneralSecurityException | IOException e) {
            try {
                Files.deleteIfExists(plain);
            } catch (IOException ignored) {
                // best effort
            }
            throw new DownloadFailure("E_DL_DECRYPT_FAILED", "解密视频分片失败", true);
        }
    }

    private static byte[] parseIv(String ivHex, long sequence) {
        if (ivHex != null && !ivHex.isBlank()) {
            String hex = ivHex.startsWith("0x") || ivHex.startsWith("0X") ? ivHex.substring(2) : ivHex;
            try {
                byte[] iv = new byte[16];
                for (int i = 0; i < 16; i++) {
                    iv[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
                }
                return iv;
            } catch (RuntimeException e) {
                throw new DownloadFailure("E_DL_DECRYPT_FAILED", "加密 IV 不合法", false);
            }
        }
        byte[] iv = new byte[16];
        long value = sequence;
        for (int i = 15; i >= 0; i--) {
            iv[i] = (byte) (value & 0xffL);
            value >>>= 8;
        }
        return iv;
    }

    private void requireAllowedScheme(String url) {
        if (url == null) {
            return;
        }
        if (config.boolValue("download.require_https", true) && !url.toLowerCase().startsWith("https://")) {
            throw new DownloadFailure("E_DL_URL_INVALID", "服务器要求 HTTPS 下载链接", false);
        }
    }

    private long downloadSegment(String url, Path target, long maxBytes, String range,
                                 long remainingFileBudget, JobRow job) {
        if (remainingFileBudget <= 0) {
            throw new DownloadFailure("E_DL_TOO_LARGE", "下载文件超过大小限制", false);
        }
        DownloadFailure last = null;
        for (int attempt = 1; attempt <= MAX_SEGMENT_RETRIES; attempt++) {
            try {
                ensureActive(job);
                return http.fetchToFile(url, target, Math.min(maxBytes, remainingFileBudget), range,
                        DownloadRequestHeaders.parse(job.requestHeaders()));
            } catch (DownloadFailure e) {
                last = e;
                if (!e.retryable() || attempt == MAX_SEGMENT_RETRIES) {
                    throw e;
                }
                try {
                    Thread.sleep(300L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new DownloadFailure("E_DL_TIMEOUT", "下载被中断", true);
                }
            }
        }
        throw last == null ? new DownloadFailure("E_DL_INTERNAL", "分片下载失败", true) : last;
    }

    private void ensureActive(JobRow job) {
        if (job.startedAt() != null) {
            long elapsedSeconds = Duration.between(job.startedAt(), OffsetDateTime.now(ZoneOffset.UTC)).toSeconds();
            if (elapsedSeconds > config.intValue("download.job_timeout_minutes", 300) * 60L) {
                throw new DownloadFailure("E_DL_TIMEOUT", "下载超过总时长限制", true);
            }
        }
        JobRow current = repo.findById(job.id()).orElse(null);
        if (current == null || !workerId.equals(current.leaseOwner())
                || current.leaseEpoch() != job.leaseEpoch()
                || !("resolving".equals(current.status()) || "downloading".equals(current.status())
                || "merging".equals(current.status()))) {
            throw new JobAborted();
        }
    }

    /**
     * Phase 1 only allows one downloader instance. Keep a session-level advisory
     * lock on a dedicated connection; never hand this connection back to the pool.
     */
    private synchronized boolean ensureSingleInstance() {
        if (singleInstanceLock != null) {
            if (!checkLockConnection()) {
                log.error("下载 worker 单实例锁连接断开，退出进程 workerId={}", workerId);
                System.exit(1);
            }
            return true;
        }
        Connection connection = null;
        try {
            connection = dataSource.getConnection();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT pg_try_advisory_lock(7042101)")) {
                if (rs.next() && rs.getBoolean(1)) {
                    singleInstanceLock = connection;
                    log.info("下载 worker 已取得单实例锁 workerId={}", workerId);
                    return true;
                }
            }
        } catch (Exception e) {
            log.warn("下载 worker 单实例锁获取失败：{}", e.getClass().getSimpleName());
        } finally {
            if (connection != null && singleInstanceLock != connection) {
                try {
                    connection.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
        long now = System.currentTimeMillis();
        if (now - lastLockLogAt > 60_000L) {
            lastLockLogAt = now;
            log.warn("下载 worker 未取得单实例锁，等待其他实例释放 workerId={}", workerId);
        }
        return false;
    }

    private boolean checkLockConnection() {
        try (Statement statement = singleInstanceLock.createStatement()) {
            statement.executeQuery("SELECT 1").close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void releaseSingleInstanceLock() {
        Connection connection = singleInstanceLock;
        singleInstanceLock = null;
        if (connection == null) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_unlock(7042101)");
        } catch (Exception ignored) {
            // connection may already be closed
        }
        try {
            connection.close();
        } catch (Exception ignored) {
            // best effort
        }
    }

    private void writeLocalPlaylist(Path dir, HlsParser.Media media, String segmentExt) throws IOException {
        double maxDuration = 0;
        for (HlsParser.Segment s : media.segments()) {
            maxDuration = Math.max(maxDuration, s.duration());
        }
        StringBuilder out = new StringBuilder();
        out.append("#EXTM3U\n");
        out.append(media.fmp4() ? "#EXT-X-VERSION:7\n" : "#EXT-X-VERSION:3\n");
        out.append("#EXT-X-TARGETDURATION:").append(Math.max(1, (long) Math.ceil(maxDuration))).append('\n');
        out.append("#EXT-X-MEDIA-SEQUENCE:0\n");
        if (media.fmp4() && media.mapUrl() != null) {
            out.append("#EXT-X-MAP:URI=\"init.m4s\"\n");
        }
        for (int i = 0; i < media.segments().size(); i++) {
            HlsParser.Segment s = media.segments().get(i);
            out.append("#EXTINF:").append(s.duration()).append(",\n");
            out.append(String.format("seg-%06d%s", i, segmentExt)).append('\n');
        }
        out.append("#EXT-X-ENDLIST\n");
        Files.writeString(dir.resolve("local.m3u8"), out.toString(), StandardCharsets.UTF_8);
    }

    private static String byteRange(Long start, Long length) {
        if (start == null || length == null) {
            return null;
        }
        return "bytes=" + start + "-" + (start + length - 1);
    }

    private static long reserveBudget(AtomicLong remaining, long wanted) {
        while (true) {
            long current = remaining.get();
            if (current <= 0) {
                return 0;
            }
            long take = Math.min(current, wanted);
            if (remaining.compareAndSet(current, current - take)) {
                return take;
            }
        }
    }

    private void handleFailure(JobRow job, Path attemptDir, String code, String message, boolean retryable) {
        try {
            repo.markFailed(job.id(), workerId, job.leaseEpoch(), code, message, retryable);
            deleteTree(attemptDir);
            repo.finishCleanup(job.id(), workerId, job.leaseEpoch(), true);
        } catch (Exception e) {
            log.warn("下载任务失败清理异常 jobId={} type={}", job.id(), e.getClass().getSimpleName());
        }
    }

    private void handleAborted(JobRow job, Path attemptDir) {
        try {
            deleteTree(attemptDir);
            JobRow latest = repo.findById(job.id()).orElse(null);
            if (latest == null) {
                return;
            }
            boolean deleting = "deleting".equals(latest.status());
            repo.finishCleanup(job.id(), workerId, job.leaseEpoch(), !deleting);
        } catch (Exception e) {
            log.warn("下载任务中止清理异常 jobId={} type={}", job.id(), e.getClass().getSimpleName());
        }
    }

    private void deleteStaging(Path attemptDir, Path keep) throws IOException {
        try (var stream = Files.walk(attemptDir)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                if (path.equals(attemptDir) || path.equals(keep)) {
                    continue;
                }
                Files.deleteIfExists(path);
            }
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }

    @Scheduled(fixedDelayString = "${teahome.download.reaper-ms:30000}", initialDelayString = "5000")
    public void reaper() {
        try {
            int maxRecover = config.intValue("download.max_recover_count", 3);
            repo.recoverExpiredLeases(maxRecover);
            Path root = Path.of(downloadDir).toAbsolutePath().normalize();
            long maxFileBytes = config.longValue("download.max_file_bytes", 8_589_934_592L);
            for (JobRow row : repo.cleanupCandidates(50)) {
                Path jobDir = root.resolve(row.id().toString());
                deleteTree(jobDir);
                if ("deleting".equals(row.status())) {
                    repo.deleteCompleted(row.id());
                } else if ("queued".equals(row.status())) {
                    repo.finishCleanupById(row.id(), maxFileBytes);
                } else {
                    repo.finishCleanupById(row.id(), 0L);
                }
            }
        } catch (Exception e) {
            log.warn("下载清理巡检失败：{}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${teahome.download.ttl-check-ms:900000}", initialDelayString = "10000")
    public void ttlCleanup() {
        try {
            Path root = Path.of(downloadDir).toAbsolutePath().normalize();
            for (JobRow row : repo.expiredReady(100)) {
                if (row.outputFile() != null && !row.outputFile().isBlank()) {
                    Path output = root.resolve(row.id().toString()).resolve(row.outputFile()).normalize();
                    if (output.startsWith(root)) {
                        Files.deleteIfExists(output);
                    }
                }
                repo.expireReady(row.id());
            }
            for (JobRow row : repo.expiredTerminalRows(100)) {
                deleteTree(root.resolve(row.id().toString()));
            }
        } catch (Exception e) {
            log.warn("下载 TTL 清理失败：{}", e.getClass().getSimpleName());
        }
    }

    private static final class JobAborted extends RuntimeException {
    }
}
