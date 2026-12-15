package dev.iris.server;

import dev.iris.api.*;
import jakarta.servlet.http.*;
import org.springframework.dao.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class ApiErrors {
  @ExceptionHandler(Failure.class)
  ResponseEntity<?> failure(Failure e, HttpServletRequest r) {
    return ResponseEntity.status(e.status())
        .body(
            Json.obj(
                "error",
                Json.obj(
                    "code",
                    e.code(),
                    "message",
                    e.getMessage(),
                    "retryable",
                    e.status() == 429 || e.status() == 503,
                    "trace_id",
                    r.getAttribute("trace_id"))));
  }

  @ExceptionHandler(DuplicateKeyException.class)
  ResponseEntity<?> duplicate(HttpServletRequest r) {
    return ResponseEntity.status(409)
        .body(
            Json.obj(
                "error",
                Json.obj(
                    "code",
                    "RESOURCE_CONFLICT",
                    "message",
                    "资源或唯一标识已存在",
                    "trace_id",
                    r.getAttribute("trace_id"))));
  }

  @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
  ResponseEntity<?> invalid(HttpServletRequest r) {
    return ResponseEntity.badRequest()
        .body(
            Json.obj(
                "error",
                Json.obj(
                    "code",
                    "INVALID_INPUT",
                    "message",
                    "请求 JSON 或参数无效",
                    "trace_id",
                    r.getAttribute("trace_id"))));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<?> unexpected(Exception e, HttpServletRequest r) {
    org.slf4j.LoggerFactory.getLogger(getClass())
        .error("request={} failure={}", r.getAttribute("trace_id"), e.getClass().getSimpleName());
    return ResponseEntity.status(500)
        .body(
            Json.obj(
                "error",
                Json.obj(
                    "code",
                    "INTERNAL_ERROR",
                    "message",
                    "服务内部错误，请通过请求 ID 查看日志",
                    "trace_id",
                    r.getAttribute("trace_id"))));
  }
}
