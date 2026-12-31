package org.example.gatewayservice.core.error;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.Set;

/**
 * Translates downstream gRPC failures into RFC 9457 problem responses. The superclass does the same for the errors of
 * Spring itself, such as unreadable JSON or a missing header.
 *
 * <p>Downstream status descriptions are internal by default. They are only forwarded for validation-type codes,
 * which internal services must therefore keep client-safe.
 */
@RestControllerAdvice
public class GatewayExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Set<Status.Code> CLIENT_SAFE_DESCRIPTION_CODES = EnumSet.of(
            Status.Code.INVALID_ARGUMENT, Status.Code.FAILED_PRECONDITION, Status.Code.OUT_OF_RANGE);


    @ExceptionHandler(StatusRuntimeException.class)
    public ProblemDetail handleDownstreamStatus(StatusRuntimeException e) {
        Status status = e.getStatus();
        // The client's own credentials were already accepted by PhantomTokenFilter. A service rejecting the internal
        // token is a fault between the gateway and that service, which a 401 would blame on the client.
        HttpStatusCode httpStatus = status.getCode() == Status.Code.UNAUTHENTICATED
                ? HttpStatus.BAD_GATEWAY
                : GrpcStatusHttpMapper.toHttpStatus(status.getCode());

        if (httpStatus.is5xxServerError()) logger.warn("Downstream gRPC call failed with " + status, e);

        ProblemDetail problem = ProblemDetail.forStatus(httpStatus);

        if (CLIENT_SAFE_DESCRIPTION_CODES.contains(status.getCode()) && status.getDescription() != null)
            problem.setDetail(status.getDescription());

        return problem;
    }

    /** Names every wrong field, so a client can fix them all at once. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        e.getBody().setDetail("The request has invalid fields.");
        e.getBody().setProperty("errors", e.getFieldErrors().stream()
                .map(error -> new FieldProblem(error.getField(), error.getDefaultMessage()))
                .sorted(Comparator.comparing(FieldProblem::field))
                .toList());

        return super.handleMethodArgumentNotValid(e, headers, status, request);
    }

    private record FieldProblem(String field, String message) {
    }

}
