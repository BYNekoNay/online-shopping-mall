package com.pzhu.mall.common.exception;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.result.Result;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(com.pzhu.mall.common.exception.BusinessException.class)
    public Result<Void> handleBusinessException(com.pzhu.mall.common.exception.BusinessException e) {
        log.warn("Business exception: code={}, message={}", e.getCode(), e.getMessage());
        return Result.error(e.getCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleValidationException(MethodArgumentNotValidException e) {
        // m2 修复：收集所有验证错误，而非仅返回第一条
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("Validation failed: {}", msg);
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), msg);
    }

    // M4 修复：补齐常见 Spring 异常处理器，避免落入 RuntimeException 通用处理

    @ExceptionHandler(BindException.class)
    public Result<Void> handleBindException(BindException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("Bind validation failed: {}", msg);
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), msg);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleHttpMessageNotReadable(HttpMessageNotReadableException e) {
        log.warn("Malformed JSON request: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "请求体格式错误");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<Void> handleMissingParameter(MissingServletRequestParameterException e) {
        log.warn("Missing required parameter: {}", e.getParameterName());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "缺少必填参数: " + e.getParameterName());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("Method not supported: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "不支持的请求方法");
    }

    @ExceptionHandler(RuntimeException.class)
    public Result<Void> handleRuntimeException(RuntimeException e) {
        log.error("Unexpected error: {}", e.getMessage(), e);
        return Result.error(ErrorCode.SYSTEM_BUSY.getCode(), ErrorCode.SYSTEM_BUSY.getMessage());
    }

    // 审计修复（P2）：以下均为客户端参数类错误，未处理会落入兜底返回 10000 系统异常

    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public Result<Void> handleTypeMismatch(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        log.warn("Parameter type mismatch: name={}, value={}", e.getName(), e.getValue());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "参数类型错误: " + e.getName());
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public Result<Void> handleMaxUploadSizeExceeded(org.springframework.web.multipart.MaxUploadSizeExceededException e) {
        log.warn("Upload file too large: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "上传文件过大，超出大小限制");
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public Result<Void> handleMediaTypeNotSupported(org.springframework.web.HttpMediaTypeNotSupportedException e) {
        log.warn("Media type not supported: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "不支持的请求内容类型");
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleException(Exception e) {
        log.error("Unhandled error: {}", e.getMessage(), e);
        return Result.error(ErrorCode.SYSTEM_BUSY.getCode(), ErrorCode.SYSTEM_BUSY.getMessage());
    }

    // 第8批 P1：补齐常见客户端/数据异常，避免误报 SYSTEM_BUSY 与污染 ERROR 日志
    @ExceptionHandler(javax.validation.ConstraintViolationException.class)
    public Result<Void> handleConstraintViolation(javax.validation.ConstraintViolationException e) {
        String msg = e.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .collect(Collectors.joining("; "));
        log.warn("Constraint violation: {}", msg);
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), msg);
    }

    @ExceptionHandler(org.springframework.web.bind.ServletRequestBindingException.class)
    public Result<Void> handleServletRequestBinding(org.springframework.web.bind.ServletRequestBindingException e) {
        log.warn("Request binding failed: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "请求参数缺失或格式错误");
    }

    @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
    public Result<Void> handleMultipart(org.springframework.web.multipart.MultipartException e) {
        log.warn("Multipart request invalid: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "上传请求格式错误");
    }

    @ExceptionHandler({org.springframework.dao.DuplicateKeyException.class,
            org.springframework.dao.DataIntegrityViolationException.class})
    public Result<Void> handleDataIntegrity(Exception e) {
        log.warn("Data integrity violation: {}", e.getMessage());
        return Result.error(ErrorCode.PARAM_ERROR.getCode(), "数据冲突或参数不合法，请检查后重试");
    }
}
