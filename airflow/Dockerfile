# Airflow 이미지에는 Java 가 없어서 pipeline.jar 를 못 돌린다. 공식 JRE 이미지에서 런타임만 복사해 온다.
FROM eclipse-temurin:21-jre AS jre
FROM apache/airflow:2.10.5-python3.12
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk PATH="/opt/java/openjdk/bin:${PATH}"
