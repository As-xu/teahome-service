package com.teaplayer.teahome.api.download;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Persistence for {@code teaplayer_download_job}. */
@Repository
public class DownloadRepository {

    private final JdbcClient jdbc;

    public DownloadRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record JobRow(
            UUID id,
            long tokenId,
            String clientJobId,
            String requestHash,
            String playlistUrl,
            String playlistHash,
            String sourceHost,
            String title,
            String lineName,
            String episodeName,
            String sourceId,
            String itemId,
            String coverUrl,
            String status,
            OffsetDateTime deleteRequestedAt,
            boolean cleanupPending,
            boolean serverPaused,
            String pauseReason,
            int segmentsTotal,
            int segmentsDone,
            long bytesDownloaded,
            long bytesTotal,
            long reservedBytes,
            String fileName,
            String outputFile,
            long fileSize,
            long durationMs,
            String sha256,
            String errorCode,
            String errorMessage,
            boolean retryable,
            int retryCount,
            int recoverCount,
            String leaseOwner,
            OffsetDateTime leaseUntil,
            long leaseEpoch,
            OffsetDateTime lastProgressAt,
            String workerId,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            OffsetDateTime expiresAt,
            OffsetDateTime acknowledgedAt,
            String requestHeaders) {
    }

    private static final String COLUMNS = """
            id, token_id, client_job_id, request_hash, playlist_url, playlist_hash,
            source_host, title, line_name, episode_name, source_id, item_id, cover_url,
            status, delete_requested_at, cleanup_pending, server_paused, pause_reason,
            segments_total, segments_done, bytes_downloaded, bytes_total, reserved_bytes,
            file_name, output_file, file_size, duration_ms, sha256, error_code, error_message,
            retryable, retry_count, recover_count, lease_owner, lease_until, lease_epoch,
            last_progress_at, worker_id, created_at, updated_at, started_at, finished_at,
            expires_at, acknowledged_at, request_headers
            """;

    private static JobRow map(ResultSet rs, int rowNum) throws SQLException {
        return new JobRow(
                rs.getObject("id", UUID.class),
                rs.getLong("token_id"),
                rs.getString("client_job_id"),
                rs.getString("request_hash"),
                rs.getString("playlist_url"),
                rs.getString("playlist_hash"),
                rs.getString("source_host"),
                rs.getString("title"),
                rs.getString("line_name"),
                rs.getString("episode_name"),
                rs.getString("source_id"),
                rs.getString("item_id"),
                rs.getString("cover_url"),
                rs.getString("status"),
                rs.getObject("delete_requested_at", OffsetDateTime.class),
                rs.getBoolean("cleanup_pending"),
                rs.getBoolean("server_paused"),
                rs.getString("pause_reason"),
                rs.getInt("segments_total"),
                rs.getInt("segments_done"),
                rs.getLong("bytes_downloaded"),
                rs.getLong("bytes_total"),
                rs.getLong("reserved_bytes"),
                rs.getString("file_name"),
                rs.getString("output_file"),
                rs.getLong("file_size"),
                rs.getLong("duration_ms"),
                rs.getString("sha256"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getBoolean("retryable"),
                rs.getInt("retry_count"),
                rs.getInt("recover_count"),
                rs.getString("lease_owner"),
                rs.getObject("lease_until", OffsetDateTime.class),
                rs.getLong("lease_epoch"),
                rs.getObject("last_progress_at", OffsetDateTime.class),
                rs.getString("worker_id"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getObject("acknowledged_at", OffsetDateTime.class),
                rs.getString("request_headers"));
    }

    public Optional<JobRow> findActiveByClient(long tokenId, String clientJobId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE token_id = :tokenId AND client_job_id = :clientJobId AND status <> 'deleting'")
                .param("tokenId", tokenId)
                .param("clientJobId", clientJobId)
                .query(DownloadRepository::map)
                .optional();
    }

    public Optional<JobRow> findVisible(long tokenId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE token_id = :tokenId AND id = :id AND status <> 'deleting'")
                .param("tokenId", tokenId)
                .param("id", id)
                .query(DownloadRepository::map)
                .optional();
    }

    public List<JobRow> list(long tokenId, String filter, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                + "WHERE token_id = :tokenId AND status <> 'deleting'");
        if ("active".equals(filter)) {
            sql.append(" AND status IN ('queued','resolving','downloading','merging')");
        } else if (filter != null && !filter.isBlank() && !"all".equals(filter)) {
            sql.append(" AND status = :status");
        }
        sql.append(" ORDER BY updated_at DESC, id DESC LIMIT :limit OFFSET :offset");
        var statement = jdbc.sql(sql.toString())
                .param("tokenId", tokenId)
                .param("limit", limit)
                .param("offset", offset);
        if (filter != null && !filter.isBlank() && !"all".equals(filter) && !"active".equals(filter)) {
            statement = statement.param("status", filter);
        }
        return statement.query(DownloadRepository::map).list();
    }

    public long sumReservedAndFile() {
        return jdbc.sql("SELECT coalesce(sum(reserved_bytes + file_size), 0) "
                        + "FROM teaplayer_download_job")
                .query(Long.class)
                .single();
    }

    public long sumReservedAndFile(long tokenId) {
        return jdbc.sql("SELECT coalesce(sum(reserved_bytes + file_size), 0) "
                        + "FROM teaplayer_download_job WHERE token_id = :tokenId")
                .param("tokenId", tokenId)
                .query(Long.class)
                .single();
    }

    public int countActive(long tokenId) {
        return jdbc.sql("SELECT count(*) FROM teaplayer_download_job "
                        + "WHERE token_id = :tokenId AND status IN ('queued','resolving','downloading','merging')")
                .param("tokenId", tokenId)
                .query(Integer.class)
                .single();
    }

    public void insert(JobRow row) {
        jdbc.sql("""
                INSERT INTO teaplayer_download_job
                    (id, token_id, client_job_id, request_hash, playlist_url, playlist_hash,
                     source_host, title, line_name, episode_name, source_id, item_id, cover_url,
                     status, reserved_bytes, file_name, request_headers)
                VALUES
                    (:id, :tokenId, :clientJobId, :requestHash, :playlistUrl, :playlistHash,
                     :sourceHost, :title, :lineName, :episodeName, :sourceId, :itemId, :coverUrl,
                     'queued', :reservedBytes, :fileName, :requestHeaders)
                """)
                .param("id", row.id())
                .param("tokenId", row.tokenId())
                .param("clientJobId", row.clientJobId())
                .param("requestHash", row.requestHash())
                .param("playlistUrl", row.playlistUrl())
                .param("playlistHash", row.playlistHash())
                .param("sourceHost", row.sourceHost())
                .param("title", row.title())
                .param("lineName", row.lineName())
                .param("episodeName", row.episodeName())
                .param("sourceId", row.sourceId())
                .param("itemId", row.itemId())
                .param("coverUrl", row.coverUrl())
                .param("reservedBytes", row.reservedBytes())
                .param("fileName", row.fileName())
                .param("requestHeaders", row.requestHeaders())
                .update();
    }

    public Optional<JobRow> cancel(long tokenId, UUID id) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = 'canceled', finished_at = now(), expires_at = now() + interval '24 hours', "
                        + "    cleanup_pending = true, server_paused = false, pause_reason = null, "
                        + "    error_code = null, error_message = null, updated_at = now() "
                        + "WHERE token_id = :tokenId AND id = :id AND status <> 'deleting' "
                        + "  AND status IN ('queued','resolving','downloading','merging') "
                        + "RETURNING " + COLUMNS)
                .param("tokenId", tokenId)
                .param("id", id)
                .query(DownloadRepository::map)
                .optional();
    }

    public Optional<JobRow> retry(long tokenId, UUID id, int maxRetries, long reservedBytes) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = 'queued', cleanup_pending = true, server_paused = false, "
                        + "    pause_reason = null, retry_count = retry_count + 1, recover_count = 0, "
                        + "    reserved_bytes = :reservedBytes, error_code = null, error_message = null, "
                        + "    retryable = false, segments_total = 0, segments_done = 0, "
                        + "    bytes_downloaded = 0, bytes_total = 0, file_size = 0, duration_ms = 0, "
                        + "    sha256 = '', output_file = '', lease_owner = null, lease_until = null, "
                        + "    lease_epoch = lease_epoch, acknowledged_at = null, started_at = null, "
                        + "    finished_at = null, expires_at = null, updated_at = now() "
                        + "WHERE token_id = :tokenId AND id = :id AND status <> 'deleting' "
                        + "  AND cleanup_pending = false AND retry_count < :maxRetries "
                        + "  AND (status = 'canceled' OR status = 'expired' OR "
                        + "       (status = 'failed' AND retryable = true)) "
                        + "RETURNING " + COLUMNS)
                .param("tokenId", tokenId)
                .param("id", id)
                .param("maxRetries", maxRetries)
                .param("reservedBytes", reservedBytes)
                .query(DownloadRepository::map)
                .optional();
    }

    public boolean delete(long tokenId, UUID id) {
        int rows = jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = 'deleting', delete_requested_at = now(), cleanup_pending = true, "
                        + "    updated_at = now() "
                        + "WHERE token_id = :tokenId AND id = :id AND status <> 'deleting'")
                .param("tokenId", tokenId)
                .param("id", id)
                .update();
        return rows > 0;
    }

    public Optional<JobRow> ack(long tokenId, UUID id) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET acknowledged_at = coalesce(acknowledged_at, now()), updated_at = now() "
                        + "WHERE token_id = :tokenId AND id = :id AND status = 'ready' "
                        + "RETURNING " + COLUMNS)
                .param("tokenId", tokenId)
                .param("id", id)
                .query(DownloadRepository::map)
                .optional();
    }

    public void lockQuotaGlobal() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota'))").query().singleRow();
    }

    public void lockQuotaToken(long tokenId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota:' || :tokenId))")
                .param("tokenId", tokenId)
                .query()
                .singleRow();
    }

    public Optional<String> heartbeat() {
        return jdbc.sql("SELECT meta_value FROM teaplayer_service_meta WHERE meta_key = 'download_worker_heartbeat'")
                .query(String.class)
                .optional();
    }

    public void upsertHeartbeat(String json) {
        jdbc.sql("""
                INSERT INTO teaplayer_service_meta (meta_key, meta_value, updated_at)
                VALUES ('download_worker_heartbeat', :json, now())
                ON CONFLICT (meta_key) DO UPDATE SET meta_value = excluded.meta_value, updated_at = now()
                """)
                .param("json", json)
                .update();
    }

    /**
     * 在全局→token 顾问锁内认领一个 queued 任务。Phase 1 单 worker 进程，但 SQL 仍按
     * 设计文档的锁顺序和配额上限执行。
     */
    @Transactional
    public Optional<JobRow> claim(String workerId, int maxConcurrent, int maxRunningPerToken,
                                  long maxFileBytes, long globalDiskQuota, long tokenDiskQuota) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota'))").query().singleRow();
        int running = jdbc.sql("SELECT count(*) FROM teaplayer_download_job "
                        + "WHERE status IN ('resolving','downloading','merging') "
                        + "   OR (status = 'deleting' AND lease_owner IS NOT NULL)")
                .query(Integer.class)
                .single();
        if (running >= maxConcurrent) {
            return Optional.empty();
        }
        List<Long> tokens = jdbc.sql("""
                        SELECT token_id
                          FROM teaplayer_download_job
                         WHERE status = 'queued'
                           AND cleanup_pending = false
                           AND server_paused = false
                         GROUP BY token_id
                         ORDER BY min(created_at), token_id
                         LIMIT 20
                        """)
                .query(Long.class)
                .list();
        for (Long tokenId : tokens) {
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota:' || :tokenId))")
                    .param("tokenId", tokenId)
                    .query()
                    .singleRow();
            int tokenRunning = jdbc.sql("SELECT count(*) FROM teaplayer_download_job "
                            + "WHERE token_id = :tokenId "
                            + "  AND (status IN ('resolving','downloading','merging') "
                            + "       OR (status = 'deleting' AND lease_owner IS NOT NULL))")
                    .param("tokenId", tokenId)
                    .query(Integer.class)
                    .single();
            if (tokenRunning >= maxRunningPerToken) {
                continue;
            }
            Optional<JobRow> candidate = jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                            + "WHERE token_id = :tokenId AND status = 'queued' "
                            + "  AND cleanup_pending = false AND server_paused = false "
                            + "ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED")
                    .param("tokenId", tokenId)
                    .query(DownloadRepository::map)
                    .optional();
            if (candidate.isEmpty()) {
                continue;
            }
            JobRow row = candidate.get();
            long globalUsed = sumReservedAndFile();
            long tokenUsed = sumReservedAndFile(tokenId);
            long delta = Math.max(0L, maxFileBytes * 2L - row.reservedBytes());
            if (globalUsed + delta > globalDiskQuota || tokenUsed + delta > tokenDiskQuota) {
                continue;
            }
            return jdbc.sql("UPDATE teaplayer_download_job "
                            + "SET status = 'resolving', lease_owner = :workerId, "
                            + "    lease_until = now() + interval '2 minutes', lease_epoch = lease_epoch + 1, "
                            + "    worker_id = :workerId, reserved_bytes = :reserved, "
                            + "    started_at = coalesce(started_at, now()), updated_at = now() "
                            + "WHERE id = :id AND status = 'queued' AND cleanup_pending = false "
                            + "  AND server_paused = false "
                            + "RETURNING " + COLUMNS)
                    .param("workerId", workerId)
                    .param("reserved", maxFileBytes * 2L)
                    .param("id", row.id())
                    .query(DownloadRepository::map)
                    .optional();
        }
        return Optional.empty();
    }

    public boolean renewLease(UUID id, String workerId, long epoch) {
        return jdbc.sql("UPDATE teaplayer_download_job SET lease_until = now() + interval '2 minutes', "
                        + "updated_at = now() WHERE id = :id AND lease_owner = :workerId "
                        + "AND lease_epoch = :epoch AND status IN ('resolving','downloading','merging')")
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean updateProgress(UUID id, String workerId, long epoch, String status,
                                  int segmentsTotal, int segmentsDone, long bytesDownloaded,
                                  long bytesTotal, long lastProgressAtEpochMs) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = :status, segments_total = :segmentsTotal, "
                        + "    segments_done = :segmentsDone, bytes_downloaded = :bytesDownloaded, "
                        + "    bytes_total = :bytesTotal, last_progress_at = now(), updated_at = now() "
                        + "WHERE id = :id AND lease_owner = :workerId AND lease_epoch = :epoch "
                        + "  AND status IN ('resolving','downloading')")
                .param("status", status)
                .param("segmentsTotal", segmentsTotal)
                .param("segmentsDone", segmentsDone)
                .param("bytesDownloaded", bytesDownloaded)
                .param("bytesTotal", bytesTotal)
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean markMerging(UUID id, String workerId, long epoch) {
        return jdbc.sql("UPDATE teaplayer_download_job SET status = 'merging', last_progress_at = now(), "
                        + "updated_at = now() WHERE id = :id AND lease_owner = :workerId "
                        + "AND lease_epoch = :epoch AND status IN ('resolving','downloading')")
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean publishReady(UUID id, String workerId, long epoch, String outputFile,
                                long fileSize, long durationMs, String sha256, int segmentsTotal,
                                long bytesDownloaded, int ttlHours) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = 'ready', output_file = :outputFile, file_size = :fileSize, "
                        + "    duration_ms = :durationMs, sha256 = :sha256, segments_total = :segmentsTotal, "
                        + "    segments_done = :segmentsTotal, bytes_downloaded = :bytesDownloaded, "
                        + "    bytes_total = :bytesDownloaded, reserved_bytes = 0, cleanup_pending = false, "
                        + "    server_paused = false, pause_reason = null, error_code = null, error_message = null, "
                        + "    retryable = false, lease_owner = null, lease_until = null, "
                        + "    finished_at = now(), expires_at = now() + (:ttlHours * interval '1 hour'), "
                        + "    updated_at = now() "
                        + "WHERE id = :id AND lease_owner = :workerId AND lease_epoch = :epoch "
                        + "  AND status = 'merging'")
                .param("outputFile", outputFile)
                .param("fileSize", fileSize)
                .param("durationMs", durationMs)
                .param("sha256", sha256)
                .param("segmentsTotal", segmentsTotal)
                .param("bytesDownloaded", bytesDownloaded)
                .param("ttlHours", ttlHours)
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean markFailed(UUID id, String workerId, long epoch, String errorCode,
                              String errorMessage, boolean retryable) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET status = 'failed', error_code = :errorCode, error_message = :errorMessage, "
                        + "    retryable = :retryable, cleanup_pending = true, "
                        + "    finished_at = now(), expires_at = now() + interval '24 hours', updated_at = now() "
                        + "WHERE id = :id AND lease_owner = :workerId AND lease_epoch = :epoch "
                        + "  AND status IN ('resolving','downloading','merging')")
                .param("errorCode", errorCode)
                .param("errorMessage", errorMessage)
                .param("retryable", retryable)
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean finishCleanup(UUID id, String workerId, long epoch, boolean releaseReservation) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET cleanup_pending = false, lease_owner = null, lease_until = null, "
                        + "    reserved_bytes = CASE WHEN :release THEN 0 ELSE reserved_bytes END, "
                        + "    updated_at = now() "
                        + "WHERE id = :id AND lease_owner = :workerId AND lease_epoch = :epoch")
                .param("release", releaseReservation)
                .param("id", id)
                .param("workerId", workerId)
                .param("epoch", epoch)
                .update() > 0;
    }

    public boolean finishCleanupById(UUID id, long reservedBytes) {
        return jdbc.sql("UPDATE teaplayer_download_job "
                        + "SET cleanup_pending = false, lease_owner = null, lease_until = null, "
                        + "    reserved_bytes = :reservedBytes, updated_at = now() "
                        + "WHERE id = :id AND cleanup_pending = true "
                        + "  AND (lease_owner IS NULL OR lease_until < now())")
                .param("reservedBytes", reservedBytes)
                .param("id", id)
                .update() > 0;
    }

    @Transactional
    public int recoverExpiredLeases(int maxRecover) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota'))").query().singleRow();
        List<JobRow> rows = jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE status IN ('resolving','downloading','merging') AND lease_until < now() "
                        + "ORDER BY lease_until LIMIT 20 FOR UPDATE SKIP LOCKED")
                .query(DownloadRepository::map)
                .list();
        int changed = 0;
        for (JobRow row : rows) {
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('dl:quota:' || :tokenId))")
                    .param("tokenId", row.tokenId())
                    .query()
                    .singleRow();
            int recover = row.recoverCount() + 1;
            if (recover > maxRecover) {
                jdbc.sql("UPDATE teaplayer_download_job "
                                + "SET status = 'failed', error_code = 'E_DL_INTERNAL', "
                                + "    error_message = 'worker 多次丢失租约', retryable = false, "
                                + "    cleanup_pending = true, recover_count = :recover, "
                                + "    lease_owner = null, lease_until = null, "
                                + "    finished_at = now(), expires_at = now() + interval '24 hours', "
                                + "    updated_at = now() "
                                + "WHERE id = :id AND status IN ('resolving','downloading','merging')")
                        .param("recover", recover)
                        .param("id", row.id())
                        .update();
            } else {
                jdbc.sql("UPDATE teaplayer_download_job "
                                + "SET status = 'queued', cleanup_pending = true, recover_count = :recover, "
                                + "    lease_owner = null, lease_until = null, updated_at = now() "
                                + "WHERE id = :id AND status IN ('resolving','downloading','merging')")
                        .param("recover", recover)
                        .param("id", row.id())
                        .update();
            }
            changed++;
        }
        return changed;
    }

    public List<JobRow> expiredTerminalRows(int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE status IN ('canceled','failed','expired') "
                        + "  AND expires_at IS NOT NULL AND expires_at < now() "
                        + "ORDER BY expires_at LIMIT :limit")
                .param("limit", limit)
                .query(DownloadRepository::map)
                .list();
    }

    public Optional<JobRow> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job WHERE id = :id")
                .param("id", id)
                .query(DownloadRepository::map)
                .optional();
    }

    public List<JobRow> cleanupCandidates(int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE (cleanup_pending = true OR status = 'deleting') "
                        + "  AND (lease_owner IS NULL OR lease_until < now()) "
                        + "ORDER BY updated_at LIMIT :limit")
                .param("limit", limit)
                .query(DownloadRepository::map)
                .list();
    }

    public List<JobRow> expiredReady(int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM teaplayer_download_job "
                        + "WHERE status = 'ready' AND expires_at IS NOT NULL AND expires_at < now() "
                        + "ORDER BY expires_at LIMIT :limit")
                .param("limit", limit)
                .query(DownloadRepository::map)
                .list();
    }

    public boolean expireReady(UUID id) {
        return jdbc.sql("UPDATE teaplayer_download_job SET status = 'expired', error_code = 'E_DL_EXPIRED', "
                        + "error_message = '服务器上的文件已过期', retryable = false, file_size = 0, "
                        + " output_file = '', updated_at = now() WHERE id = :id AND status = 'ready'")
                .param("id", id)
                .update() > 0;
    }

    public boolean deleteCompleted(UUID id) {
        return jdbc.sql("DELETE FROM teaplayer_download_job WHERE id = :id AND status = 'deleting'")
                .param("id", id)
                .update() > 0;
    }
}
