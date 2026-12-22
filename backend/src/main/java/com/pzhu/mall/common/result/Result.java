package com.pzhu.mall.common.result;

/**
 * Unified API response wrapper.
 */
public class Result<T> {

    private int code;
    private String message;
    private T data;

    public Result() {}
    public Result(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    public static <T> Result<T> success(T data) {
        return new Result<>(0, "success", data);
    }

    /** 成功但携带业务提示（如拆单部分失败），data 仍保持原响应结构不变。 */
    public static <T> Result<T> success(T data, String message) {
        return new Result<>(0, message, data);
    }

    public static <T> Result<T> success() {
        return new Result<>(0, "success", null);
    }

    public static <T> Result<T> error(int code, String message) {
        return new Result<>(code, message, null);
    }

    public int getCode() { return code; }
    public void setCode(int code) { this.code = code; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public T getData() { return data; }
    public void setData(T data) { this.data = data; }
}
