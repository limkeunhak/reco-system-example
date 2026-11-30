#!/usr/bin/env bash
# 2단계 완료 기준 시나리오를 curl 로 확인한다.
#   ① 운영 콘솔 캠페인(pin/block)이 재시작 없이 추천에 반영되는가
#   ② model-server 가 죽어도(또는 느려도) 추천이 배치 결과로 나가는가
# 전제: pipeline all 실행 후 admin-console(8081), recommend-api(8080) 기동. model-server(8090)는 켜져 있으면 ② 앞부분도 확인.
#   사용법: ./scripts/demo-phase2.sh
set -u
B=${B:-http://localhost:8080}; A=${A:-http://localhost:8081}; M=${M:-http://localhost:8090}
U=1   # treatment 그룹 유저 (실험 rec-algo-v1 기준)

show() { python3 -c '
import sys, json
d = json.load(sys.stdin); r = d.get("rerank") or {}
print("  version=%s group=%s rerank=%s(%s) campaigns=%s" % (d.get("modelVersion"), d["experiment"]["group"],
      r.get("applied"), r.get("reason") or "-", d.get("matchedCampaigns")))
for i in d["items"]:
    print("   - %4d %-22s %-15s [%s]" % (i["itemId"], i["name"], i["category"], i["source"]))
'; }

echo "== 0. 기준선"
curl -s "$B/v1/recommendations?userId=$U&size=6" | show

echo "== ① 캠페인 생성: 1위 고정 = 5, 3위 고정 = 218, 제외 = 98"
CID=$(curl -s -X POST "$A/api/campaigns" -H 'Content-Type: application/json' -H 'X-Admin-User: demo' -d '{
  "name":"데모 기획전","slotId":"shop_main","startAt":"2026-01-01T00:00:00","endAt":"2099-01-01T00:00:00","priority":10,
  "items":[{"itemId":5,"action":"PIN","pinPosition":1},{"itemId":218,"action":"PIN","pinPosition":3},{"itemId":98,"action":"BLOCK"}]}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["campaignId"])')
echo "  campaignId=$CID → recommend-api 폴링(5초) 대기"; sleep 6
curl -s "$B/v1/recommendations?userId=$U&size=6" | show

echo "== ② model-server 장애"
if curl -s -m 1 "$M/health" > /dev/null; then
  echo "  (model-server 살아 있음) 정상 재랭킹:"; curl -s "$B/v1/recommendations?userId=$U&size=6" | show
  echo "  지연 300ms 주입 (recommend-api 타임아웃 100ms)"
  curl -s -X POST "$M/admin/chaos" -H 'Content-Type: application/json' -d '{"latencyMs":300}' > /dev/null
else
  echo "  model-server 가 꺼져 있음 (연결 거부)"
fi
for i in $(seq 1 8); do
  curl -s -o /dev/null -w "  요청 $i: %{http_code} %{time_total}s  " "$B/v1/recommendations?userId=$U&size=6"
  curl -s "$B/v1/recommendations?userId=$U&size=6" | python3 -c 'import sys,json; d=json.load(sys.stdin); print("rerank=%s items=%d" % (d["rerank"]["reason"], len(d["items"])))'
done
curl -s "$B/admin/stats" | python3 -c 'import sys,json; print("  dependencies:", json.load(sys.stdin)["dependencies"]["modelServer"])'
curl -s -m 1 -X POST "$M/admin/chaos" -H 'Content-Type: application/json' -d '{"latencyMs":0}' > /dev/null 2>&1

echo "== 정리: 캠페인 삭제"
V=$(curl -s "$A/api/campaigns/$CID" | python3 -c 'import sys,json; print(json.load(sys.stdin)["version"])')
curl -s -o /dev/null -w "  DELETE → %{http_code}\n" -X DELETE "$A/api/campaigns/$CID?version=$V" -H 'X-Admin-User: demo'
