from app.model_store import ModelStore
from tests.conftest import TOY_ITEMS, write_model


def test_loads_current_and_hot_reloads_on_pointer_change(models_dir):
    store = ModelStore(models_dir)
    assert store.reload_current() is True
    assert store.current_version() == "v1"
    assert store.reload_current() is False  # 바뀐 게 없음

    write_model(models_dir, "v2", TOY_ITEMS)  # pipeline publish 가 새 버전 + CURRENT 갱신
    assert store.reload_current() is True
    assert store.current_version() == "v2"


def test_requested_version_wins_and_missing_version_falls_back(models_dir):
    write_model(models_dir, "v2", TOY_ITEMS, current=False)
    store = ModelStore(models_dir)
    store.reload_current()
    m, matched = store.get("v2")  # recommend-api 가 v2 로 서빙 중이면 v2 벡터를 쓴다 (CURRENT 와 무관)
    assert m.version == "v2" and matched
    m, matched = store.get("v-purged")
    assert m.version == "v1" and not matched


def test_lru_keeps_limited_versions(models_dir):
    for v in ("v2", "v3"):
        write_model(models_dir, v, TOY_ITEMS, current=False)
    store = ModelStore(models_dir, max_loaded=2)
    store.reload_current()
    store.get("v2")
    store.get("v3")
    assert store.loaded_versions() == ["v2", "v3"]


def test_broken_file_keeps_previous_version(models_dir):
    store = ModelStore(models_dir)
    store.reload_current()
    (models_dir / "v9").mkdir()
    (models_dir / "v9" / "bpr_mf.json").write_text("{broken", encoding="utf-8")
    (models_dir / "CURRENT").write_text("v9", encoding="utf-8")
    assert store.reload_current() is False
    assert store.current_version() == "v1"


def test_store_refuses_paths_outside_models_dir(models_dir, tmp_path_factory):
    """4단계 리뷰 #1: API 검증을 우회해 저장소를 직접 불러도 모델 디렉터리 밖은 읽지 않는다"""
    outside = tmp_path_factory.mktemp("outside")
    write_model(outside, "evil", TOY_ITEMS, current=False)
    store = ModelStore(models_dir)
    store.reload_current()
    rel = "../" + outside.name + "/evil"
    m, matched = store.get(rel)
    assert m.version == "v1" and not matched           # 거부하고 CURRENT 로 대신
    m, matched = store.get(str(outside / "evil"))     # 절대 경로
    assert m.version == "v1" and not matched
    # 심볼릭 링크로 밖을 가리키는 버전 디렉터리도 거부
    (models_dir / "vlink").symlink_to(outside / "evil", target_is_directory=True)
    m, matched = store.get("vlink")
    assert m.version == "v1" and not matched
    assert "vlink" not in store.loaded_versions()
    # CURRENT 에 이상한 값이 들어 있으면 무시
    (models_dir / "CURRENT").write_text("../" + outside.name + "/evil", encoding="utf-8")
    assert store.read_current_pointer() is None
