import json
from pathlib import Path

import pytest


def write_model(models_dir: Path, version: str, items: dict[int, list[float]], users: dict[int, list[float]] | None = None,
                current: bool = True) -> None:
    d = models_dir / version
    d.mkdir(parents=True, exist_ok=True)
    doc = {
        "algorithm": "bpr_mf", "version": version, "factors": len(next(iter(items.values()))), "trainedAt": "2026-12-01T00:00:00",
        "items": {str(k): {"v": v, "b": 0.0} for k, v in items.items()},
        "users": {str(k): v for k, v in (users or {}).items()},
    }
    (d / "bpr_mf.json").write_text(json.dumps(doc), encoding="utf-8")
    if current:
        (models_dir / "CURRENT").write_text(version + "\n", encoding="utf-8")


# 2차원 장난감 임베딩: 1,2 = "펫" 방향, 3,4 = "코스튬" 방향
TOY_ITEMS = {1: [1.0, 0.0], 2: [0.9, 0.1], 3: [0.0, 1.0], 4: [0.1, 0.9]}


@pytest.fixture
def models_dir(tmp_path: Path) -> Path:
    write_model(tmp_path, "v1", TOY_ITEMS, users={7: [0.0, 2.0]})
    return tmp_path
