package com.example.recsys.admin.common

import org.springframework.data.domain.Page

/** 페이지 응답. page 는 0부터. JPA(Page) 와 MyBatis(LIMIT/OFFSET + COUNT) 결과를 같은 모양으로 낸다. */
data class PageResponse<T>(
    val content: List<T>,
    val page: Int,
    val size: Int,
    val totalElements: Long,
) {
    val totalPages: Int get() = if (size == 0) 0 else ((totalElements + size - 1) / size).toInt()

    companion object {
        fun <T : Any, R> of(page: Page<T>, mapper: (T) -> R) =
            PageResponse(page.content.map(mapper), page.number, page.size, page.totalElements)
    }
}

/** 페이지 파라미터 정규화: 음수/과대 요청 방지 */
data class PageRequestParams(val page: Int, val size: Int) {
    val offset: Long get() = page.toLong() * size

    companion object {
        const val MAX_SIZE = 100
        fun of(page: Int?, size: Int?) = PageRequestParams((page ?: 0).coerceAtLeast(0), (size ?: 20).coerceIn(1, MAX_SIZE))
    }
}
