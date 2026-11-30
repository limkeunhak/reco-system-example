"""실시간 재랭킹 점수 (순수 함수).

배치 후보는 "어제까지의 행동" 으로 만든 것이다. 유저가 방금 펫 두 개를 클릭했다면 지금은 펫 쪽이 더 맞을 것이다.
그 "지금" 을 반영하는 것이 실시간 재랭킹이다.

    final = w_batch · batch + w_session · session + w_user · user

    batch   : 배치 점수를 후보 안에서 0~1 로 정규화 (min-max)
    session : 후보 벡터와 "최근 행동 상품 벡터 평균" 의 코사인 유사도, 음수는 0 으로 자름 → 0~1
              ((cos+1)/2 로 옮기면 무관한 상품도 0.5 를 받아 신호가 약해진다)
    user    : σ(p_u · q_i + b_i) — BPR 이 학습한 장기 취향 (유저 벡터가 있을 때)

최근 행동이 없으면 session 항을 빼고 나머지 가중치를 다시 나눈다 (새 정보가 없으면 배치 순서를 크게 흔들지 않는다).
모델에 없는 상품(신상품)은 해당 항에 "같은 요청의 다른 후보 평균" 을 준다 → 벡터가 없다는 이유로 손해도 이득도 보지 않는다.
"""

from __future__ import annotations

import math
from dataclasses import dataclass

from app.model_store import LoadedModel


@dataclass(frozen=True)
class Weights:
    batch: float = 0.5
    session: float = 0.3
    user: float = 0.2


@dataclass(frozen=True)
class Scored:
    item_id: int
    score: float
    batch: float
    session: float | None
    user: float | None


def _sigmoid(x: float) -> float:
    """수치적으로 안정한 시그모이드. 1/(1+e^-x) 를 그대로 쓰면 x 가 큰 음수일 때 e^-x 가 넘쳐 OverflowError (4단계 리뷰 #13)."""
    if x >= 0:
        return 1.0 / (1.0 + math.exp(-x))
    z = math.exp(x)
    return z / (1.0 + z)


def _normalize(values: list[float]) -> list[float]:
    lo, hi = min(values), max(values)
    if hi - lo < 1e-12:
        return [1.0 for _ in values]
    return [(v - lo) / (hi - lo) for v in values]


def session_vector(model: LoadedModel, recent: list[int]) -> list[float] | None:
    """최근 행동 상품 벡터의 평균. 최근 것일수록 가중치를 더 준다 (1, 1/2, 1/3 ...)."""
    acc = [0.0] * model.factors
    total = 0.0
    for rank, item in enumerate(recent):
        v = model.item_vectors.get(item)
        if v is None:
            continue
        w = 1.0 / (rank + 1)
        for f in range(model.factors):
            acc[f] += w * v[f]
        total += w
    if total == 0:
        return None
    return [x / total for x in acc]


def _cosine(a: list[float], b: list[float], b_norm: float) -> float:
    an = math.sqrt(sum(x * x for x in a))
    if an == 0 or b_norm == 0:
        return 0.0
    return sum(x * y for x, y in zip(a, b)) / (an * b_norm)


def rerank(model: LoadedModel | None, user_id: int, candidates: list[tuple[int, float]], recent: list[int],
           weights: Weights = Weights()) -> list[Scored]:
    if not candidates:
        return []
    batch = _normalize([s for _, s in candidates])
    sess = session_vector(model, recent) if model else None
    user_vec = model.user_vectors.get(user_id) if model else None

    w_batch = weights.batch
    w_session = weights.session if sess is not None else 0.0
    w_user = weights.user if user_vec is not None else 0.0
    total_w = w_batch + w_session + w_user

    s_vals: list[float | None] = []
    u_vals: list[float | None] = []
    for item_id, _ in candidates:
        q = model.item_vectors.get(item_id) if model else None
        s_vals.append(max(0.0, _cosine(sess, q, model.item_norms[item_id])) if sess is not None and q is not None else None)
        u_vals.append(_sigmoid(sum(x * y for x, y in zip(user_vec, q)) + model.item_bias[item_id])
                      if user_vec is not None and q is not None else None)
    s_vals = _fill_unknown(s_vals) if sess is not None else s_vals
    u_vals = _fill_unknown(u_vals) if user_vec is not None else u_vals

    out: list[Scored] = []
    for (item_id, _), b, s_val, u_val in zip(candidates, batch, s_vals, u_vals):
        final = (w_batch * b + w_session * (s_val or 0.0) + w_user * (u_val or 0.0)) / total_w
        out.append(Scored(item_id, round(final, 6), round(b, 6),
                          None if s_val is None else round(s_val, 6), None if u_val is None else round(u_val, 6)))
    # 점수 내림차순, 같으면 원래(배치) 순서 유지 — sorted 는 안정 정렬
    return sorted(out, key=lambda s: -s.score)


def _fill_unknown(values: list[float | None]) -> list[float]:
    known = [v for v in values if v is not None]
    mean = sum(known) / len(known) if known else 0.0
    return [mean if v is None else v for v in values]
