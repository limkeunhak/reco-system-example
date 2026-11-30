"""Prometheus 메트릭. 프로세스 전역 레지스트리에 한 번만 등록돼야 하므로 앱 생성(create_app)과 분리해 둔다."""

from prometheus_client import Counter, Histogram

REQUESTS = Counter("model_server_rerank_requests_total", "재랭킹 요청 수", ["outcome"])
LATENCY = Histogram("model_server_rerank_latency_seconds", "재랭킹 처리 시간",
                    buckets=(0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0))
