#!/usr/bin/env bash
# recommend-api 를 띄운 상태에서 주요 시나리오를 curl 로 한 번에 확인한다.
#   사용법: ./scripts/demo-curl.sh [http://localhost:8080]
set -u
B=${1:-http://localhost:8080}
pp() { python3 -m json.tool --no-ensure-ascii 2>/dev/null || cat; }
summary() { python3 -c '
import sys, json
d = json.load(sys.stdin)
e = d.get("experiment") or {}
print("  version=%s group=%s algo=%s fallback=%s reason=%s" % (d.get("modelVersion"), e.get("group"), e.get("algorithm"), d.get("fallback"), d.get("fallbackReason")))
for i in d.get("items", []):
    print("   - %4d %-22s %-15s %6d  score=%.4f  [%s]" % (i["itemId"], i["name"], i["category"], i["price"], i["score"], i["source"]))
'; }

echo "== 1. 개인화 추천 (userId=1)";            curl -s "$B/v1/recommendations?userId=1&slot=shop_main&size=10" | summary
echo "== 2. control 그룹 유저 (userId=2)";       curl -s "$B/v1/recommendations?userId=2&size=5" | summary
echo "== 3. 신규 유저 cold-start (userId=999991)"; curl -s "$B/v1/recommendations?userId=999991&size=5" | summary
echo "== 4. 소모품 상점 지면 (userId=4)";         curl -s "$B/v1/recommendations?userId=4&slot=consumable_shop&size=5" | summary
echo "== 5. 연관 상품 (itemId=98)";               curl -s "$B/v1/items/98/similar?size=5" | summary
echo "== 6. 이벤트 수집 (구매)"
curl -s -X POST "$B/v1/events" -H 'Content-Type: application/json' \
     -d '{"userId":1,"itemId":98,"eventType":"purchase","slot":"shop_main","experimentGroup":"treatment"}'; echo
echo "== 7. 구매 후 다시 추천 (98 이 빠져야 함)"; curl -s "$B/v1/recommendations?userId=1&size=5" | summary
echo "== 8. 에러 응답";                           curl -s "$B/v1/recommendations?userId=0" | pp
echo "== 9. 운영: 모델 버전";                      curl -s "$B/admin/model" | pp
echo "== 10. 운영: 통계";                          curl -s "$B/admin/stats" | pp
echo "== 11. health";                             curl -s "$B/actuator/health" | python3 -c 'import sys,json;d=json.load(sys.stdin);print(" ", d["status"], {k:v["status"] for k,v in d["components"].items()})'
echo "== 12. prometheus (recsys_*)";              curl -s "$B/actuator/prometheus" | grep -E '^recsys_recommendations_total' | head -5
