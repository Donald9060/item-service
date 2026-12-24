-- ============================================================
-- item-service 数据库初始化脚本
--   对应实体: org.example.item.pojo.Item     -> tb_item
--            org.example.item.pojo.ItemStock -> tb_item_stock
--   对应配置: application.yml 中 jdbc:mysql://127.0.0.1:3306/db
-- ============================================================
--
-- CDC (Debezium) 前置条件 (见 README 4.3 节):
--   1. MySQL 开启 binlog: binlog_format=ROW, binlog_row_image=FULL
--   2. 连接账号 (root) 需具备 REPLICATION SLAVE, REPLICATION CLIENT 权限
--   3. application.yml 中 debezium.server-id=8081, 需在所有 binlog 订阅者中唯一
--
-- 注意:
--   - tb_item_stock 的主键列名为 item_id (不是 id), 与 ItemStock 上的
--     @TableId(value="item_id", type=INPUT) 及 Debezium 的 @JsonAlias("item_id") 对应
--   - tb_item.price 以分 (cents) 为单位存储为 BIGINT, 与 Item.price(Long) 一致
--   - status: 1-正常, 2-下架, 3-逻辑删除; 读取查询与 Redis 预热均过滤 status=3
--   - Item.stock / Item.sold 为 @TableField(exist=false), 非真实列
--     列表接口由 tb_item_stock 组装, 故不在此表中
-- ============================================================

CREATE DATABASE IF NOT EXISTS `db` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE `db`;

-- ------------------------------------------------------------
-- 商品表
-- ------------------------------------------------------------
DROP TABLE IF EXISTS `tb_item`;
CREATE TABLE `tb_item` (
  `id`          BIGINT       NOT NULL AUTO_INCREMENT  COMMENT '商品 id',
  `name`        VARCHAR(256)          DEFAULT NULL    COMMENT '商品名称',
  `title`       VARCHAR(512)          DEFAULT NULL    COMMENT '商品标题',
  `price`       BIGINT                DEFAULT NULL    COMMENT '商品价格 (分)',
  `image`       VARCHAR(512)          DEFAULT NULL    COMMENT '商品图片',
  `category`    VARCHAR(64)           DEFAULT NULL    COMMENT '类目名称',
  `brand`       VARCHAR(128)          DEFAULT NULL    COMMENT '品牌名称',
  `spec`        VARCHAR(512)          DEFAULT NULL    COMMENT '商品规格',
  -- NOT NULL DEFAULT 1: 避免 status 为 NULL 时被 "status <> 3" 过滤导致商品查不到
  `status`      INT          NOT NULL DEFAULT 1       COMMENT '商品状态 1-正常, 2-下架, 3-逻辑删除',
  `create_time` DATETIME              DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` DATETIME              DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品表';

-- ------------------------------------------------------------
-- 商品库存表 (主键 item_id 与 tb_item.id 共享, 非 auto_increment)
-- ------------------------------------------------------------
DROP TABLE IF EXISTS `tb_item_stock`;
CREATE TABLE `tb_item_stock` (
  `item_id` BIGINT      NOT NULL COMMENT '商品 id',
  `stock`   INT         NOT NULL DEFAULT 0 COMMENT '库存',
  `sold`    INT         NOT NULL DEFAULT 0 COMMENT '销量',
  PRIMARY KEY (`item_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品库存表';

-- ------------------------------------------------------------
-- 示例数据 (id=10001 与 README 中的示例商品 /api/item/10001 一致)
-- ------------------------------------------------------------
INSERT INTO `tb_item` (`id`, `name`, `title`, `price`, `image`, `category`, `brand`, `spec`, `status`, `create_time`, `update_time`) VALUES
(10001, 'SALSA AIR', 'RIMOWA 21 寸托运箱拉杆箱 SALSA AIR 系列果绿色 820.70.36.4', 17900, 'https://m.360buyimg.com/mobilecms/s720x720_jfs/t6934/364/1195375010/84676/e9f2c55f/597ece38N0ddcbc77.jpg!q70.jpg.webp', '拉杆箱', 'RIMOWA', '', 1, '2019-05-01 00:00:00', '2019-05-01 00:00:00'),
(10002, 'Original', 'RIMOWA Original 经典铝镁合金 26 寸托运箱', 49900, '', '拉杆箱', 'RIMOWA', '{"尺寸":"26 寸","颜色":"黑色"}', 1, '2019-05-02 00:00:00', '2019-05-02 00:00:00'),
(10003, 'C-Lite', 'RIMOWA C-Lite 轻量聚碳酸酯 28 寸托运箱', 59900, '', '拉杆箱', 'RIMOWA', '{"尺寸":"28 寸","颜色":"白色"}', 1, '2019-05-03 00:00:00', '2019-05-03 00:00:00'),
(10004, 'Bee5', 'Bugaboo Bee5 轻便儿童推车', 459900, '', '婴儿推车', 'Bugaboo', '{"颜色":"蓝色"}', 1, '2019-05-04 00:00:00', '2019-05-04 00:00:00'),
(10005, '旅行背包', '新秀丽 Samsonite 40L 大容量旅行背包', 12900, '', '背包', 'Samsonite', '{"容量":"40L"}', 1, '2019-05-05 00:00:00', '2019-05-05 00:00:00'),
(10006, '登机箱', '外交官 20 寸铝框万向轮登机箱', 39900, '', '拉杆箱', '外交官', '{"尺寸":"20 寸"}', 1, '2019-05-06 00:00:00', '2019-05-06 00:00:00'),
(10007, '洗漱包', '无印良品 MUJI 挂式洗漱包', 9800, '', '收纳', '无印良品', '', 1, '2019-05-07 00:00:00', '2019-05-07 00:00:00'),
(10008, '颈枕', '无印良品 MUJI 记忆棉旅行颈枕', 8500, '', '旅行配件', '无印良品', '{"颜色":"米色"}', 1, '2019-05-08 00:00:00', '2019-05-08 00:00:00'),
(10009, '行李牌', 'TUMI 真皮行李牌', 3500, '', '旅行配件', 'TUMI', '', 2, '2019-05-09 00:00:00', '2019-05-09 00:00:00'),
(10010, '收纳袋', 'Echo 旅行收纳袋六件套', 6900, '', '收纳', 'Echo', '{"件数":"6"}', 1, '2019-05-10 00:00:00', '2019-05-10 00:00:00');

-- 显式插入 10001~10010 后, 将自增起始值拨到 10011, 后续 POST /item 从 10011 开始
ALTER TABLE `tb_item` AUTO_INCREMENT = 10011;

INSERT INTO `tb_item_stock` (`item_id`, `stock`, `sold`) VALUES
(10001, 2999, 31290),
(10002, 1500, 8421),
(10003, 800, 5230),
(10004, 120, 460),
(10005, 3000, 18750),
(10006, 2200, 9650),
(10007, 5000, 21030),
(10008, 4300, 15600),
(10009, 400, 3210),
(10010, 1800, 7420);
