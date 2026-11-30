package com.example.recsys.pipeline.support;

import com.example.recsys.pipeline.PipelineProperties;
import jakarta.annotation.PreDestroy;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;

/**
 * "데이터 웨어하우스" 접근 객체. 로컬에서는 DuckDB 파일 하나가 Snowflake 역할을 한다.
 *
 * <p>왜 DataSource 빈으로 등록하지 않나? Spring Boot 는 DataSource 빈이 하나도 없을 때만 spring.datasource.*
 * 로 서빙 DB 를 자동 구성한다. 웨어하우스를 별도 객체로 두면 서빙 DB(H2/MySQL) 자동 구성을 그대로 쓸 수 있다.
 *
 * <p>Snowflake 라면: 연결은 JDBC(net.snowflake:snowflake-jdbc) 로 동일하지만, 쿼리마다 Virtual Warehouse(컴퓨트)
 * 크기(XS~6XL)를 골라 비용/속도를 조절하고, 스토리지와 컴퓨트가 분리되어 있다. DuckDB 는 이 프로세스 안에서 돈다.
 */
@Component
public class Warehouse {

    private final DuckDBConnection connection;
    private final JdbcTemplate jdbc;

    public Warehouse(PipelineProperties props) throws SQLException, IOException {
        String url = props.warehouseUrl();
        Path file = Path.of(url.substring("jdbc:duckdb:".length()));
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        this.connection = (DuckDBConnection) DriverManager.getConnection(url);
        // DuckDB 는 같은 파일을 한 프로세스만 쓰기로 열 수 있다. 연결 하나를 계속 재사용한다.
        this.jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    /** 대량 적재용 Appender (JDBC batch insert 보다 수십 배 빠르다. Snowflake 의 COPY INTO / PUT 과 비슷한 위치). */
    public DuckDBAppender appender(String schema, String table) throws SQLException {
        return connection.createAppender(schema, table);
    }

    /** classpath 의 SQL 파일을 ${key} 치환 후 문장 단위로 실행한다. */
    public int runScript(String classpathLocation, Map<String, Object> params) {
        String sql;
        try (var in = getClass().getClassLoader().getResourceAsStream(classpathLocation)) {
            if (in == null) throw new IllegalArgumentException("SQL 파일 없음: " + classpathLocation);
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (var e : params.entrySet()) sql = sql.replace("${" + e.getKey() + "}", String.valueOf(e.getValue()));
        return SqlScripts.execute(jdbc, sql);
    }

    public long count(String table) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return n == null ? 0 : n;
    }

    @PreDestroy
    public void close() throws SQLException {
        connection.close();
    }
}
