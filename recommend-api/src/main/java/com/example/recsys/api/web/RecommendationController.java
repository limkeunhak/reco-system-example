package com.example.recsys.api.web;

import com.example.recsys.api.config.RecsysProperties;
import com.example.recsys.api.config.ServingConfigHolder;
import com.example.recsys.api.service.RecommendationService;
import com.example.recsys.api.service.SimilarItemService;
import com.example.recsys.api.web.dto.RecommendationResponse;
import com.example.recsys.api.web.dto.SimilarItemsResponse;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 추천 조회 API.
 * 파라미터 제약(@Min/@Max)은 Spring 6.1+ 의 메서드 검증으로 처리되고, 위반 시 GlobalExceptionHandler 가 400 으로 바꾼다.
 */
@RestController
@RequestMapping("/v1")
public class RecommendationController {

    private final RecommendationService recommendations;
    private final SimilarItemService similarItems;
    private final RecsysProperties props;
    private final ServingConfigHolder config;

    public RecommendationController(RecommendationService recommendations, SimilarItemService similarItems, RecsysProperties props,
                                    ServingConfigHolder config) {
        this.recommendations = recommendations;
        this.similarItems = similarItems;
        this.props = props;
        this.config = config;
    }

    @GetMapping("/recommendations")
    public RecommendationResponse recommend(@RequestParam @Positive long userId,
                                            @RequestParam(defaultValue = "shop_main") String slot,
                                            @RequestParam(required = false) @Min(1) Integer size) {
        checkSize(size);
        // 슬롯 존재 확인은 서비스가 "한 설정 스냅샷" 안에서 한다 (여기서 따로 읽으면 그 사이 설정이 바뀔 수 있다)
        return recommendations.recommend(userId, slot, size);
    }

    @GetMapping("/items/{itemId}/similar")
    public SimilarItemsResponse similar(@PathVariable @Positive long itemId,
                                        @RequestParam(defaultValue = "10") @Min(1) int size) {
        checkSize(size);
        return similarItems.similar(itemId, size);
    }

    /**
     * 최대 개수는 설정 recsys.max-size 하나로 관리한다. (예전엔 @Max(50) 하드코딩 + 설정값이 따로 있어 둘이 어긋날 수 있었다.
     * 애노테이션 값은 컴파일 상수라 설정을 넣을 수 없으므로 코드로 검사한다.)
     */
    private void checkSize(Integer size) {
        if (size != null && size > props.maxSize()) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT",
                    "size 는 " + props.maxSize() + " 이하여야 합니다 (recsys.max-size)");
        }
    }
}
