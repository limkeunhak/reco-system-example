"""모델 파일 로딩과 핫 리로드.

pipeline 이 만드는 파일 구조:
    data/models/CURRENT                    ← 활성 버전 이름 한 줄
    data/models/v20261130-112027/bpr_mf.json

- 요청에 modelVersion 이 오면 그 버전을 쓴다. recommend-api 가 서빙 중인 배치 후보와 같은 버전의 벡터로 점수를 내야
  "후보는 v2, 재랭킹 벡터는 v1" 같은 불일치가 생기지 않는다. 처음 보는 버전이면 디렉터리에서 바로 로드한다.
- 그 버전 파일이 없으면(정리됨, 아직 복사 전) CURRENT 버전으로 대신하고 응답에 versionMismatch 로 알린다.
- 백그라운드 스레드가 CURRENT 를 주기적으로 확인해 바뀌면 미리 로드한다 (첫 요청이 로딩 시간을 떠안지 않게).
"""

from __future__ import annotations

import json
import logging
import math
import re
import threading
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from pathlib import Path

log = logging.getLogger("model_store")

MODEL_FILE = "bpr_mf.json"

# 버전 이름 허용 패턴 (4단계 리뷰 #1). 버전은 요청 본문(modelVersion)과 CURRENT 파일에서 오는 "외부 입력" 이고 파일 경로가 된다.
# 제약이 없으면 "../../etc" 나 "/tmp/x" 로 모델 디렉터리 밖 파일을 읽게 만들 수 있다(경로 순회).
# 영문/숫자로 시작하고 영문·숫자·._- 만, 최대 64자. 슬래시가 없으므로 하위 경로로 못 내려가고, 아래에서 resolve 후 한 번 더 확인한다.
VERSION_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")


def is_safe_version(version: str | None) -> bool:
    return bool(version) and VERSION_PATTERN.fullmatch(version) is not None


@dataclass(frozen=True)
class LoadedModel:
    version: str
    factors: int
    trained_at: str | None
    item_vectors: dict[int, list[float]]
    item_bias: dict[int, float]
    user_vectors: dict[int, list[float]]
    item_norms: dict[int, float] = field(repr=False)
    loaded_at: float

    @staticmethod
    def from_file(version: str, path: Path) -> "LoadedModel":
        doc = json.loads(path.read_text(encoding="utf-8"))
        items = {int(k): v["v"] for k, v in doc["items"].items()}
        bias = {int(k): float(v["b"]) for k, v in doc["items"].items()}
        users = {int(k): v for k, v in doc.get("users", {}).items()}
        norms = {k: math.sqrt(sum(x * x for x in v)) for k, v in items.items()}
        return LoadedModel(
            version=doc.get("version") or version,
            factors=int(doc["factors"]),
            trained_at=doc.get("trainedAt"),
            item_vectors=items,
            item_bias=bias,
            user_vectors=users,
            item_norms=norms,
            loaded_at=time.time(),
        )


class ModelStore:
    def __init__(self, models_dir: Path, max_loaded: int = 2):
        self.models_dir = Path(models_dir)
        self.max_loaded = max_loaded
        self._loaded: OrderedDict[str, LoadedModel] = OrderedDict()  # LRU
        self._lock = threading.Lock()
        self._current: str | None = None
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    # ── 조회 ──

    def current_version(self) -> str | None:
        return self._current

    def loaded_versions(self) -> list[str]:
        with self._lock:
            return list(self._loaded.keys())

    def get(self, version: str | None) -> tuple[LoadedModel | None, bool]:
        """(모델, 요청 버전과 일치 여부). 요청 버전이 없거나 못 찾으면 CURRENT 로 대신한다."""
        if version:
            m = self._get_or_load(version)
            if m is not None:
                return m, True
        current = self._current
        m = self._get_or_load(current) if current else None
        return m, version is None or (m is not None and m.version == version)

    # ── 로딩 ──

    def read_current_pointer(self) -> str | None:
        p = self.models_dir / "CURRENT"
        try:
            v = p.read_text(encoding="utf-8").strip()
        except FileNotFoundError:
            return None
        if v and not is_safe_version(v):
            log.error("CURRENT 의 버전 이름이 허용 패턴이 아닙니다 → 무시: %r", v[:80])
            return None
        return v or None

    def reload_current(self) -> bool:
        """CURRENT 가 바뀌었으면 새 버전을 로드하고 True. 로드 실패 시 기존 버전 유지."""
        pointer = self.read_current_pointer()
        if pointer is None or pointer == self._current:
            return False
        m = self._get_or_load(pointer)
        if m is None:
            log.error("CURRENT=%s 를 로드하지 못해 기존 버전(%s) 유지", pointer, self._current)
            return False
        log.info("모델 버전 전환: %s → %s (items=%d, users=%d)", self._current, pointer, len(m.item_vectors), len(m.user_vectors))
        self._current = pointer
        return True

    def _get_or_load(self, version: str) -> LoadedModel | None:
        with self._lock:
            if version in self._loaded:
                self._loaded.move_to_end(version)
                return self._loaded[version]
        if not is_safe_version(version):
            log.warning("허용되지 않는 버전 이름 → 로드 거부: %r", str(version)[:80])
            return None
        root = self.models_dir.resolve()
        path = (root / version / MODEL_FILE).resolve()
        # 심볼릭 링크 등으로 결국 모델 디렉터리 밖을 가리키면 거부 (패턴 검사 + 실제 경로 검사의 이중 방어)
        if not path.is_relative_to(root):
            log.warning("모델 디렉터리 밖 경로 → 로드 거부: %s", path)
            return None
        if not path.is_file():
            return None
        try:
            m = LoadedModel.from_file(version, path)
        except (OSError, ValueError, KeyError) as e:  # 깨진 파일: 서비스는 계속, 이 버전만 못 씀
            log.error("모델 파일 로드 실패 %s: %s", path, e)
            return None
        with self._lock:
            self._loaded[version] = m
            self._loaded.move_to_end(version)
            while len(self._loaded) > self.max_loaded:
                evicted, _ = self._loaded.popitem(last=False)
                log.info("메모리에서 내림: %s", evicted)
        return m

    # ── 백그라운드 감시 ──

    def start_watcher(self, interval_sec: float) -> None:
        self.reload_current()

        def loop() -> None:
            while not self._stop.wait(interval_sec):
                try:
                    self.reload_current()
                except Exception:  # noqa: BLE001 - 감시 스레드는 절대 죽지 않게
                    log.exception("모델 감시 중 오류")

        self._thread = threading.Thread(target=loop, name="model-watcher", daemon=True)
        self._thread.start()

    def stop_watcher(self) -> None:
        self._stop.set()
