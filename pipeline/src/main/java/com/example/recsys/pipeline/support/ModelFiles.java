package com.example.recsys.pipeline.support;

import com.example.recsys.pipeline.PipelineProperties;
import com.example.recsys.pipeline.model.BprMfModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * model-server(Python) 가 읽는 모델 파일 관리.
 *
 * <pre>
 *  data/models/staging/bpr_mf.json       ← train 이 씀 (아직 버전 없음)
 *  data/models/v20261130-112027/...      ← publish 가 검증 통과 후 복사 (버전별 디렉터리 = 블루/그린)
 *  data/models/CURRENT                   ← 활성 버전 이름 한 줄 (model-server 시작 시 기본값)
 * </pre>
 * recommend-api 는 재랭킹 요청에 자기가 서빙 중인 modelVersion 을 실어 보내고, model-server 는 그 버전 디렉터리를 로드한다.
 * 그래서 DB 포인터(active_model_version) 와 모델 파일 버전이 어긋나지 않는다. 롤백해도 이전 버전 디렉터리가 남아 있으면 그대로 동작한다.
 *
 * <p>실무에선 S3 같은 오브젝트 스토리지 + 모델 레지스트리(MLflow 등)를 쓴다. 디렉터리 구조와 원칙은 같다.
 */
@Component
public class ModelFiles {

    public static final String FILE_NAME = "bpr_mf.json";
    private final Path root;
    private final ObjectMapper json = new ObjectMapper();

    public ModelFiles(PipelineProperties props) {
        this.root = Path.of(props.dataDir(), "models");
    }

    public Path writeStaging(BprMfModel model, int factors) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("algorithm", "bpr_mf");
        doc.put("factors", factors);
        doc.put("trainedAt", LocalDateTime.now().withNano(0).toString());
        Map<String, Object> items = new TreeMap<>();
        model.itemVectors().forEach((id, v) -> items.put(String.valueOf(id),
                Map.of("v", round(v), "b", Math.round(model.itemBiases().get(id) * 1e5) / 1e5)));
        Map<String, Object> users = new TreeMap<>();
        model.userVectors().forEach((id, v) -> users.put(String.valueOf(id), round(v)));
        doc.put("items", items);
        doc.put("users", users);
        try {
            Path dir = root.resolve("staging");
            Files.createDirectories(dir);
            Path tmp = dir.resolve(FILE_NAME + ".tmp");
            json.writeValue(tmp.toFile(), doc);
            return Files.move(tmp, dir.resolve(FILE_NAME), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** staging 을 버전 디렉터리로 복사하고 버전 이름을 기록한다. staging 이 없으면 false (train 을 안 돌린 경우). */
    public boolean promoteStaging(String version) {
        Path src = root.resolve("staging").resolve(FILE_NAME);
        if (!Files.exists(src)) return false;
        try {
            Path dir = root.resolve(version);
            Files.createDirectories(dir);
            Map<String, Object> doc = json.readValue(src.toFile(), Map.class);
            doc.put("version", version);
            Path tmp = dir.resolve(FILE_NAME + ".tmp");
            json.writeValue(tmp.toFile(), doc);
            Files.move(tmp, dir.resolve(FILE_NAME), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** CURRENT 포인터 갱신. 임시 파일에 쓰고 rename 해서, 읽는 쪽이 반쯤 쓰인 파일을 보지 않게 한다. */
    public void setCurrent(String version) {
        if (!Files.isDirectory(root.resolve(version))) return; // 모델 파일 없는 버전(이전 방식으로 배포된 버전 등)
        try {
            Path tmp = root.resolve("CURRENT.tmp");
            Files.writeString(tmp, version + "\n");
            Files.move(tmp, root.resolve("CURRENT"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void delete(String version) {
        Path dir = root.resolve(version);
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static double[] round(double[] v) {
        double[] r = new double[v.length];
        for (int i = 0; i < v.length; i++) r[i] = Math.round(v[i] * 1e5) / 1e5;
        return r;
    }
}
