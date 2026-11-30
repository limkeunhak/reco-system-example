package com.example.recsys.api.experiment;

import com.example.recsys.api.config.RecsysProperties.Experiment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * userId 해시 기반 A/B 버킷팅.
 *
 * <p>왜 랜덤이 아니라 해시인가? 같은 유저는 언제, 어느 서버로 요청하든 항상 같은 그룹이어야 한다
 * (요청마다 그룹이 바뀌면 유저 경험도 섞이고 실험 결과도 오염된다). 해시는 상태 저장 없이 이를 보장한다.
 *
 * <p>왜 salt(실험 이름) 를 섞나? salt 없이 userId 만 해시하면 모든 실험에서 같은 유저들이 항상 같은 버킷에 몰린다.
 * 실험 A 의 treatment 유저가 실험 B 에서도 전부 treatment 가 되어 두 실험 효과가 뒤섞인다.
 *
 * <p>왜 userId % 100 이 아닌가? ID 가 순차 발급되면 "최근 가입자 = 특정 버킷" 처럼 편향이 생길 수 있다.
 */
public final class ExperimentAssigner {

    public static final int BUCKETS = 100;
    private final Experiment experiment;

    public ExperimentAssigner(Experiment experiment) {
        validate(experiment.groups());
        this.experiment = experiment;
    }

    public Assignment assign(long userId) {
        int bucket = bucket(experiment.salt(), userId);
        for (Experiment.Group g : experiment.groups()) {
            if (bucket >= g.bucketFrom() && bucket <= g.bucketTo()) {
                return new Assignment(experiment.name(), g.name(), g.algorithm(), bucket);
            }
        }
        throw new IllegalStateException("bucket " + bucket + " 에 해당하는 그룹 없음"); // validate 가 막아 준다
    }

    /** MD5(salt:userId) 앞 4바이트 → 0~99. 암호학적 안전성이 아니라 "고르게 퍼지는" 성질 때문에 쓴다. */
    public static int bucket(String salt, long userId) {
        try {
            byte[] h = MessageDigest.getInstance("MD5").digest((salt + ":" + userId).getBytes(StandardCharsets.UTF_8));
            int v = ((h[0] & 0xff) << 24) | ((h[1] & 0xff) << 16) | ((h[2] & 0xff) << 8) | (h[3] & 0xff);
            return Math.floorMod(v, BUCKETS);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 설정 실수(구간 겹침/빈 구간)는 서버 기동 시점에 바로 실패시킨다 (fail-fast). */
    static void validate(List<Experiment.Group> groups) {
        int[] owner = new int[BUCKETS];
        java.util.Arrays.fill(owner, -1);
        for (int gi = 0; gi < groups.size(); gi++) {
            var g = groups.get(gi);
            if (g.bucketFrom() < 0 || g.bucketTo() >= BUCKETS || g.bucketFrom() > g.bucketTo())
                throw new IllegalArgumentException("잘못된 버킷 구간: " + g);
            for (int b = g.bucketFrom(); b <= g.bucketTo(); b++) {
                if (owner[b] >= 0) throw new IllegalArgumentException("버킷 " + b + " 이 두 그룹에 겹침: " + groups.get(owner[b]).name() + ", " + g.name());
                owner[b] = gi;
            }
        }
        for (int b = 0; b < BUCKETS; b++) if (owner[b] < 0) throw new IllegalArgumentException("버킷 " + b + " 이 어느 그룹에도 속하지 않음");
    }
}
