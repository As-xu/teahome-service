package com.teaplayer.teahome.api.download;

import java.time.OffsetDateTime;
import java.util.List;

/** Wire shapes for the remote-download API (contract v0.5). */
public final class DownloadDtos {

    private DownloadDtos() {
    }

    public record CreateRequest(
            String clientJobId,
            String playlistUrl,
            String title,
            String lineName,
            String episodeName,
            String sourceId,
            String itemId,
            String coverUrl,
            java.util.Map<String, String> headers) {
    }

    public record Progress(
            int segmentsTotal,
            int segmentsDone,
            long bytesDownloaded,
            long bytesTotal,
            double percent) {
    }

    public record Error(String code, String message, boolean retryable) {
    }

    public record Job(
            String id,
            String clientJobId,
            String status,
            String title,
            String lineName,
            String episodeName,
            String sourceId,
            String itemId,
            String sourceHost,
            String coverUrl,
            Progress progress,
            String fileName,
            long fileSize,
            long durationMs,
            String sha256,
            Error error,
            int retryCount,
            OffsetDateTime createdAt,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            OffsetDateTime updatedAt,
            OffsetDateTime expiresAt,
            OffsetDateTime acknowledgedAt,
            boolean serverPaused,
            String pauseReason,
            boolean cleanupPending) {
    }

    public record JobList(List<Job> jobs, OffsetDateTime serverTime, String nextCursor) {
    }

    public record Capabilities(
            boolean enabled,
            String disabledReason,
            boolean ffmpeg,
            boolean ffprobe,
            boolean workerHealthy,
            boolean tlsRequired,
            boolean canCreate,
            String requiredScope,
            List<String> formats,
            long maxFileBytes,
            int maxDurationSeconds,
            int maxSegments,
            int maxConcurrentJobs,
            int maxRunningJobsPerToken,
            int maxActiveJobsPerToken,
            long maxDiskBytesPerToken,
            int maxRetries,
            int ttlHours,
            int maxFileStreamsGlobal,
            int maxFileStreamsPerToken,
            OffsetDateTime serverTime) {
    }
}
