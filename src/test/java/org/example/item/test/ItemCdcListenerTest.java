package org.example.item.test;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.debezium.engine.ChangeEvent;
import org.example.item.cdc.ItemCdcListener;
import org.example.item.config.RedisHandler;
import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ItemCdcListener 的纯单元测试: 不依赖 MySQL/Redis
 * 直接构造 Debezium 风格的 JSON 事件验证解析与缓存同步逻辑
 */
class ItemCdcListenerTest {

  private Cache<Long, Optional<Item>> itemCache;
  private Cache<Long, Optional<ItemStock>> stockCache;
  private RedisHandler redisHandler;
  private ItemCdcListener listener;

  @BeforeEach
  void setUp() {
    itemCache = Caffeine.newBuilder().build();
    stockCache = Caffeine.newBuilder().build();
    redisHandler = Mockito.mock(RedisHandler.class);
    listener = new ItemCdcListener();
    ReflectionTestUtils.setField(listener, "redisHandler", redisHandler);
    ReflectionTestUtils.setField(listener, "itemCache", itemCache);
    ReflectionTestUtils.setField(listener, "stockCache", stockCache);
  }

  @SuppressWarnings("unchecked")
  private ChangeEvent<String, String> event(String value) {
    ChangeEvent<String, String> e = Mockito.mock(ChangeEvent.class);
    when(e.value()).thenReturn(value);
    return e;
  }

  @Test
  void upsertItemWritesBothCaches() {
    listener.accept(event("""
      {"op":"u","source":{"table":"tb_item","db":"db"},
       "after":{"id":10001,"name":"SALSA AIR","price":17900,"status":1,
                 "create_time":1556668800000,"update_time":1556668800000}}"""));

    Optional<Item> cached = itemCache.getIfPresent(10001L);
    assertNotNull(cached);
    assertTrue(cached.isPresent());
    assertEquals("SALSA AIR", cached.get().getName());
    assertEquals(17900L, cached.get().getPrice());
    // MySQL DATETIME '2019-05-01 00:00:00' 按 Asia/Shanghai 还原为 2019-04-30T16:00:00Z
    assertNotNull(cached.get().getCreateTime());
    assertEquals(1556640000000L, cached.get().getCreateTime().getTime());
    verify(redisHandler).saveItem(any(Item.class));
  }

  @Test
  void logicallyDeletedItemInvalidatesCaches() {
    itemCache.put(9L, Optional.of(new Item()));

    listener.accept(event("""
      {"op":"u","source":{"table":"tb_item","db":"db"},
       "after":{"id":9,"name":"x","status":3}}"""));

    assertNull(itemCache.getIfPresent(9L));
    verify(redisHandler).deleteItemById(9L);
  }

  @Test
  void deleteItemEventInvalidatesCaches() {
    itemCache.put(7L, Optional.of(new Item()));

    listener.accept(event("""
      {"op":"d","source":{"table":"tb_item","db":"db"},
       "before":{"id":7,"name":"x","status":1},"after":null}"""));

    assertNull(itemCache.getIfPresent(7L));
    verify(redisHandler).deleteItemById(7L);
  }

  @Test
  void upsertStockMapsSnakeCaseItemId() {
    listener.accept(event("""
      {"op":"c","source":{"table":"tb_item_stock","db":"db"},
       "after":{"item_id":10001,"stock":2999,"sold":31290}}"""));

    Optional<ItemStock> cached = stockCache.getIfPresent(10001L);
    assertNotNull(cached);
    assertTrue(cached.isPresent());
    assertEquals(10001L, cached.get().getId());
    assertEquals(2999, cached.get().getStock());
    assertEquals(31290, cached.get().getSold());
    verify(redisHandler).saveStock(any(ItemStock.class));
  }

  @Test
  void deleteStockEventInvalidatesCaches() {
    stockCache.put(5L, Optional.of(new ItemStock()));

    listener.accept(event("""
      {"op":"d","source":{"table":"tb_item_stock","db":"db"},
       "before":{"item_id":5,"stock":1,"sold":1},"after":null}"""));

    assertNull(stockCache.getIfPresent(5L));
    verify(redisHandler).deleteStockById(5L);
  }

  @Test
  void tombstoneEventIsIgnored() {
    listener.accept(event(null));

    assertEquals(0, itemCache.estimatedSize());
    assertEquals(0, stockCache.estimatedSize());
    verifyNoInteractions(redisHandler);
  }

  @Test
  void unrelatedTableIsIgnored() {
    listener.accept(event("""
      {"op":"c","source":{"table":"tb_user","db":"db"},
       "after":{"id":1,"name":"x"}}"""));

    assertEquals(0, itemCache.estimatedSize());
    verifyNoInteractions(redisHandler);
  }

  @Test
  void wrappedPayloadEnvelopeIsSupported() {
    listener.accept(event("""
      {"schema":{"type":"struct"},
       "payload":{"op":"c","source":{"table":"tb_item","db":"db"},
                  "after":{"id":10002,"name":"Original","price":49900,"status":1}}}"""));

    Optional<Item> cached = itemCache.getIfPresent(10002L);
    assertNotNull(cached);
    assertTrue(cached.isPresent());
    assertEquals("Original", cached.get().getName());
    verify(redisHandler).saveItem(any(Item.class));
  }

  @Test
  void missingIdIsIgnored() {
    listener.accept(event("""
      {"op":"u","source":{"table":"tb_item","db":"db"},
       "after":{"name":"NoId","status":1}}"""));
    listener.accept(event("""
      {"op":"u","source":{"table":"tb_item_stock","db":"db"},
       "after":{"stock":10,"sold":1}}"""));

    assertEquals(0, itemCache.estimatedSize());
    assertEquals(0, stockCache.estimatedSize());
    verifyNoInteractions(redisHandler);
  }
}
