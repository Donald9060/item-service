package org.example.item.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Optional;

@Configuration
public class CaffeineConfig {
  @Bean
  public Cache<Long, Optional<Item>> itemCache() {
    return Caffeine.newBuilder()
      .initialCapacity(100)
      .maximumSize(10_000)
      // 过期兜底: 缓存一致性以 CDC 同步为主通道, 若引擎异常停止
      // 数据最多陈旧 30 分钟后回源数据库
      .expireAfterWrite(Duration.ofMinutes(30))
      .build();
  }

  @Bean
  public Cache<Long, Optional<ItemStock>> stockCache() {
    return Caffeine.newBuilder()
      .initialCapacity(100)
      .maximumSize(10_000)
      // 库存对陈旧更敏感, 兜底过期时间更短
      .expireAfterWrite(Duration.ofMinutes(10))
      .build();
  }
}
