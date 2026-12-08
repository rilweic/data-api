package com.dataapi.common.model;

import com.dataapi.common.error.ErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Unified JSON response envelope across Control Plane and Data Plane.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiResponse<T> {

    private String code;
    private String message;
    private String requestId;
    private T data;
    private PageMeta page;

    public static <T> ApiResponse<T> ok(String requestId, T data) {
        return ApiResponse.<T>builder()
                .code(ErrorCode.SUCCESS.getCode())
                .message(ErrorCode.SUCCESS.getDefaultMessage())
                .requestId(requestId)
                .data(data)
                .build();
    }

    public static <T> ApiResponse<T> ok(String requestId, T data, PageMeta page) {
        return ApiResponse.<T>builder()
                .code(ErrorCode.SUCCESS.getCode())
                .message(ErrorCode.SUCCESS.getDefaultMessage())
                .requestId(requestId)
                .data(data)
                .page(page)
                .build();
    }

    public static <T> ApiResponse<T> fail(String requestId, ErrorCode errorCode, String message) {
        return ApiResponse.<T>builder()
                .code(errorCode.getCode())
                .message(message != null ? message : errorCode.getDefaultMessage())
                .requestId(requestId)
                .build();
    }
}
