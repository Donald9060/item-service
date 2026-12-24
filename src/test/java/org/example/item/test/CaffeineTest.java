package org.example.item.test;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CaffeineTest {
  // 基本用法测试
  @Test
  void testBasicOps() {
    // 构建 cache 对象
    Cache<String, String> cache = Caffeine.newBuilder().build();

    // 存数据
    cache.put("name", "张三");

    // 取数据
    String name = cache.getIfPresent("name");
    assertEquals("张三", name);

    /*
     * 取数据, 包含两个参数:
     *  参数一: 缓存的 key
     *  参数二: Lambda 表达式, 表达式参数就是缓存的 key, 方法体是查询数据库的逻辑
     * 优先根据 key 查询 JVM 缓存, 如果未命中, 则执行参数二的 Lambda 表达式
     */
    String defaultName = cache.get("defaultName", key -> {
      // 根据 key 去数据库查询数据
      return "李四";
    });
    assertEquals("李四", defaultName);
  }

  // 基于大小设置驱逐策略
  @Test
  void testEvictByNum() {
    // 创建缓存对象
    Cache<String, String> cache = Caffeine.newBuilder()
      // 设置缓存大小上限为 1
      .maximumSize(1)
      .build();
    // 存数据
    cache.put("gf1", "柳岩");
    cache.put("gf2", "范冰冰");
    cache.put("gf3", "迪丽热巴");
    // 显式触发驱逐清理, 避免依赖异步线程与 Thread.sleep
    cache.cleanUp();
    assertEquals(1, cache.estimatedSize());
  }

  // 基于时间设置驱逐策略
  @Test
  void testEvictByTime() throws InterruptedException {
    // 创建缓存对象
    Cache<String, String> cache = Caffeine.newBuilder()
      .expireAfterWrite(Duration.ofMillis(200)) // 设置缓存有效期为 200ms
      .build();
    // 存数据
    cache.put("gf", "柳岩");
    // 获取数据
    assertEquals("柳岩", cache.getIfPresent("gf"));
    // 等待过期
    Thread.sleep(300L);
    assertNull(cache.getIfPresent("gf"));
  }
}
