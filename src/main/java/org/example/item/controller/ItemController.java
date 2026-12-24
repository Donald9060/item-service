package org.example.item.controller;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.benmanes.caffeine.cache.Cache;
import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.example.item.pojo.PageDTO;
import org.example.item.service.IItemService;
import org.example.item.service.IItemStockService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@RestController
@RequestMapping("item")
public class ItemController {
  @Autowired
  private IItemService itemService;
  @Autowired
  private IItemStockService stockService;

  @Autowired
  private Cache<Long, Optional<Item>> itemCache;
  @Autowired
  private Cache<Long, Optional<ItemStock>> stockCache;

  @GetMapping("/{id}")
  public ResponseEntity<Item> findById(@PathVariable("id") Long id) {
    // Optional.empty 作为空值占位缓存, 不存在的 id 不会反复穿透到数据库
    Optional<Item> item = itemCache.get(id, key ->
      Optional.ofNullable(itemService.query()
        .ne("status", 3).eq("id", key)
        .one()));
    return item.map(ResponseEntity::ok)
      .orElseGet(() -> ResponseEntity.notFound().build());
  }

  @GetMapping("/stock/{id}")
  public ResponseEntity<ItemStock> findStockById(@PathVariable("id") Long id) {
    Optional<ItemStock> stock = stockCache.get(id,
      key -> Optional.ofNullable(stockService.getById(key)));
    return stock.map(ResponseEntity::ok)
      .orElseGet(() -> ResponseEntity.notFound().build());
  }

  @GetMapping("/list")
  public PageDTO queryItemPage(
    @RequestParam(value = "page", defaultValue = "1") Integer page,
    @RequestParam(value = "size", defaultValue = "5") Integer size) {
    // 钳制分页参数, 防止恶意大分页拖垮数据库
    int current = Math.max(1, page);
    int pageSize = Math.min(Math.max(1, size), 100);

    // 分页查询商品
    Page<Item> result = itemService.query()
      .ne("status", 3)
      .page(new Page<>(current, pageSize));

    List<Item> records = result.getRecords();

    // 批量查询库存, 避免逐条 N+1 查询
    List<Long> ids = records.stream().map(Item::getId).collect(Collectors.toList());
    Map<Long, ItemStock> stockMap = ids.isEmpty() ? Map.of() :
      stockService.listByIds(ids).stream()
        .collect(Collectors.toMap(ItemStock::getId, s -> s));

    // 组装库存与销量
    for (Item item : records) {
      ItemStock stock = stockMap.get(item.getId());
      if (stock != null) {
        item.setStock(stock.getStock());
        item.setSold(stock.getSold());
      }
    }

    // 封装返回
    return new PageDTO(result.getTotal(), records);
  }

  @PostMapping
  public ResponseEntity<Void> saveItem(@RequestBody Item item) {
    if (item.getName() == null || item.getName().isBlank()) {
      throw new ResponseStatusException(BAD_REQUEST, "商品名称不能为空");
    }
    if (item.getPrice() == null || item.getPrice() < 0) {
      throw new ResponseStatusException(BAD_REQUEST, "商品价格必须为非负整数 (分)");
    }
    if (item.getStock() == null || item.getStock() < 0) {
      throw new ResponseStatusException(BAD_REQUEST, "商品库存必须为非负整数");
    }
    if (item.getStatus() != null && item.getStatus() != 1 && item.getStatus() != 2) {
      throw new ResponseStatusException(BAD_REQUEST, "status 仅允许 1 (上架) 或 2 (下架)");
    }
    // 清理服务端托管字段, 避免客户端指定主键或时间戳
    item.setId(null);
    item.setCreateTime(null);
    item.setUpdateTime(null);
    itemService.saveItem(item);
    return ResponseEntity.ok().build();
  }

  @PutMapping
  public ResponseEntity<Void> updateItem(@RequestBody Item item) {
    if (item.getId() == null) {
      throw new ResponseStatusException(BAD_REQUEST, "商品 id 不能为空");
    }
    if (item.getName() != null && item.getName().isBlank()) {
      throw new ResponseStatusException(BAD_REQUEST, "商品名称不能为空");
    }
    if (item.getPrice() != null && item.getPrice() < 0) {
      throw new ResponseStatusException(BAD_REQUEST, "商品价格必须为非负整数 (分)");
    }
    // 清理只读/状态字段, 保证 MySQL ON UPDATE CURRENT_TIMESTAMP 生效且不绕过状态接口
    item.setCreateTime(null);
    item.setUpdateTime(null);
    item.setStatus(null);
    boolean updated = itemService.update(item,
      new LambdaUpdateWrapper<Item>().eq(Item::getId, item.getId()).ne(Item::getStatus, 3));
    return updated ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
  }

  @PutMapping("/stock")
  public ResponseEntity<Void> updateStock(@RequestBody ItemStock itemStock) {
    if (itemStock.getId() == null) {
      throw new ResponseStatusException(BAD_REQUEST, "商品 id 不能为空");
    }
    if (itemStock.getStock() != null && itemStock.getStock() < 0) {
      throw new ResponseStatusException(BAD_REQUEST, "库存必须为非负整数");
    }
    if (itemStock.getSold() != null && itemStock.getSold() < 0) {
      throw new ResponseStatusException(BAD_REQUEST, "销量必须为非负整数");
    }
    return stockService.updateById(itemStock) ? ResponseEntity.ok().build()
      : ResponseEntity.notFound().build();
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> deleteById(@PathVariable("id") Long id) {
    boolean updated = itemService.update().set("status", 3).eq("id", id).ne("status", 3).update();
    return updated ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
  }

  @PutMapping("/status/{id}/{status}")
  public ResponseEntity<Void> updateStatus(@PathVariable("id") Long id, @PathVariable("status") Integer status) {
    // 仅允许 1 -> 上架, 2 -> 下架; 排除已逻辑删除记录, 缓存由 CDC 监听 binlog 同步
    if (status == null || (status != 1 && status != 2)) {
      throw new ResponseStatusException(BAD_REQUEST, "status 仅允许 1 (上架) 或 2 (下架)");
    }
    boolean updated = itemService.update().set("status", status).eq("id", id).ne("status", 3).update();
    return updated ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
  }
}
