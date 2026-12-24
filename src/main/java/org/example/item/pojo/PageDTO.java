package org.example.item.pojo;

import java.util.List;

/** 分页结果, 序列化为 {"total":..,"list":[..]} */
public record PageDTO(Long total, List<Item> list) {
}
