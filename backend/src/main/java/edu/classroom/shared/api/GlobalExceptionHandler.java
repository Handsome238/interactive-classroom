package edu.classroom.shared.api;
import java.time.Instant;
import edu.classroom.realtime.application.RateLimitedException;
import org.slf4j.LoggerFactory;
import org.springframework.dao.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.resource.NoResourceFoundException;
@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(RateLimitedException.class)
    ResponseEntity<ApiError> rateLimited(RateLimitedException e) {
        return ResponseEntity.status(429).header("Retry-After",Long.toString(e.retryAfterSeconds()))
            .body(ApiError.of(ErrorCode.RATE_LIMITED));
    }
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiError> business(BusinessException e) { return error(e.code()); }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> validation(MethodArgumentNotValidException e) {
        var details=e.getBindingResult().getFieldErrors().stream().limit(20).map(f->new ApiError.FieldError(f.getField(),f.getDefaultMessage())).toList();
        return ResponseEntity.badRequest().body(new ApiError("VALIDATION_FAILED","请求字段不符合要求",RequestIds.current(),Instant.now(),details,false));
    }
    @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class,
        ServletRequestBindingException.class, MethodArgumentTypeMismatchException.class,
        HandlerMethodValidationException.class, jakarta.validation.ConstraintViolationException.class})
    ResponseEntity<ApiError> badRequest(Exception e) { return error(ErrorCode.VALIDATION_FAILED); }
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> notFound(Exception e) { return error(ErrorCode.NOT_FOUND); }
    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class, RecoverableDataAccessException.class})
    ResponseEntity<ApiError> transientFailure(Exception e) { return error(ErrorCode.DEPENDENCY_UNAVAILABLE); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception e) {
        // 日志不打印请求体、SQL参数、密码、Cookie 或媒体协商内容。
        LoggerFactory.getLogger(getClass()).error("Unhandled failure requestId={} type={}",RequestIds.current(),e.getClass().getName());
        return error(ErrorCode.INTERNAL_ERROR);
    }
    private ResponseEntity<ApiError> error(ErrorCode code) { return ResponseEntity.status(code.status()).body(ApiError.of(code)); }
}
