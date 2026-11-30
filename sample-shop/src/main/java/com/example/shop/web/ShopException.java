package com.example.shop.web;

import org.springframework.http.HttpStatus;

/** 의도된 비즈니스 오류 (재화 부족, 이미 보유 등). ApiExceptionHandler 가 {code, message} 로 바꾼다. */
public class ShopException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ShopException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ShopException badRequest(String code, String message) {
        return new ShopException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static ShopException notFound(String code, String message) {
        return new ShopException(HttpStatus.NOT_FOUND, code, message);
    }

    public static ShopException conflict(String code, String message) {
        return new ShopException(HttpStatus.CONFLICT, code, message);
    }
}
