package io.tieringkv.webconsole.security;

import io.tieringkv.webconsole.common.ApiResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 控制台 HTTP 请求体大小硬上限过滤器（默认 2 MiB）：
 * <ul>
 *   <li>注册于 {@link JwtAuthenticationFilter} 之前（绝不标 {@code @Component} 防重复注册）；</li>
 *   <li>同时拦截显式 {@code Content-Length > maxBytes} 与无 {@code Content-Length}（chunked 流式读取超限）；</li>
 *   <li>超限直接返回固定 HTTP 413 JSON，不改动 OpenAPI 契约。</li>
 * </ul>
 */
public class RequestBodySizeLimitFilter extends OncePerRequestFilter {

    public static final long DEFAULT_MAX_BODY_BYTES = 2L * 1024L * 1024L;
    public static final int CODE_PAYLOAD_TOO_LARGE = 41300;

    private final ObjectMapper objectMapper;
    private final long maxBodyBytes;

    public RequestBodySizeLimitFilter(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_MAX_BODY_BYTES);
    }

    public RequestBodySizeLimitFilter(ObjectMapper objectMapper, long maxBodyBytes) {
        this.objectMapper = objectMapper;
        this.maxBodyBytes = Math.max(1024L, maxBodyBytes);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxBodyBytes) {
            writePayloadTooLarge(response);
            return;
        }
        BoundedBodyRequestWrapper wrapped = new BoundedBodyRequestWrapper(request, maxBodyBytes);
        try {
            filterChain.doFilter(wrapped, response);
        } catch (RuntimeException | ServletException ex) {
            if (isPayloadTooLarge(ex)) {
                if (!response.isCommitted()) {
                    writePayloadTooLarge(response);
                }
                return;
            }
            throw ex;
        }
    }

    /** 沿异常 cause 链检测是否由流式请求体超限触发。 */
    public static boolean isPayloadTooLarge(Throwable throwable) {
        Throwable cur = throwable;
        int depth = 0;
        while (cur != null && depth < 16) {
            if (cur instanceof PayloadTooLargeException) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    public long maxBodyBytes() {
        return maxBodyBytes;
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(
                ApiResponse.error(CODE_PAYLOAD_TOO_LARGE,
                        "请求体过大，最大允许 " + maxBodyBytes + " 字节")));
    }

    public static final class PayloadTooLargeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final long maxBodyBytes;

        public PayloadTooLargeException(long maxBodyBytes) {
            super("request body exceeds limit of " + maxBodyBytes + " bytes");
            this.maxBodyBytes = maxBodyBytes;
        }

        public long maxBodyBytes() {
            return maxBodyBytes;
        }
    }

    private static final class BoundedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final long maxBytes;
        private ServletInputStream boundedStream;
        private BufferedReader boundedReader;

        BoundedBodyRequestWrapper(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (boundedStream == null) {
                boundedStream = new BoundedServletInputStream(super.getInputStream(), maxBytes);
            }
            return boundedStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (boundedReader == null) {
                Charset charset = resolveCharset(getCharacterEncoding());
                boundedReader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
            }
            return boundedReader;
        }

        private static Charset resolveCharset(String encoding) {
            if (encoding == null || encoding.isBlank()) {
                return StandardCharsets.UTF_8;
            }
            try {
                return Charset.forName(encoding.trim());
            } catch (IllegalArgumentException ignored) {
                return StandardCharsets.UTF_8;
            }
        }
    }

    private static final class BoundedServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long maxBytes;
        private long totalRead;

        BoundedServletInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b != -1) {
                account(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = delegate.read(b, off, len);
            if (n > 0) {
                account(n);
            }
            return n;
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        private void account(int bytes) {
            totalRead += bytes;
            if (totalRead > maxBytes) {
                throw new PayloadTooLargeException(maxBytes);
            }
        }
    }
}
