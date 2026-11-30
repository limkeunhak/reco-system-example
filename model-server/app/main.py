"""model-server: 실시간 재랭킹 API (FastAPI).

    POST /v1/rerank       배치 후보 + 최근 행동 → 재정렬된 후보
    GET  /v1/model        로드된 모델 버전 정보
    GET  /health          모델이 없으면 503 (로드밸런서가 트래픽을 보내지 않게)
    POST /admin/reload    CURRENT 즉시 다시 읽기
    POST /admin/chaos     지연/실패 주입 (recommend-api 의 타임아웃·서킷 실습용)
    GET  /metrics         Prometheus

실행 (저장소 루트에서):  uv run --directory model-server uvicorn app.main:app --port 8090
"""

from __future__ import annotations

import logging
import random
import time
from contextlib import asynccontextmanager

from fastapi import APIRouter, FastAPI, HTTPException, Request, Response
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
from pydantic import BaseModel, Field

from app.metrics import LATENCY, REQUESTS
from app.model_store import VERSION_PATTERN, ModelStore
from app.rerank import Weights, rerank
from app.settings import Settings, load_settings

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s [%(name)s] %(message)s")
log = logging.getLogger("model_server")


class ServerState:
    """앱 하나가 쓰는 상태 묶음 (모델 저장소, 가중치, 장애 주입). 전역 변수 대신 app.state 에 둔다 → 테스트마다 새로 만들 수 있다."""

    def __init__(self, settings: Settings):
        self.settings = settings
        self.store = ModelStore(settings.models_dir, settings.max_loaded_versions)
        self.weights = Weights(settings.weight_batch, settings.weight_session, settings.weight_user)
        self.chaos = {"latency_ms": 0, "failure_rate": 0.0}


def create_app(settings: Settings | None = None) -> FastAPI:
    """앱 팩토리. uvicorn 은 아래의 모듈 수준 app 을 쓰고, 테스트는 설정을 바꿔 새 앱을 만든다."""
    state = ServerState(settings or load_settings())

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        state.store.start_watcher(state.settings.reload_interval_sec)
        log.info("model-server 시작: models_dir=%s current=%s", state.settings.models_dir, state.store.current_version())
        yield
        state.store.stop_watcher()

    application = FastAPI(title="recsys model-server", version="0.1.0", lifespan=lifespan)
    application.state.server = state
    application.include_router(router)
    return application


def _state(request: Request) -> ServerState:
    return request.app.state.server


router = APIRouter()


# ── 요청/응답 스키마 (pydantic 이 검증: 잘못된 입력은 422) ──

class Candidate(BaseModel):
    itemId: int
    score: float


class RerankRequest(BaseModel):
    userId: int = Field(gt=0)
    # 파일 경로가 되는 값이라 형식을 제한한다 (경로 순회 방지, model_store.VERSION_PATTERN). 어기면 422
    modelVersion: str | None = Field(default=None, pattern=VERSION_PATTERN.pattern)
    recentItems: list[int] = Field(default_factory=list, max_length=100)
    candidates: list[Candidate] = Field(max_length=500)


class RerankItem(BaseModel):
    itemId: int
    score: float
    batchScore: float
    sessionScore: float | None = None
    userScore: float | None = None


class RerankResponse(BaseModel):
    modelVersion: str | None
    versionMismatch: bool
    items: list[RerankItem]
    tookMs: float


class ChaosRequest(BaseModel):
    latencyMs: int = Field(default=0, ge=0, le=5000)
    failureRate: float = Field(default=0.0, ge=0.0, le=1.0)


@router.post("/v1/rerank", response_model=RerankResponse)
def rerank_endpoint(req: RerankRequest, request: Request) -> RerankResponse:
    """`async def` 가 아니라 `def` 인 이유 (4단계 리뷰 #7):
    여기서 하는 일(새 버전 모델 파일 읽기 + JSON 파싱 + 잠금, 순수 Python 점수 계산)은 전부 블로킹이다.
    async 핸들러에서 하면 이벤트 루프 하나가 멈춰, 새 버전 첫 로드 동안 다른 요청이 모두 기다리다 recommend-api 의 100ms 타임아웃에 걸린다.
    `def` 로 두면 FastAPI 가 스레드풀에서 실행해 요청끼리 막지 않는다."""
    st = _state(request)
    store, weights, chaos = st.store, st.weights, st.chaos
    t0 = time.perf_counter()
    if chaos["latency_ms"]:
        time.sleep(chaos["latency_ms"] / 1000)
    if chaos["failure_rate"] and random.random() < chaos["failure_rate"]:
        REQUESTS.labels("chaos_error").inc()
        raise HTTPException(status_code=500, detail="chaos: 주입된 장애")

    model, matched = store.get(req.modelVersion)
    scored = rerank(model, req.userId, [(c.itemId, c.score) for c in req.candidates], req.recentItems, weights)
    took = (time.perf_counter() - t0) * 1000
    LATENCY.observe(took / 1000)
    REQUESTS.labels("ok" if model else "no_model").inc()
    return RerankResponse(
        modelVersion=model.version if model else None,
        versionMismatch=not matched,
        items=[RerankItem(itemId=s.item_id, score=s.score, batchScore=s.batch, sessionScore=s.session, userScore=s.user) for s in scored],
        tookMs=round(took, 3),
    )


@router.get("/v1/model")
def model_info(request: Request) -> dict:
    st = _state(request)
    store, settings, weights = st.store, st.settings, st.weights
    model, _ = store.get(None)
    return {
        "currentVersion": store.current_version(),
        "loadedVersions": store.loaded_versions(),
        "modelsDir": str(settings.models_dir),
        "model": None if model is None else {
            "version": model.version, "factors": model.factors, "trainedAt": model.trained_at,
            "items": len(model.item_vectors), "users": len(model.user_vectors), "loadedAt": model.loaded_at,
        },
        "weights": weights.__dict__,
    }


@router.get("/health")
def health(request: Request, response: Response) -> dict:
    store = _state(request).store
    ok = store.current_version() is not None
    if not ok:
        response.status_code = 503
    return {"status": "UP" if ok else "NO_MODEL", "currentVersion": store.current_version()}


@router.post("/admin/reload")
def admin_reload(request: Request) -> dict:
    store = _state(request).store
    changed = store.reload_current()
    return {"changed": changed, "currentVersion": store.current_version()}


@router.post("/admin/chaos")
def admin_chaos(req: ChaosRequest, request: Request) -> dict:
    chaos = _state(request).chaos
    chaos["latency_ms"] = req.latencyMs
    chaos["failure_rate"] = req.failureRate
    return dict(chaos)


@router.get("/metrics")
def metrics() -> Response:
    return Response(generate_latest(), media_type=CONTENT_TYPE_LATEST)


# uvicorn app.main:app 이 쓰는 앱 (환경 변수 설정으로 생성)
app = create_app()
