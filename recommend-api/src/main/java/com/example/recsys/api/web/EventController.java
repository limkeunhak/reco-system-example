package com.example.recsys.api.web;

import com.example.recsys.api.service.EventService;
import com.example.recsys.api.web.dto.EventRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
public class EventController {

    /** 배치 한 번에 받을 최대 건수. 너무 크면 요청 하나가 오래 걸리고 실패 시 재전송 비용도 커진다 */
    static final int MAX_BATCH = 500;

    private final EventService events;
    private final Validator validator;

    public EventController(EventService events, Validator validator) {
        this.events = events;
        this.validator = validator;
    }

    /** 202 Accepted: "받았고 나중에 처리된다" 는 의미 (학습 반영은 다음 배치). */
    @PostMapping("/v1/events")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> collect(@Valid @RequestBody EventRequest req) {
        String id = events.collect(req, RequestIdFilter.current());
        return Map.of("eventId", id, "accepted", true);
    }

    public record BatchRequest(List<EventRequest> events) {}

    /**
     * 배치 수집 (3단계 추가). 게임 서버가 노출 이벤트를 수십~수백 건씩 모아 한 번에 보낸다.
     * 단건 API 로 한 건씩 보내면 HTTP 왕복이 병목이 되어, 트래픽이 몰릴 때 보내는 쪽 큐가 넘쳐 이벤트가 버려졌다
     * (sample-shop 시뮬레이터 E2E 에서 실제로 1,983건 유실).
     *
     * <p>건별로 검증·수집한다 (부분 성공): 잘못된 이벤트 한 건(모르는 상품, 미래 시각 등) 때문에 나머지 499건을 버리지 않는다.
     * 거절된 건은 index 와 사유를 돌려주고, 보낸 쪽은 그 건만 재시도 없이 버린다 (다시 보내도 같은 이유로 거절되므로).
     * 배치 전체가 형식 오류(빈 목록, 500건 초과, JSON 오류)면 400.
     */
    @PostMapping("/v1/events/batch")
    public Map<String, Object> collectBatch(@RequestBody BatchRequest batch) {
        if (batch == null || batch.events() == null || batch.events().isEmpty()) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "events 가 비어 있습니다");
        }
        if (batch.events().size() > MAX_BATCH) {
            throw ApiException.badRequest("BATCH_TOO_LARGE", "한 번에 최대 " + MAX_BATCH + "건까지 보낼 수 있습니다");
        }
        String requestId = RequestIdFilter.current();
        List<EventService.Prepared> ok = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();
        for (int i = 0; i < batch.events().size(); i++) {
            EventRequest e = batch.events().get(i);
            var violations = e == null ? null : validator.validate(e);
            if (e == null || !violations.isEmpty()) {
                rejected.add(reject(i, "INVALID_ARGUMENT", e == null ? "null 이벤트" : violations.stream()
                        .map(ConstraintViolation::getPropertyPath).map(Object::toString).sorted().collect(Collectors.joining(","))
                        + " 값이 올바르지 않습니다"));
                continue;
            }
            try {
                ok.add(events.prepare(e, requestId));
            } catch (ApiException ex) {
                rejected.add(reject(i, ex.code(), ex.getMessage()));
            }
        }
        // 통과한 것만 한 번에 기록 (파일 append 1번 + Redis 파이프라인 1번)
        events.commit(ok);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("accepted", ok.size());
        res.put("rejected", rejected);
        return res;
    }

    private static Map<String, Object> reject(int index, String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", index);
        m.put("code", code);
        m.put("message", message);
        return m;
    }
}
