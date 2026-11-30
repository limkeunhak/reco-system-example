"""
추천 배치 파이프라인 DAG.

    ingest ─▶ transform ─▶ train ─▶ evaluate ─▶ publish ─▶ notify_success
       ▲
    wait_for_logs (전날 로그 파일 도착 대기)

pipeline 모듈의 단계를 그대로 하나씩 태스크로 감쌌다 (`java -jar pipeline.jar <단계>`).
각 단계가 개별 실행 가능하고 실패 시 0 이 아닌 종료 코드를 내도록 만든 이유가 바로 이것이다.
generate(합성 데이터)는 로컬 학습용이라 운영 DAG 에 넣지 않는다. 운영에서는 게임 서버 로그가 그 자리를 채운다.

핵심 개념
---------
- schedule: 매일 04:00 (KST). 전날 로그가 다 모인 뒤 + 트래픽이 적은 시간.
- 의존성(>>): 앞 태스크가 성공해야 다음이 돈다. transform 이 실패하면 train/publish 는 돌지 않아 이전 모델이 계속 서빙된다.
- retries: 일시 장애(네트워크, DB 락)는 재시도로 해결되는 경우가 많다. 단, publish 의 품질 게이트 실패(종료 코드 3)는
  재시도해도 결과가 같으므로 재시도하지 않고 바로 실패로 끝내고 사람을 부른다 → `retries=0` + 알림.
- 멱등성: 같은 날짜로 두 번 돌려도 결과가 같아야 재시도·백필이 안전하다. pipeline 의 ingest/transform 은 전체 재생성(CREATE OR REPLACE),
  publish 는 매번 새 버전 → 재실행해도 데이터가 중복되지 않는다.
- catchup / 백필(backfill): catchup=True 면 Airflow 가 멈춰 있던 기간의 실행을 날짜별로 몰아서 돌린다.
  추천 모델은 "최신 데이터로 한 번" 이면 충분하므로 catchup=False. 과거 특정 날짜를 다시 만들고 싶으면 명시적으로:
      airflow dags backfill recommendation_pipeline -s 2026-11-01 -e 2026-11-07
  각 실행의 기준 시각은 {{ data_interval_end }} 이고, transform 에 --pipeline.transform.as-of 로 넘긴다.
  그래서 2026-11-20 실행을 오늘 다시 돌려도 "11-20 기준" 의 분할점·피처로 만들어진다 (실행 시각과 무관 = 재현 가능).
- max_active_runs=1: 두 실행이 동시에 publish 하면 버전 전환이 꼬인다. DuckDB 파일도 한 프로세스만 쓸 수 있다.

Snowflake 환경이라면
--------------------
- ingest   → `CopyFromExternalStageToSnowflakeOperator` (S3 Stage → COPY INTO raw.events) 또는 Snowpipe 로 대체하고 DAG 에서는 센서만
- transform→ `SQLExecuteQueryOperator(conn_id="snowflake_default", sql="sql/transform_clean.sql")`
             (구버전 `SnowflakeOperator`). warehouse 크기는 연결 설정이나 `ALTER WAREHOUSE ... SET WAREHOUSE_SIZE` 로 조절
- train    → `KubernetesPodOperator` / `EcsRunTaskOperator` 로 학습 컨테이너 실행 (Snowflake 에서 학습 데이터를 읽음),
             또는 Snowpark ML
- 로그 도착 대기 → `S3KeySensor`
- 알림     → `SlackWebhookOperator` / on_failure_callback
"""

from __future__ import annotations

from datetime import datetime, timedelta

import pendulum
from airflow import DAG
from airflow.operators.bash import BashOperator
from airflow.operators.empty import EmptyOperator
from airflow.sensors.filesystem import FileSensor

# docker-compose 의 airflow 컨테이너에서 저장소가 /opt/recsys 에 마운트된다
PROJECT_DIR = "/opt/recsys"
PIPELINE_JAR = f"{PROJECT_DIR}/pipeline/build/libs/pipeline-0.1.0.jar"
# 서빙 DB: 로컬 H2 파일 대신 compose 의 MySQL 로 (mysql 프로필)
JAVA = "java -Xmx2g -jar " + PIPELINE_JAR
PROFILE = "--spring.profiles.active=mysql --spring.datasource.url=jdbc:mysql://mysql:3306/recsys?rewriteBatchedStatements=true"

KST = pendulum.timezone("Asia/Seoul")


def notify_failure(context: dict) -> None:
    """실패 알림 자리. 실무에서는 Slack/PagerDuty 로 보낸다.

    예) SlackWebhookHook(slack_webhook_conn_id="slack_recsys").send(text=...)
    어떤 태스크가, 어떤 실행일에, 몇 번째 시도에서 실패했는지 + 로그 URL 을 같이 보내야 새벽에 받은 사람이 바로 판단할 수 있다.
    """
    ti = context["task_instance"]
    print(f"[ALERT] {ti.dag_id}.{ti.task_id} 실패 (ds={context['ds']}, try={ti.try_number}) 로그: {ti.log_url}")


default_args = {
    "owner": "recsys",
    "retries": 2,
    "retry_delay": timedelta(minutes=5),
    "retry_exponential_backoff": True,
    "execution_timeout": timedelta(minutes=30),   # 멈춘 태스크가 다음 날 실행까지 막지 않게
    "on_failure_callback": notify_failure,
}

with DAG(
    dag_id="recommendation_pipeline",
    description="게임 상점 추천: 적재 → 피처 → 학습 → 평가 → 배포",
    schedule="0 4 * * *",
    start_date=datetime(2026, 11, 1, tzinfo=KST),
    catchup=False,
    max_active_runs=1,
    default_args=default_args,
    tags=["recsys", "batch"],
    doc_md=__doc__,
) as dag:

    # 전날 로그 파일이 도착할 때까지 기다린다 (최대 2시간). 로그가 늦게 오면 반쪽짜리 데이터로 학습하는 사고를 막는다.
    wait_for_logs = FileSensor(
        task_id="wait_for_logs",
        filepath=f"{PROJECT_DIR}/data/raw/events/events_{{{{ ds }}}}.csv",
        poke_interval=300,
        timeout=2 * 60 * 60,
        mode="reschedule",   # 기다리는 동안 워커 슬롯을 놓아준다
    )

    ingest = BashOperator(task_id="ingest", bash_command=f"cd {PROJECT_DIR} && {JAVA} ingest {PROFILE}")
    # 배치 기준 시각 = 이 실행이 담당하는 구간의 끝. 백필해도 그날 기준으로 다시 만들어진다
    AS_OF = "{{ data_interval_end.in_timezone('Asia/Seoul').strftime('%Y-%m-%dT%H:%M:%S') }}"
    transform = BashOperator(task_id="transform",
                             bash_command=f"cd {PROJECT_DIR} && {JAVA} transform --pipeline.transform.as-of={AS_OF} {PROFILE}")
    train = BashOperator(
        task_id="train",
        bash_command=f"cd {PROJECT_DIR} && {JAVA} train {PROFILE}",
        execution_timeout=timedelta(hours=1),
    )
    evaluate = BashOperator(task_id="evaluate", bash_command=f"cd {PROJECT_DIR} && {JAVA} evaluate {PROFILE}")
    publish = BashOperator(
        task_id="publish",
        bash_command=f"cd {PROJECT_DIR} && {JAVA} publish {PROFILE}",
        retries=0,   # 종료 코드 3(품질 게이트 실패)은 재시도해도 같다 → 바로 알림. 이전 버전이 계속 서빙되므로 서비스 영향 없음
    )
    notify_success = EmptyOperator(task_id="notify_success")  # 성공 알림/다운스트림 트리거 자리

    wait_for_logs >> ingest >> transform >> train >> evaluate >> publish >> notify_success
