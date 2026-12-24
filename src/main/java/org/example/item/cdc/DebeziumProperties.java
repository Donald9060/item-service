package org.example.item.cdc;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Debezium 嵌入式引擎配置
 * 对应 application.yml 中 {@code debezium} 前缀的配置项
 */
@Data
@ConfigurationProperties(prefix = "debezium")
public class DebeziumProperties {
  private String host;
  private Integer port = 3306;
  private String user;
  private String password;
  /**
   * MySQL 复制 server-id, 需在所有 binlog 订阅者中唯一
   */
  private Long serverId;
  /**
   * 主题前缀, 嵌入式模式下仅用于命名, 不会真正发送到 Kafka
   */
  private String topicPrefix;
  /**
   * 监听的数据库, 例如 db
   */
  private String dbInclude;
  /**
   * 监听的表, 例如 db.tb_item
   */
  private String tableInclude;
  /**
   * 偏移量 (offset) 文件路径, 重启后从上次位置继续消费 binlog
   */
  private String offsetFile;
  /**
   * schema 历史文件路径
   */
  private String schemaHistoryFile;
  /**
   * 快照模式, 默认 no_data: 不做数据快照, 仅监听后续变更 (与原 Canal 行为一致)
   */
  private String snapshotMode = "no_data";
}
