package com.teaplayer.teahome.api.download;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.teaplayer.teahome.auth.TokenAuthFilter;
import com.teaplayer.teahome.auth.TokenPrincipal;
import com.teaplayer.teahome.api.ApiException;

import jakarta.servlet.http.HttpServletRequest;

/** Remote-download API, contract v0.5. File streaming lives in a follow-up controller. */
@RestController
@RequestMapping("/v1/download")
public class DownloadController {

    private final DownloadService service;

    public DownloadController(DownloadService service) {
        this.service = service;
    }

    @GetMapping("/capabilities")
    public ResponseEntity<DownloadDtos.Capabilities> capabilities(
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal,
            HttpServletRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.capabilities(principal, request));
    }

    @PostMapping("/jobs")
    public ResponseEntity<DownloadDtos.Job> create(
            @RequestBody(required = false) DownloadDtos.CreateRequest body,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal,
            HttpServletRequest request) {
        DownloadService.CreateResult result = service.create(principal, body, request);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.created() ? 201 : 200)
                .cacheControl(CacheControl.noStore());
        if (result.created()) {
            builder.header(HttpHeaders.LOCATION, "/v1/download/jobs/" + result.job().id());
        }
        return builder.body(result.job());
    }

    @GetMapping("/jobs")
    public ResponseEntity<DownloadDtos.JobList> list(
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.list(principal, status, limit, cursor));
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<DownloadDtos.Job> get(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.get(principal, id));
    }

    @PostMapping("/jobs/{id}/cancel")
    public ResponseEntity<DownloadDtos.Job> cancel(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.cancel(principal, id));
    }

    @PostMapping("/jobs/{id}/retry")
    public ResponseEntity<DownloadDtos.Job> retry(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.retry(principal, id));
    }

    @PostMapping("/jobs/{id}/ack")
    public ResponseEntity<DownloadDtos.Job> ack(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.ack(principal, id));
    }

    @DeleteMapping("/jobs/{id}")
    public ResponseEntity<Void> delete(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        service.delete(principal, id);
        return ResponseEntity.noContent()
                .cacheControl(CacheControl.noStore())
                .build();
    }

    @GetMapping("/jobs/{id}/file")
    public ResponseEntity<StreamingResponseBody> file(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal,
            @RequestHeader(name = "Range", required = false) String range,
            @RequestHeader(name = "If-Range", required = false) String ifRange) {
        DownloadService.FileInfo info = service.fileInfo(principal, id);
        DownloadService.ByteRange slice = service.parseRange(range, ifRange, info);
        if (!service.acquireStream(principal.id())) {
            throw new ApiException(429, "E_DL_TOO_MANY_STREAMS", "同时回传的文件过多，请稍后再试", 2000L);
        }
        long length = slice.end() - slice.start() + 1;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(slice.partial() ? 206 : 200)
                .header(HttpHeaders.CONTENT_TYPE, "video/mp4")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(length))
                .header(HttpHeaders.ETAG, "\"" + info.sha256() + "\"")
                .header("X-TeaHome-Sha256", info.sha256())
                .header("X-TeaHome-File-Size", Long.toString(info.size()))
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(info.fileName()))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore());
        if (slice.partial()) {
            builder.header(HttpHeaders.CONTENT_RANGE,
                    "bytes " + slice.start() + "-" + slice.end() + "/" + info.size());
        }
        StreamingResponseBody body = output -> {
            try (InputStream in = Files.newInputStream(info.path())) {
                in.skipNBytes(slice.start());
                byte[] buffer = new byte[16 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int max = (int) Math.min(buffer.length, remaining);
                    int read = in.read(buffer, 0, max);
                    if (read < 0) {
                        break;
                    }
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
                output.flush();
            } finally {
                service.releaseStream(principal.id());
            }
        };
        try {
            return builder.body(body);
        } catch (RuntimeException | Error e) {
            service.releaseStream(principal.id());
            throw e;
        }
    }

    @RequestMapping(value = "/jobs/{id}/file", method = org.springframework.web.bind.annotation.RequestMethod.HEAD)
    public ResponseEntity<Void> headFile(
            @PathVariable("id") String id,
            @RequestAttribute(name = TokenAuthFilter.ATTRIBUTE, required = false) TokenPrincipal principal) {
        DownloadService.FileInfo info = service.fileInfo(principal, id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "video/mp4")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(info.size()))
                .header(HttpHeaders.ETAG, "\"" + info.sha256() + "\"")
                .header("X-TeaHome-Sha256", info.sha256())
                .header("X-TeaHome-File-Size", Long.toString(info.size()))
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(info.fileName()))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private static String contentDisposition(String fileName) {
        String fallback = fileName == null || fileName.isBlank() ? "TeaPlayer.mp4" : fileName;
        String encoded = URLEncoder.encode(fallback, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"TeaPlayer.mp4\"; filename*=UTF-8''" + encoded;
    }
}
