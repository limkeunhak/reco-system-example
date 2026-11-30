from app.model_store import ModelStore
from app.rerank import Weights, rerank, session_vector


def load(models_dir):
    store = ModelStore(models_dir)
    store.reload_current()
    return store.get(None)[0]


def test_recent_behavior_moves_similar_items_up(models_dir):
    model = load(models_dir)
    # 배치 순서: 코스튬(3,4) 이 위. 그런데 방금 펫(1)을 봤다
    candidates = [(3, 0.9), (4, 0.8), (2, 0.5), (1, 0.4)]
    out = rerank(model, user_id=999, candidates=candidates, recent=[1], weights=Weights(batch=0.4, session=0.6, user=0.0))
    assert {s.item_id for s in out[:2]} == {1, 2}
    assert out[0].session is not None and out[0].user is None  # 유저 벡터 없는 유저


def test_without_recent_and_user_keeps_batch_order(models_dir):
    model = load(models_dir)
    candidates = [(3, 0.9), (1, 0.5), (4, 0.1)]
    out = rerank(model, user_id=999, candidates=candidates, recent=[])
    assert [s.item_id for s in out] == [3, 1, 4]
    assert out[0].score == 1.0 and out[-1].score == 0.0  # min-max 정규화


def test_user_vector_term_is_used(models_dir):
    model = load(models_dir)
    # 유저 7 은 코스튬 방향 벡터 → 같은 배치 점수면 코스튬이 위
    out = rerank(model, user_id=7, candidates=[(1, 0.5), (3, 0.5)], recent=[], weights=Weights(batch=0.5, session=0.0, user=0.5))
    assert [s.item_id for s in out] == [3, 1]


def test_unknown_items_get_neutral_scores_and_no_model_is_batch_only(models_dir):
    model = load(models_dir)
    out = rerank(model, 999, [(1, 1.0), (404, 0.0)], recent=[1])
    unknown = next(s for s in out if s.item_id == 404)
    assert unknown.session == 1.0  # 모르는 상품 = 다른 후보(1: 유사도 1.0) 평균
    assert [s.item_id for s in rerank(None, 1, [(5, 0.1), (6, 0.9)], recent=[1])] == [6, 5]
    assert rerank(model, 1, [], []) == []


def test_session_vector_weights_recent_more(models_dir):
    model = load(models_dir)
    v = session_vector(model, [3, 1])  # 3 이 더 최근
    assert v[1] > v[0]
    assert session_vector(model, [404]) is None


def test_sigmoid_is_stable_for_extreme_values():
    """4단계 리뷰 #13: 큰 음수에서 OverflowError 가 나지 않는다"""
    from app.rerank import _sigmoid
    assert _sigmoid(-1000.0) == 0.0
    assert _sigmoid(1000.0) == 1.0
    assert abs(_sigmoid(0.0) - 0.5) < 1e-12
