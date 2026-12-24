package com.teaplayer.teahome.api.download;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 只做本地文件 remux：ffmpeg 不接触远程 URL，输出 MP4 并计算 sha256/duration。 */
@Component
public class Mp4Merger {

    private final String ffmpegPath;
    private final String ffprobePath;

    public Mp4Merger(@Value("${teahome.download.ffmpeg-path:${TEAHOME_FFMPEG_PATH:ffmpeg}}") String ffmpegPath,
                     @Value("${teahome.download.ffprobe-path:${TEAHOME_FFPROBE_PATH:ffprobe}}") String ffprobePath) {
        this.ffmpegPath = ffmpegPath;
        this.ffprobePath = ffprobePath;
    }

    public record Result(long fileSize, long durationMs, String sha256) {
    }

    public record ToolStatus(boolean ffmpeg, boolean ffprobe, String ffmpegVersion, String ffprobeVersion) {
    }

    public ToolStatus tools() {
        String ffmpegVersion = version(ffmpegPath);
        String ffprobeVersion = version(ffprobePath);
        return new ToolStatus(ffmpegVersion != null, ffprobeVersion != null,
                ffmpegVersion == null ? "" : ffmpegVersion,
                ffprobeVersion == null ? "" : ffprobeVersion);
    }

    public Result remux(Path attemptDir, String inputName, String tmpOutputName, Path output,
                        long maxFileBytes, long expectedDurationMs, int timeoutSeconds) {
        List<String> cmd = List.of(
                ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-protocol_whitelist", "file", "-allowed_extensions", "ts,m4s",
                "-i", inputName,
                "-map", "0:v:0?", "-map", "0:a:0?", "-c", "copy",
                "-movflags", "+faststart", "-threads", "2",
                "-fs", Long.toString(maxFileBytes),
                "-f", "mp4", tmpOutputName);
        ProcessResult merge = run(cmd, attemptDir, timeoutSeconds);
        if (merge.exitCode() != 0 || !Files.exists(attemptDir.resolve(tmpOutputName))) {
            String detail = merge.output().isBlank() ? "ffmpeg 未生成输出" : merge.output();
            throw new DownloadSafeHttp.DownloadFailure(
                    "E_DL_MERGE_FAILED", "合并 MP4 失败：" + truncate(detail, 300), true);
        }
        Path tmp = attemptDir.resolve(tmpOutputName);
        long size = size(tmp);
        if (size <= 0 || size > maxFileBytes) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_TOO_LARGE", "合并后的文件大小不合法", false);
        }
        try {
            Files.move(tmp, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_MERGE_FAILED", "保存 MP4 失败", true);
        }
        long durationMs = probeDurationMs(attemptDir, output.getFileName().toString());
        if (expectedDurationMs > 0) {
            long tolerance = Math.max(5_000L, Math.round(expectedDurationMs * 0.05));
            if (durationMs + tolerance < expectedDurationMs) {
                throw new DownloadSafeHttp.DownloadFailure(
                        "E_DL_MERGE_FAILED", "合并后的视频时长明显短于清单，可能被截断", true);
            }
        }
        String sha = sha256(output);
        return new Result(size, durationMs, sha);
    }

    private String version(String executable) {
        try {
            ProcessResult result = run(List.of(executable, "-version"), null, 10);
            if (result.exitCode() != 0) {
                return null;
            }
            String first = result.output().split("\\R", 2)[0].trim();
            return first.isBlank() ? null : first;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private long probeDurationMs(Path dir, String file) {
        try {
            ProcessResult result = run(List.of(ffprobePath, "-v", "error",
                    "-show_entries", "format=duration", "-of", "default=nw=1:nk=1", file), dir, 30);
            if (result.exitCode() != 0) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_MERGE_FAILED", "输出视频探测失败", true);
            }
            String text = result.output().trim();
            double seconds = Double.parseDouble(text);
            if (!(seconds > 0)) {
                throw new DownloadSafeHttp.DownloadFailure("E_DL_MERGE_FAILED", "输出视频时长不合法", true);
            }
            return Math.round(seconds * 1000.0);
        } catch (DownloadSafeHttp.DownloadFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_MERGE_FAILED", "输出视频探测失败", true);
        }
    }

    private static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int read;
            while ((read = in.read(buf)) >= 0) {
                digest.update(buf, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new DownloadSafeHttp.DownloadFailure("E_DL_INTERNAL", "计算文件校验失败", true);
        }
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1;
        }
    }

    private record ProcessResult(int exitCode, String output) {
    }

    private ProcessResult run(List<String> cmd, Path cwd, int timeoutSeconds) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        pb.redirectErrorStream(true);
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return new ProcessResult(127, "");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] chunk = new byte[4096];
                int read;
                while ((read = in.read(chunk)) >= 0) {
                    if (buffer.size() < 64 * 1024) {
                        buffer.write(chunk, 0, read);
                    }
                }
            } catch (IOException ignored) {
                // process closed
            }
        }, "download-tool-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                killTree(process);
                return new ProcessResult(124, "处理超时");
            }
            reader.join(2000);
            return new ProcessResult(process.exitValue(), buffer.toString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            killTree(process);
            return new ProcessResult(130, "处理被中断");
        }
    }

    private static void killTree(Process process) {
        try {
            List<ProcessHandle> handles = new ArrayList<>();
            process.descendants().forEach(handles::add);
            for (ProcessHandle h : handles) {
                h.destroy();
            }
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                for (ProcessHandle h : handles) {
                    h.destroyForcibly();
                }
                process.destroyForcibly();
            }
        } catch (Exception ignored) {
            process.destroyForcibly();
        }
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
