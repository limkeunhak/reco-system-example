import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.settings import load_settings


def make_app(models_dir, monkeypatch):
    monkeypatch.setenv("MODELS_DIR", str(models_dir))
    monkeypatch.setenv("RELOAD_INTERVAL_SEC", "60")
    return create_app(load_settings())  # 테스트마다 새 앱 (상태 공유 없음)


@pytest.fixture
def client(models_dir, monkeypatch):
    with TestClient(make_app(models_dir, monkeypatch)) as c:
        yield c


def test_rerank_contract(client):
    res = client.post("/v1/rerank", json={
        "userId": 7, "modelVersion": "v1", "recentItems": [1],
        "candidates": [{"itemId": 3, "score": 0.9}, {"itemId": 1, "score": 0.1}],
    })
    assert res.status_code == 200
    body = res.json()
    assert body["modelVersion"] == "v1" and body["versionMismatch"] is False
    assert {i["itemId"] for i in body["items"]} == {1, 3}
    assert all("batchScore" in i for i in body["items"])


def test_version_mismatch_is_reported(client):
    body = client.post("/v1/rerank", json={"userId": 1, "modelVersion": "v-old", "candidates": [{"itemId": 1, "score": 1}]}).json()
    assert body["modelVersion"] == "v1" and body["versionMismatch"] is True


def test_validation_health_model_metrics(client):
    assert client.post("/v1/rerank", json={"userId": 0, "candidates": []}).status_code == 422
    assert client.get("/health").json() == {"status": "UP", "currentVersion": "v1"}
    assert client.get("/v1/model").json()["model"]["items"] == 4
    assert "model_server_rerank_requests_total" in client.get("/metrics").text


def test_chaos_failure(client):
    client.post("/admin/chaos", json={"failureRate": 1.0})
    assert client.post("/v1/rerank", json={"userId": 1, "candidates": [{"itemId": 1, "score": 1}]}).status_code == 500
    client.post("/admin/chaos", json={"failureRate": 0.0})


def test_health_is_503_without_model(tmp_path, monkeypatch):
    with TestClient(make_app(tmp_path, monkeypatch)) as c:
        res = c.get("/health")
        assert res.status_code == 503 and res.json()["status"] == "NO_MODEL"
        # 모델이 없어도 재랭킹은 배치 점수만으로 응답한다
        body = c.post("/v1/rerank", json={"userId": 1, "candidates": [{"itemId": 1, "score": 0.1}, {"itemId": 2, "score": 0.9}]}).json()
        assert [i["itemId"] for i in body["items"]] == [2, 1]


def test_path_traversal_version_is_rejected(client):
    """4단계 리뷰 #1: modelVersion 이 파일 경로가 되므로 경로 문자를 막는다"""
    for bad in ["../../etc", "/tmp/x", "v1/../../x", "..", "v1\\..\\x", "a" * 65]:
        res = client.post("/v1/rerank", json={"userId": 1, "modelVersion": bad, "candidates": [{"itemId": 1, "score": 1}]})
        assert res.status_code == 422, bad


def test_blocking_work_does_not_block_other_requests(models_dir, monkeypatch):
    """4단계 리뷰 #7: 한 요청의 느린 모델 로드가 다른 요청을 막지 않는다 (def 핸들러 = 스레드풀)"""
    import time
    from concurrent.futures import ThreadPoolExecutor

    app = make_app(models_dir, monkeypatch)
    store = app.state.server.store
    original = store.get

    def slow_get(version):
        time.sleep(0.4)  # 새 버전 첫 로드처럼 느린 블로킹 작업
        return original(version)

    with TestClient(app) as c:
        monkeypatch.setattr(store, "get", slow_get)
        body = {"userId": 1, "candidates": [{"itemId": 1, "score": 1}]}
        t0 = time.perf_counter()
        with ThreadPoolExecutor(3) as ex:
            codes = list(ex.map(lambda _: c.post("/v1/rerank", json=body).status_code, range(3)))
        elapsed = time.perf_counter() - t0
    assert codes == [200, 200, 200]
    assert elapsed < 1.0, f"요청이 줄 서서 처리됨 ({elapsed:.2f}s, 병렬이면 약 0.4s)"
