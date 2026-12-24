package org.example.item.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.example.item.mapper.ItemStockMapper;
import org.example.item.pojo.ItemStock;
import org.example.item.service.IItemStockService;
import org.springframework.stereotype.Service;

@Service
public class ItemStockService extends ServiceImpl<ItemStockMapper, ItemStock> implements IItemStockService {
}
