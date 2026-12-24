package org.example.item.cdc;

import com.github.benmanes.caffeine.cache.Cache;
import io.debezium.engine.ChangeEvent;
import lombok.extern.slf4j.Slf4j;
import org.example.item.config.RedisHandler;
import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Debezium 变更事件监听器, 取代原基于 Canal 的 {@code ItemHandler}
 * <p>
 * 监听 {@code tb_item} 与 {@code tb_item_stock} 两张表的 binlog 变更, 数据库写入/更新/删除时同步:
 * <ul>
 *   <li>JVM 进程缓存 (Caffeine)</li>
 *   <li>Redis 缓存</li>
 * </ul>
 */
@Slf4j
@Component
public class ItemCdcListener implements Consumer<ChangeEvent<String, String>> {
  /** 与 application.yml 中 JDBC serverTimezone 保持一致 */
  private static final ZoneId DB_ZONE = ZoneId.of("Asia/Shanghai");

  /**
   * Debezium 以 MySQL 列名 (下划线风格) 输出字段, 例如 {@code create_time}
   * 这里使用 SNAKE_CASE 命名策略, 将其映射到 {@link Item} 的驼峰字段;
   * Jackson 3 默认忽略未知字段 (FAIL_ON_UNKNOWN_PROPERTIES 默认关闭), 无需显式配置
   * <p>
   * 另外, MySQL {@code DATETIME} 无时区信息, Debezium 默认将其按 UTC 转为毫秒时间戳
   * 而 JDBC 按 {@code Asia/Shanghai} 读取; 这里将数字时间戳按 {@link #DB_ZONE} 还原为一致的 {@link Date}
   */
  private static final ObjectMapper MAPPER = JsonMapper.builder()
    .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
    .addModule(new SimpleModule().addDeserializer(Date.class, new ValueDeserializer<>() {
      @Override
      public Date deserialize(JsonParser p, DeserializationContext ctxt) throws JacksonException {
        if (p.currentToken() == JsonToken.VALUE_NUMBER_INT) {
          LocalDateTime wallTime = LocalDateTime.ofInstant(
            Instant.ofEpochMilli(p.getLongValue()), ZoneOffset.UTC);
          return Date.from(wallTime.atZone(DB_ZONE).toInstant());
        }
        if (p.currentToken() == JsonToken.VALUE_STRING) {
          return Date.from(Instant.parse(p.getString()));
        }
        return (Date) ctxt.handleUnexpectedToken(Date.class, p);
      }
    }))
    .build();

  private static final String TABLE_ITEM = "tb_item";
  private static final String TABLE_STOCK = "tb_item_stock";

  /** 逻辑删除标记, 与 {@code ItemController} 中软删除保持一致 */
  private static final int STATUS_DELETED = 3;

  @Autowired
  private RedisHandler redisHandler;
  @Autowired
  private Cache<Long, Optional<Item>> itemCache;
  @Autowired
  private Cache<Long, Optional<ItemStock>> stockCache;

  @Override
  public void accept(ChangeEvent<String, String> record) {
    try {
      String value = record.value();
      if (value == null) {
        return;
      }
      JsonNode root = MAPPER.readTree(value);
      // 兼容开启 schemas.enable 时外层包含 {"schema":..., "payload":...} 的包装结构
      JsonNode payload = root.has("payload") ? root.path("payload") : root;
      String table = payload.path("source").path("table").asString("");
      String op = payload.path("op").asString("");
      switch (table) {
        // c=新增, u=更新, r=初始快照读取
        case TABLE_ITEM -> {
          switch (op) {
            case "c", "u", "r" -> handleItemUpsert(payload.path("after"));
            case "d" -> handleItemDelete(payload.path("before"));
            default -> { /* 忽略其它操作 (如 tombstone/heartbeat) */ }
          }
        }
        case TABLE_STOCK -> {
          switch (op) {
            case "c", "u", "r" -> handleStockUpsert(payload.path("after"));
            case "d" -> handleStockDelete(payload.path("before"));
            default -> { /* 忽略其它操作 */ }
          }
        }
        default -> { /* 未监听的表, 忽略 */ }
      }
    } catch (Exception e) {
      log.error("处理 Debezium 变更事件失败, key={}", record.key(), e);
    }
  }

  private void handleItemUpsert(JsonNode after) {
    if (after == null || !after.isObject()) {
      return;
    }
    try {
      Item item = MAPPER.treeToValue(after, Item.class);
      if (item.getId() == null) {
        log.warn("忽略缺少 id 的商品 CDC 事件, after={}", after);
        return;
      }
      // 逻辑删除 (status=3) 按删除处理, 避免已删除商品继续留在缓存中被 findById 命中
      if (item.getStatus() != null && item.getStatus() == STATUS_DELETED) {
        deleteItemCache(item.getId());
        return;
      }
      // 与 Controller 的 Optional 空值占位缓存保持同一泛型
      itemCache.put(item.getId(), Optional.of(item));
      redisHandler.saveItem(item);
      log.debug("CDC 同步商品缓存, id={}, op=upsert", item.getId());
    } catch (Exception e) {
      log.error("同步商品缓存失败, after={}", after, e);
    }
  }

  private void handleItemDelete(JsonNode before) {
    if (before == null || !before.isObject()) {
      return;
    }
    long id = before.path("id").asLong();
    if (id == 0L) {
      return;
    }
    deleteItemCache(id);
  }

  private void deleteItemCache(long id) {
    itemCache.invalidate(id);
    redisHandler.deleteItemById(id);
    log.debug("CDC 删除商品缓存, id={}", id);
  }

  private void handleStockUpsert(JsonNode after) {
    if (after == null || !after.isObject()) {
      return;
    }
    try {
      ItemStock stock = MAPPER.treeToValue(after, ItemStock.class);
      if (stock.getId() == null) {
        log.warn("忽略缺少 item_id 的库存 CDC 事件, after={}", after);
        return;
      }
      stockCache.put(stock.getId(), Optional.of(stock));
      redisHandler.saveStock(stock);
      log.debug("CDC 同步库存缓存, id={}, op=upsert", stock.getId());
    } catch (Exception e) {
      log.error("同步库存缓存失败, after={}", after, e);
    }
  }

  private void handleStockDelete(JsonNode before) {
    if (before == null || !before.isObject()) {
      return;
    }
    // tb_item_stock 主键列为 item_id
    long id = before.path("item_id").asLong();
    if (id == 0L) {
      return;
    }
    stockCache.invalidate(id);
    redisHandler.deleteStockById(id);
    log.debug("CDC 删除库存缓存, id={}", id);
  }
}
