package org.example.item.config;

import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.example.item.service.IItemService;
import org.example.item.service.IItemStockService;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class RedisHandler implements InitializingBean {
  private static final String ITEM_KEY_PREFIX = "item:id:";
  private static final String STOCK_KEY_PREFIX = "item:stock:id:";

  /**
   * Jackson 3 (Spring Boot 4 默认) 默认将日期序列化为 ISO-8601 字符串
   * 与 Spring MVC 返回 JSON 的格式一致, 避免 "Redis 命中 (OpenResty 直接返回)"
   * 与 "回源 (Tomcat 返回)" 两条路径日期格式不同
   */
  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  @Autowired
  private StringRedisTemplate redisTemplate;

  @Autowired
  private IItemService itemService;
  @Autowired
  private IItemStockService stockService;

  @Override
  public void afterPropertiesSet() {
    // 先清理旧缓存, 避免数据库中已删除的数据在 Redis 中永久残留
    // (如偏移量文件丢失后重启, CDC 不会重放删除事件)
    evictByPattern(ITEM_KEY_PREFIX + "*");
    evictByPattern(STOCK_KEY_PREFIX + "*");

    // 查询商品信息 (排除逻辑删除 status=3, 与 findById / 分页查询 / CDC 保持一致)
    List<Item> itemList = itemService.query().ne("status", 3).list();
    Map<String, String> itemJsonMap = new HashMap<>();
    for (Item item : itemList) {
      itemJsonMap.put(ITEM_KEY_PREFIX + item.getId(), MAPPER.writeValueAsString(item));
    }

    // 查询商品库存信息
    List<ItemStock> stockList = stockService.list();
    Map<String, String> stockJsonMap = new HashMap<>();
    for (ItemStock stock : stockList) {
      stockJsonMap.put(STOCK_KEY_PREFIX + stock.getId(), MAPPER.writeValueAsString(stock));
    }

    // pipeline 批量写入, 避免逐条 SET 的 N 次网络往返
    pipelineSet(itemJsonMap);
    pipelineSet(stockJsonMap);
  }

  public void saveItem(Item item) {
    redisTemplate.opsForValue().set(ITEM_KEY_PREFIX + item.getId(), MAPPER.writeValueAsString(item));
  }

  public void deleteItemById(Long id) {
    redisTemplate.delete(ITEM_KEY_PREFIX + id);
  }

  public void saveStock(ItemStock stock) {
    redisTemplate.opsForValue().set(STOCK_KEY_PREFIX + stock.getId(), MAPPER.writeValueAsString(stock));
  }

  public void deleteStockById(Long id) {
    redisTemplate.delete(STOCK_KEY_PREFIX + id);
  }

  private void pipelineSet(Map<String, String> kv) {
    if (kv.isEmpty()) {
      return;
    }
    redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
      for (Map.Entry<String, String> entry : kv.entrySet()) {
        connection.stringCommands().set(
          entry.getKey().getBytes(StandardCharsets.UTF_8),
          entry.getValue().getBytes(StandardCharsets.UTF_8));
      }
      return null;
    });
  }

  /** 用 SCAN 渐进扫描并分批删除匹配的 key, 避免生产环境使用阻塞的 KEYS 命令 */
  private void evictByPattern(String pattern) {
    redisTemplate.execute((RedisCallback<Void>) connection -> {
      List<byte[]> buffer = new ArrayList<>();
      try (Cursor<byte[]> cursor = connection.keyCommands()
        .scan(ScanOptions.scanOptions().match(pattern).count(500).build())) {
        while (cursor.hasNext()) {
          buffer.add(cursor.next());
          if (buffer.size() >= 500) {
            connection.keyCommands().del(buffer.toArray(new byte[0][]));
            buffer.clear();
          }
        }
      }
      if (!buffer.isEmpty()) {
        connection.keyCommands().del(buffer.toArray(new byte[0][]));
      }
      return null;
    });
  }
}
