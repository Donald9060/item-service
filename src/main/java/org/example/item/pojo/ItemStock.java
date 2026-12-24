package org.example.item.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Data;

@Data
@TableName("tb_item_stock")
public class ItemStock {
  // @JsonAlias: Debezium 以列名 item_id 输出, 反序列化时映射到 id; 序列化仍用 id, 与预热写入保持一致
  @TableId(type = IdType.INPUT, value = "item_id")
  @JsonAlias("item_id")
  private Long id; // 商品 id
  private Integer stock; // 商品库存
  private Integer sold; // 商品销量
}
