package storeagent.identity;

import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

class PublicFailure extends RuntimeException {
  final int status;
  final String code;

  PublicFailure(int status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }

  static PublicFailure invalid(String msg) {
    return new PublicFailure(400, "INVALID_REQUEST", msg);
  }

  static PublicFailure unauthorized() {
    return new PublicFailure(401, "AUTHENTICATION_REQUIRED", "登录已失效或账号不可用");
  }

  static PublicFailure forbidden() {
    return new PublicFailure(403, "PERMISSION_DENIED", "没有执行此操作的权限");
  }

  static PublicFailure unavailable() {
    return new PublicFailure(503, "STORAGE_UNAVAILABLE", "服务暂时不可用");
  }

  Map<String, Object> body() {
    return Map.of(
        "error",
        Map.of("code", code, "message", getMessage(), "retryable", status == 503 || status == 429));
  }
}

@RestControllerAdvice
class PublicErrors {
  @ExceptionHandler(PublicFailure.class)
  ResponseEntity<?> handle(PublicFailure error) {
    var response =
        ResponseEntity.status(error.status)
            .cacheControl(org.springframework.http.CacheControl.noStore());
    if (error.status == 401) response.header("WWW-Authenticate", "Bearer");
    if (error instanceof Throttled t) response.header("Retry-After", Long.toString(t.retry));
    if (error instanceof CapacityExceeded) response.header("Retry-After", "2");
    return response.body(error.body());
  }

  @ExceptionHandler({
    HttpMessageNotReadableException.class,
    MethodArgumentTypeMismatchException.class
  })
  ResponseEntity<?> invalid() {
    return handle(PublicFailure.invalid("请求格式不正确"));
  }

  @ExceptionHandler(DataAccessException.class)
  ResponseEntity<?> storage() {
    return handle(PublicFailure.unavailable());
  }
}
