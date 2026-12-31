package org.example.gatewayservice.core.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Answers 413 to a request body larger than any valid one. A body that declares its size is refused before the caller
 * is even authenticated. A chunked one doesn't declare it, so its bytes are counted while they are read.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class BodySizeLimitFilter extends OncePerRequestFilter {

    private final long limit;
    private final HandlerExceptionResolver exceptionResolver;

    public BodySizeLimitFilter(@Value("${gateway.max-body-size}") DataSize limit,
                               @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        this.limit = limit.toBytes();
        this.exceptionResolver = exceptionResolver;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > limit) {
            // No controller is involved yet, so GatewayExceptionHandler has to be asked for the answer
            exceptionResolver.resolveException(request, response, null, tooLarge());
            return;
        }
        chain.doFilter(new LimitedRequest(request), response);
    }

    /** Not an IOException: those are reported as malformed JSON, a 400. */
    private ErrorResponseException tooLarge() {
        ErrorResponseException exception = new ErrorResponseException(HttpStatus.CONTENT_TOO_LARGE);
        exception.setDetail("The request body must not be larger than " + limit + " bytes.");
        return exception;
    }

    private class LimitedRequest extends HttpServletRequestWrapper {

        private ServletInputStream body;

        LimitedRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (body == null) body = new LimitedInputStream(super.getInputStream());
            return body;
        }

        /** The inherited reader would go around the limit. */
        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(
                    getInputStream(), encoding != null ? encoding : StandardCharsets.UTF_8.name()));
        }
    }

    private class LimitedInputStream extends ServletInputStream {

        private final ServletInputStream source;
        private long count;

        LimitedInputStream(ServletInputStream source) {
            this.source = source;
        }

        @Override
        public int read() throws IOException {
            int value = source.read();
            if (value >= 0) count(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = source.read(buffer, offset, length);
            if (read > 0) count(read);
            return read;
        }

        private void count(int bytes) {
            count += bytes;
            if (count > limit) throw tooLarge();
        }

        @Override
        public boolean isFinished() {
            return source.isFinished();
        }

        @Override
        public boolean isReady() {
            return source.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            source.setReadListener(listener);
        }
    }
}
