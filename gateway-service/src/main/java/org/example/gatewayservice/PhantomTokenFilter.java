package org.example.gatewayservice;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.gatewayservice.auth.InternalToken;
import org.example.gatewayservice.auth.PhantomTokenResolver;
import org.example.gatewayservice.auth.ResolvedTokenContext;
import org.example.gatewayservice.auth.TokenResolutionRequest;
import org.example.gatewayservice.auth.exception.DpopValidationException;
import org.example.gatewayservice.auth.exception.TokenResolutionException;
import org.example.gatewayservice.core.config.GatewayProperties;
import org.example.gatewayservice.grpc.CircuitOpenException;
import org.example.gatewayservice.routing.RouteAudienceResolver;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.OptionalLong;

@Slf4j
@Component
@RequiredArgsConstructor
public class PhantomTokenFilter extends OncePerRequestFilter {

    private static final String DPOP_HEADER = "DPoP";
    /** RFC 9449 section 7.1: a DPoP-bound token is presented under its own scheme, never as Bearer. */
    private static final String DPOP_SCHEME_PREFIX = "DPoP ";

    private static final String SUPPORTED_ALGS = "algs=\"ES256 PS256\"";
    private static final String CHALLENGE = "DPoP " + SUPPORTED_ALGS;
    private static final String CHALLENGE_INVALID_PROOF = "DPoP error=\"invalid_dpop_proof\", " + SUPPORTED_ALGS;
    private static final String CHALLENGE_INVALID_TOKEN = "DPoP error=\"invalid_token\", " + SUPPORTED_ALGS;

    private final RouteAudienceResolver routeAudienceResolver;
    private final PhantomTokenResolver phantomTokenResolver;
    private final GatewayProperties gatewayProperties;
    private final JsonMapper jsonMapper;
    private final MeterRegistry meterRegistry;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) throws ServletException {
        String path = request.getRequestURI();

        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        // Every answer is specific to the caller, so no browser or proxy may keep a copy
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        Optional<String> audience = routeAudienceResolver.audienceFor(request.getRequestURI());

        if (audience.isEmpty()) {
            // Mostly internet scanners: counted so a spike can alert, but not worth a log line each
            meterRegistry.counter("gateway.requests.unmapped").increment();
            log.debug("No route for {} {}", request.getMethod(), request.getRequestURI());
            writeProblem(request, response, HttpStatus.NOT_FOUND, null, null);
            return;
        }

        String opaqueToken = extractAccessToken(request);
        String dpopProof = request.getHeader(DPOP_HEADER);

        if (opaqueToken == null || dpopProof == null) {
            writeProblem(request, response, HttpStatus.UNAUTHORIZED,
                    "Missing Authorization or DPoP Header", CHALLENGE);
            return;
        }

        InternalToken internalToken;

        try {
            internalToken = phantomTokenResolver.resolve(new TokenResolutionRequest(
                    opaqueToken, dpopProof, request.getMethod(),
                    gatewayProperties.publicBaseUrl() + request.getRequestURI(), audience.get()));
        } catch (DpopValidationException e) {
            log.debug("Rejected DPoP proof: {}", e.getMessage());
            writeProblem(request, response, HttpStatus.UNAUTHORIZED, "Invalid DPoP proof", CHALLENGE_INVALID_PROOF);
            return;
        } catch (TokenResolutionException e) {
            log.debug("Rejected access token: {}", e.getMessage());
            writeProblem(request, response, HttpStatus.UNAUTHORIZED, "Invalid access token", CHALLENGE_INVALID_TOKEN);
            return;
        } catch (StatusRuntimeException e) {
            OptionalLong retryAfter = CircuitOpenException.retryAfterSeconds(e.getStatus());

            if (retryAfter.isPresent()) {
                response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter.getAsLong()));
            } else {
                log.warn("Authorization service call failed with {}", e.getStatus());
            }
            writeProblem(request, response, authServiceFailureStatus(e.getStatus().getCode()), null, null);
            return;
        } catch (DataAccessException e) {
            // Without Redis a replayed proof cannot be detected, so the request must not go through
            log.warn("Rejecting request, Redis is unavailable", e);
            writeProblem(request, response, HttpStatus.SERVICE_UNAVAILABLE, null, null);
            return;
        }

        try {
            ResolvedTokenContext.set(internalToken);
            filterChain.doFilter(request, response);
        } finally {
            ResolvedTokenContext.clear();
        }
    }

    /**
     * A failing authorization-service call is the gateway's upstream problem, never a problem with the client's
     * credentials, so it must not surface as 401 regardless of the status authorization-service returned.
     */
    private static HttpStatus authServiceFailureStatus(Status.Code code) {
        return switch (code) {
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case DEADLINE_EXCEEDED -> HttpStatus.GATEWAY_TIMEOUT;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    private void writeProblem(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                              String detail, String wwwAuthenticate) throws IOException {

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setInstance(URI.create(request.getRequestURI()));

        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        if (wwwAuthenticate != null) response.setHeader(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);

        jsonMapper.writeValue(response.getOutputStream(), problem);
    }

    private String extractAccessToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);

        // Scheme names are case-insensitive (RFC 9110 section 11.1)
        if (header == null || !header.regionMatches(true, 0, DPOP_SCHEME_PREFIX, 0, DPOP_SCHEME_PREFIX.length()))
            return null;

        return header.substring(DPOP_SCHEME_PREFIX.length());
    }
}
