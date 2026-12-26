package com.teaplayer.teahome.api.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** 阶段3：默认磁盘配额调高后，B3 场景（单 token 两条并发、一条运行一条排队）不再 507。 */
class DownloadQuotaTest {

    private static final long GIB = 1024L * 1024L * 1024L;

    @Test
    void b3TwoJobsFitWithinRaisedDefaults() {
        long maxFile = DownloadService.DEFAULT_MAX_FILE_BYTES;
        assertEquals(8 * GIB, maxFile);
        long tokenQuota = DownloadService.DEFAULT_TOKEN_DISK_QUOTA;
        assertEquals(40 * GIB, tokenQuota);
        long globalQuota = DownloadService.DEFAULT_GLOBAL_DISK_QUOTA;
        assertEquals(64 * GIB, globalQuota);

        // 1 条运行中任务：claim 把预占提升到 2×max_file_bytes（16 GiB），另有 ready 文件 ≈1.2 MiB。
        long running = 2 * maxFile;
        long readyFileBytes = 1_200_000L;
        long usedBeforeNew = running + readyFileBytes;

        // 新任务创建只预占 1×max_file_bytes（8 GiB）→ 约 24 GiB ≤ 40 GiB（B3 第二条不该 507）。
        assertTrue(DownloadService.withinDiskQuota(usedBeforeNew, maxFile, tokenQuota));
        assertTrue(DownloadService.withinDiskQuota(usedBeforeNew, maxFile, globalQuota));

        // 旧默认 24 GiB 会刚好超限（D5 根因）。
        assertFalse(DownloadService.withinDiskQuota(usedBeforeNew, maxFile, 24 * GIB));

        // 全局 2 条并发各 16 GiB + 1 条排队 8 GiB + ready 1.2 MiB ≤ 64 GiB。
        assertTrue(DownloadService.withinDiskQuota(2 * running + readyFileBytes, maxFile, globalQuota));

        // 边界：恰好等于上限允许；超 1 字节拒绝。
        long exactUsed = tokenQuota - maxFile;
        assertTrue(DownloadService.withinDiskQuota(exactUsed, maxFile, tokenQuota));
        assertFalse(DownloadService.withinDiskQuota(exactUsed + 1, maxFile, tokenQuota));

        // 已超配额（used > limit）也必须拒绝，不能因减法为负误判。
        assertFalse(DownloadService.withinDiskQuota(tokenQuota + 1, maxFile, tokenQuota));
    }

    @Test
    void seedMigrationDefaultsMatchCode() throws Exception {
        try (var in = DownloadQuotaTest.class
                .getResourceAsStream("/db/migration/R__10_seed_config_defs.sql")) {
            assertNotNull(in);
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains(
                    "('download.disk_quota_bytes', 'download', 'bytes', '68719476736'::jsonb"));
            assertTrue(sql.contains(
                    "('download.max_disk_bytes_per_token', 'download', 'bytes', '42949672960'::jsonb"));
        }
    }
}
