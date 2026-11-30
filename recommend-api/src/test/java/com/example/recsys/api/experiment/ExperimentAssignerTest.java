package com.example.recsys.api.experiment;

import com.example.recsys.api.config.RecsysProperties.Experiment;
import com.example.recsys.api.config.RecsysProperties.Experiment.Group;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentAssignerTest {

    private final Experiment exp = new Experiment("exp", "salt-1", List.of(
            new Group("control", "popularity", 0, 49), new Group("treatment", "item_cf", 50, 99)));

    @Test
    void sameUserAlwaysGetsSameGroup() {
        ExperimentAssigner a = new ExperimentAssigner(exp);
        for (long u = 1; u <= 100; u++) assertThat(a.assign(u)).isEqualTo(a.assign(u));
        assertThat(ExperimentAssigner.bucket("salt-1", 42)).isEqualTo(ExperimentAssigner.bucket("salt-1", 42));
    }

    @Test
    void bucketsAreRoughlyUniform() {
        ExperimentAssigner a = new ExperimentAssigner(exp);
        Map<String, Integer> counts = new HashMap<>();
        int[] buckets = new int[100];
        int n = 100_000;
        for (long u = 1; u <= n; u++) {
            counts.merge(a.assign(u).group(), 1, Integer::sum);
            buckets[ExperimentAssigner.bucket("salt-1", u)]++;
        }
        assertThat(counts.get("control") / (double) n).isBetween(0.49, 0.51);
        for (int b : buckets) assertThat(b).isBetween(850, 1150); // 기대값 1000
    }

    @Test
    void differentSaltShufflesUsers() {
        int same = 0;
        for (long u = 1; u <= 10_000; u++) {
            boolean t1 = ExperimentAssigner.bucket("salt-1", u) >= 50;
            boolean t2 = ExperimentAssigner.bucket("salt-2", u) >= 50;
            if (t1 == t2) same++;
        }
        // 독립이면 약 50% 만 같은 쪽. salt 가 효과 없으면 100%
        assertThat(same / 10_000.0).isBetween(0.47, 0.53);
    }

    @Test
    void invalidConfigFailsFast() {
        assertThatThrownBy(() -> new ExperimentAssigner(new Experiment("e", "s", List.of(new Group("a", "x", 0, 49)))))
                .hasMessageContaining("어느 그룹에도");
        assertThatThrownBy(() -> new ExperimentAssigner(new Experiment("e", "s",
                List.of(new Group("a", "x", 0, 60), new Group("b", "y", 50, 99))))).hasMessageContaining("겹침");
    }
}
