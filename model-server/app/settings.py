"""설정. 모두 환경 변수로 덮어쓸 수 있다 (12-factor)."""

import os
from dataclasses import dataclass
from pathlib import Path

# 기본 모델 디렉터리 = 저장소 루트의 data/models (pipeline 이 쓰는 곳)
_REPO_ROOT = Path(__file__).resolve().parents[2]


@dataclass(frozen=True)
class Settings:
    models_dir: Path
    reload_interval_sec: float
    max_loaded_versions: int
    weight_batch: float
    weight_session: float
    weight_user: float


def load_settings() -> Settings:
    return Settings(
        models_dir=Path(os.environ.get("MODELS_DIR", _REPO_ROOT / "data" / "models")),
        reload_interval_sec=float(os.environ.get("RELOAD_INTERVAL_SEC", "5")),
        # 블루/그린 전환 중에는 서버들이 잠깐 두 버전을 섞어 요청하므로 2개는 들고 있는다
        max_loaded_versions=int(os.environ.get("MAX_LOADED_VERSIONS", "2")),
        weight_batch=float(os.environ.get("WEIGHT_BATCH", "0.5")),
        weight_session=float(os.environ.get("WEIGHT_SESSION", "0.3")),
        weight_user=float(os.environ.get("WEIGHT_USER", "0.2")),
    )
