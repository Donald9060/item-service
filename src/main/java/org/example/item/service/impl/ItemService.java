package org.example.item.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.example.item.mapper.ItemMapper;
import org.example.item.pojo.Item;
import org.example.item.pojo.ItemStock;
import org.example.item.service.IItemService;
import org.example.item.service.IItemStockService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ItemService extends ServiceImpl<ItemMapper, Item> implements IItemService {
  /** 商品状态: 1 -> 正常 (上架) */
  private static final int STATUS_NORMAL = 1;

  @Autowired
  private IItemStockService stockService;

  @Override
  @Transactional
  public void saveItem(Item item) {
    // 未指定状态时默认上架, 配合表中 status NOT NULL DEFAULT 1 兜底
    // 避免 status 为 NULL 时被 "status <> 3" 过滤导致商品查不到
    if (item.getStatus() == null) {
      item.setStatus(STATUS_NORMAL);
    }
    // 新增商品
    save(item);
    // 新增库存
    ItemStock stock = new ItemStock();
    stock.setId(item.getId());
    stock.setStock(item.getStock());
    stockService.save(stock);
  }
}
