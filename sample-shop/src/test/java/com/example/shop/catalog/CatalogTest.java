package com.example.shop.catalog;

import com.example.shop.TestSupport;
import com.example.shop.config.ShopProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** 3단계: 상품 마스터는 파이프라인이 만든 현재 파일을 쓰고, 바뀌면 다시 읽는다 (스냅샷과 어긋나 이벤트가 400 으로 거절되는 문제) */
class CatalogTest {

    private static ShopProperties propsWithFile(String file) {
        ShopProperties base = TestSupport.props("http://localhost:1");
        return new ShopProperties(base.recommendApi(), new ShopProperties.CatalogSource(file, Duration.ofSeconds(30)),
                base.defaultDisplay(), base.displaySize(), base.events(), base.simulator());
    }

    @Test
    void 현재_상품_파일을_읽고_바뀌면_다시_읽는다(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("items.csv");
        Files.writeString(f, "item_id,name,category,price,on_sale,one_time,released_at\n1,A,PET,100,true,true,2026-01-01\n");
        Catalog c = new Catalog(propsWithFile(f.toString()));
        assertThat(c.size()).isEqualTo(1);
        assertThat(c.source()).endsWith("items.csv");
        assertThat(c.reloadIfChanged()).isFalse(); // 그대로면 다시 읽지 않는다

        // 파이프라인이 상품을 새로 만들었다 (신상품 2 추가, 1 판매 종료)
        Files.writeString(f, "item_id,name,category,price,on_sale,one_time,released_at\n1,A,PET,100,false,true,2026-01-01\n2,B,COSTUME,200,true,true,2026-11-30\n");
        Files.setLastModifiedTime(f, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertThat(c.reloadIfChanged()).isTrue();
        assertThat(c.find(2)).isPresent();
        assertThat(c.find(1).orElseThrow().onSale()).isFalse();

        // 깨지거나 빈 파일이면 이전 목록 유지
        Files.writeString(f, "item_id,name,category,price,on_sale,one_time,released_at\n");
        Files.setLastModifiedTime(f, FileTime.fromMillis(System.currentTimeMillis() + 10000));
        assertThat(c.reloadIfChanged()).isFalse();
        assertThat(c.size()).isEqualTo(2);
    }

    @Test
    void 파일이_없으면_빌드_시점_스냅샷으로_뜬다(@TempDir Path dir) {
        Catalog c = new Catalog(propsWithFile(dir.resolve("none.csv").toString()));
        assertThat(c.size()).isGreaterThan(100);
        assertThat(c.source()).isEqualTo("classpath:catalog/items.csv");
    }
}
