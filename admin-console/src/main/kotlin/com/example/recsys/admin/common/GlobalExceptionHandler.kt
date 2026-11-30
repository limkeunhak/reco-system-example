package com.example.recsys.admin.common

import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.resource.NoResourceFoundException

@RestControllerAdvice
class GlobalExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun api(e: ApiException) = build(e.status, e.code, e.message ?: "")

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun body(e: MethodArgumentNotValidException) = build(
        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "요청 본문이 올바르지 않습니다",
        e.bindingResult.fieldErrors.map { "${it.field}: ${it.defaultMessage}" } +
            e.bindingResult.globalErrors.map { "${it.objectName}: ${it.defaultMessage}" },
    )

    @ExceptionHandler(HandlerMethodValidationException::class)
    fun params(e: HandlerMethodValidationException) = build(
        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "요청 파라미터가 올바르지 않습니다",
        e.parameterValidationResults.flatMap { r -> r.resolvableErrors.map { "${r.methodParameter.parameterName}: ${it.defaultMessage}" } },
    )

    @ExceptionHandler(ConstraintViolationException::class)
    fun constraint(e: ConstraintViolationException) = build(
        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "요청이 올바르지 않습니다",
        e.constraintViolations.map { "${it.propertyPath}: ${it.message}" },
    )

    @ExceptionHandler(
        MissingServletRequestParameterException::class, MethodArgumentTypeMismatchException::class,
        HttpMessageNotReadableException::class, MissingRequestHeaderException::class,
    )
    fun badRequest(e: Exception) = build(
        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT",
        when (e) {
            is MissingRequestHeaderException -> "필수 헤더 누락: ${e.headerName} (변경 작업은 X-Admin-User 헤더로 작업자를 밝혀야 합니다)"
            is MissingServletRequestParameterException -> "필수 파라미터 누락: ${e.parameterName}"
            is MethodArgumentTypeMismatchException -> "파라미터 형식 오류: ${e.name}"
            else -> "요청 본문을 읽을 수 없습니다 (JSON 형식, 필수 필드 확인)"
        },
    )

    /** JPA @Version 이 잡은 동시 수정 (두 요청이 거의 동시에 커밋) */
    @ExceptionHandler(ObjectOptimisticLockingFailureException::class)
    fun optimistic(e: ObjectOptimisticLockingFailureException) =
        build(HttpStatus.CONFLICT, "VERSION_CONFLICT", "동시에 수정되었습니다. 새로 조회 후 다시 시도하세요")

    @ExceptionHandler(DataIntegrityViolationException::class)
    fun integrity(e: DataIntegrityViolationException) =
        build(HttpStatus.CONFLICT, "DATA_CONFLICT", "데이터 제약 조건 위반 (중복 이름 등)")

    @ExceptionHandler(NoResourceFoundException::class)
    fun notFound(e: NoResourceFoundException) = build(HttpStatus.NOT_FOUND, "NOT_FOUND", "경로를 찾을 수 없습니다: /${e.resourcePath}")

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ApiError> {
        log.error("처리되지 않은 예외", e)
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "일시적인 오류입니다")
    }

    private fun build(status: HttpStatus, code: String, message: String, details: List<String> = emptyList()) =
        ResponseEntity.status(status).body(ApiError(code, message, details = details.ifEmpty { null }))
}
