package in.apnidukan.common.error;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApi(ApiException e) {
        var reply = ResponseEntity.status(e.getStatus());
        if (e.getRetryAfterSeconds() != null) {
            reply.header("Retry-After", Long.toString(e.getRetryAfterSeconds()));
        }
        return reply.body(new ErrorResponse(e.getCode(), e.getMessage(), e.getDetails()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        Map<String, Object> fields = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors()
                .forEach(f -> fields.put(f.getField(), f.getDefaultMessage()));
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("VALIDATION_FAILED", "Some fields are not valid", fields));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException e) {
        return ResponseEntity.badRequest()
                .body(ErrorResponse.of("BAD_REQUEST", "Missing '" + e.getParameterName() + "'"));
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ErrorResponse> handleMissingPart(MissingServletRequestPartException e) {
        return ResponseEntity.badRequest()
                .body(ErrorResponse.of("BAD_REQUEST", "Missing '" + e.getRequestPartName() + "'"));
    }

    /** A value of the wrong kind, e.g. purpose=INVOICE or a broken id. Says which values are allowed. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        Map<String, Object> details = new LinkedHashMap<>();
        Class<?> type = e.getRequiredType();
        if (type != null && type.isEnum()) {
            details.put("allowed", Arrays.stream(type.getEnumConstants()).map(Object::toString).toList());
        }
        return ResponseEntity.badRequest().body(new ErrorResponse("BAD_REQUEST",
                "'" + e.getValue() + "' is not a valid value for '" + e.getName() + "'", details));
    }

    /** The request body isn't valid JSON (or has a value of the wrong type). */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof in.apnidukan.common.web.RequestSizeLimitFilter.RequestTooLargeException) {
                return ResponseEntity.status(413)
                        .body(ErrorResponse.of("REQUEST_TOO_LARGE", "This request is too large"));
            }
            if (t instanceof tools.jackson.databind.exc.UnrecognizedPropertyException unknown) {
                String field = String.valueOf(unknown.getPropertyName());
                field = field.length() > 50 ? field.substring(0, 50) + "..." : field;
                return ResponseEntity.badRequest().body(new ErrorResponse("UNKNOWN_FIELD",
                        "'" + field + "' is not a field of this request", Map.of("field", field)));
            }
        }
        return ResponseEntity.badRequest()
                .body(ErrorResponse.of("BAD_REQUEST", "The request body is not valid JSON"));
    }

    /** Validation on path or query values (e.g. @Positive on a @RequestParam). */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraint(ConstraintViolationException e) {
        Map<String, Object> fields = new LinkedHashMap<>();
        e.getConstraintViolations().forEach(v -> fields.put(v.getPropertyPath().toString(), v.getMessage()));
        return ResponseEntity.badRequest()
                .body(new ErrorResponse("VALIDATION_FAILED", "Some values are not valid", fields));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                .body(ErrorResponse.of("FILE_TOO_LARGE", "Files can be at most 10 MB"));
    }

    /**
     * Two requests waited on each other in the database (a deadlock) or a lock couldn't be had: the database undid
     * one of them. Nothing was saved for this one; trying again works.
     */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleLockFailure(PessimisticLockingFailureException e) {
        log.warn("Database lock conflict, answered 409 TRY_AGAIN: {}", e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ErrorResponse.of("TRY_AGAIN", "Someone else changed the same thing at the same moment. Try again."));
    }

    /**
     * Redis or the database didn't answer in time (down, or a network blip). Nothing was done; the app waits a few
     * seconds and tries again. Sign-in codes and start codes need Redis, so they stop while it is down; everything
     * else keeps working (see SessionRevocations).
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class,
            CannotCreateTransactionException.class, RedisSystemException.class})
    public ResponseEntity<ErrorResponse> handleUnavailable(Exception e) {
        // CannotCreateTransactionException: no database connection to be had at the start of a transaction. RedisSystemException: Redis isn't
        // there and the command was refused at once (RedisSettings), or it answered that it can't (loading after a restart, full)
        log.error("A data store didn't answer, answered 503 SERVICE_BUSY: {} ({})", e.getClass().getSimpleName(),
                e.getCause() == null ? "no cause" : e.getCause().getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "5")
                .body(ErrorResponse.of("SERVICE_BUSY", "We're having a short problem. Try again in a few seconds."));
    }

    /**
     * A write the database refused that no caller turned into an answer of its own: as any unexpected error (500),
     * but the log line has only the SQL state and the database's first line, never the refused row's values (a
     * walk-in's phone number in "Failing row contains (...)").
     */
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleRefusedWrite(org.springframework.dao.DataIntegrityViolationException e) {
        log.error("A write was refused by the database: {}", DatabaseErrors.withoutRowData(e));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of("INTERNAL_ERROR", "Something went wrong. Please try again."));
    }

    /**
     * Spring's own web errors (unknown URL, wrong HTTP method, wrong content type, ...) carry their proper status.
     * Keep it (404, 405, 415...) instead of turning them into 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e) {
        if (e instanceof org.springframework.web.ErrorResponse web) {
            HttpStatus status = HttpStatus.resolve(web.getStatusCode().value());
            String code = status != null ? status.name() : "HTTP_" + web.getStatusCode().value();
            String message = web.getBody().getDetail() != null ? web.getBody().getDetail() : code;
            return ResponseEntity.status(web.getStatusCode()).body(ErrorResponse.of(code, message));
        }
        log.error("Unexpected error", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of("INTERNAL_ERROR", "Something went wrong. Please try again."));
    }
}
