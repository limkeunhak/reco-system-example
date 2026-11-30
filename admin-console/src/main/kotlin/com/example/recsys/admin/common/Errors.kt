package com.example.recsys.admin.common

import org.springframework.http.HttpStatus
import java.time.Instant

/** 모든 에러 응답 형식. recommend-api 의 ApiError 와 같은 모양. */
data class ApiError(
    val code: String,
    val message: String,
    val timestamp: Instant = Instant.now(),
    val details: List<String>? = null,
)

open class ApiException(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

class NotFoundException(what: String, id: Any) : ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "$what 을(를) 찾을 수 없습니다: $id")

class ConflictException(code: String, message: String) : ApiException(HttpStatus.CONFLICT, code, message)

class BadRequestException(code: String, message: String) : ApiException(HttpStatus.BAD_REQUEST, code, message)

/**
 * 낙관적 락 검사. 클라이언트는 조회할 때 받은 version 을 수정 요청에 그대로 보낸다.
 * 그 사이 다른 운영자가 저장했다면 DB 의 version 이 올라가 있으므로 409 로 거절한다 → "새로고침 후 다시 수정하세요".
 * (JPA @Version 은 같은 순간 동시 커밋만 잡는다. "조회 → 몇 분 뒤 저장" 사이의 충돌은 이렇게 버전을 비교해야 잡힌다.)
 */
fun checkVersion(entityName: String, current: Long, requested: Long) {
    if (current != requested) {
        throw ConflictException(
            "VERSION_CONFLICT",
            "$entityName 이(가) 다른 사용자에 의해 수정되었습니다 (요청 version=$requested, 현재 version=$current). 새로 조회 후 다시 시도하세요",
        )
    }
}
