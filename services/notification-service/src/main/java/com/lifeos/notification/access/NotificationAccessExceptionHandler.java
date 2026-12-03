package com.lifeos.notification.access;

import com.lifeos.notification.stream.NotificationStreamCapacityExceededException;
import com.lifeos.notification.stream.NotificationStreamResyncRequiredException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Generic public failures that never include bearer, identity, or provider exception details. */
@RestControllerAdvice
public class NotificationAccessExceptionHandler {

    @ExceptionHandler(NotificationAuthenticationFailure.class)
    public ResponseEntity<ProblemDetail> handleAuthenticationFailure() {
        return problem(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "A valid bearer credential is required");
    }

    @ExceptionHandler(NotificationAuthenticationDependencyUnavailable.class)
    public ResponseEntity<ProblemDetail> handleDependencyUnavailable() {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "AUTHENTICATION_UNAVAILABLE", "Authentication is unavailable");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleInvalidRequest() {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_NOTIFICATION_REQUEST", "Notification request is not valid");
    }

    @ExceptionHandler(NotificationStreamCapacityExceededException.class)
    public ResponseEntity<ProblemDetail> handleStreamCapacity() {
        return problem(HttpStatus.TOO_MANY_REQUESTS, "STREAM_CAPACITY_EXCEEDED", "Retry shortly");
    }

    @ExceptionHandler(NotificationStreamResyncRequiredException.class)
    public ResponseEntity<ProblemDetail> handleStreamResync() {
        return problem(HttpStatus.CONFLICT, "STREAM_RESYNC_REQUIRED", "Resynchronize through notification history");
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return ResponseEntity.status(status).body(body);
    }
}
