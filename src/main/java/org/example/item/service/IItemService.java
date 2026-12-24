package org.example.item.service;

import com.baomidou.mybatisplus.spring.service.IService;
import org.example.item.pojo.Item;

public interface IItemService extends IService<Item> {
  void saveItem(Item item);
}
