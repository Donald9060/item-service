package org.example.item.cdc;

import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import io.debezium.engine.format.Json;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Debezium 嵌入式引擎配置, 取代原基于 canal-spring-boot-starter 的接入方式
 * <p>
 * 引擎随 Spring 容器启动, 在本进程内监听 MySQL binlog, 变更事件交给
 * {@link ItemCdcListener} 处理, 实现 JVM 缓存与 Redis 的同步
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(DebeziumProperties.class)
public class DebeziumConfig {
  /**
   * 运行 Debezium 引擎的线程池 (单线程守护线程), 容器关闭时一并关闭
   */
  @Bean(destroyMethod = "shutdown")
  public ExecutorService debeziumExecutor() {
    AtomicInteger counter = new AtomicInteger();
    ThreadFactory factory = r -> {
      Thread thread = new Thread(r, "debezium-engine-" + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
    return Executors.newSingleThreadExecutor(factory);
  }

  /**
   * Debezium 嵌入式引擎, 容器关闭时调用 {@code close()} 优雅停止, 持久化偏移量
   */
  @Bean(destroyMethod = "close")
  public DebeziumEngine<ChangeEvent<String, String>> debeziumEngine(
    DebeziumProperties props, ItemCdcListener listener, ExecutorService debeziumExecutor) throws IOException {
    // 确保偏移量与 schema 历史文件所在目录存在
    createParentDirs(props.getOffsetFile());
    createParentDirs(props.getSchemaHistoryFile());

    Properties config = new Properties();
    config.setProperty("name", "item-cdc");
    config.setProperty("connector.class", "io.debezium.connector.mysql.MySqlConnector");
    // 偏移量存储: 文件, 重启后从上次位置继续消费 binlog
    config.setProperty("offset.storage", "org.apache.kafka.connect.storage.FileOffsetBackingStore");
    config.setProperty("offset.storage.file.filename", props.getOffsetFile());
    // schema 历史存储: 文件
    config.setProperty("schema.history.internal", "io.debezium.storage.file.history.FileSchemaHistory");
    config.setProperty("schema.history.internal.file.filename", props.getSchemaHistoryFile());
    // 数据库连接
    config.setProperty("database.hostname", props.getHost());
    config.setProperty("database.port", String.valueOf(props.getPort()));
    config.setProperty("database.user", props.getUser());
    config.setProperty("database.password", props.getPassword());
    config.setProperty("database.server.id", String.valueOf(props.getServerId()));
    // topic 前缀, 嵌入式模式下仅用于命名, 实际不发送到 Kafka
    config.setProperty("topic.prefix", props.getTopicPrefix());
    config.setProperty("database.include.list", props.getDbInclude());
    config.setProperty("table.include.list", props.getTableInclude());
    // 不做数据快照 (RedisHandler 启动时已预热), 仅监听后续变更, 与原 Canal 行为一致
    config.setProperty("snapshot.mode", props.getSnapshotMode());
    // 关闭 Kafka Connect 的 schema/payload 外层包装, 直接输出扁平 JSON 减少序列化开销
    config.setProperty("converter.schemas.enable", "false");

    DebeziumEngine<ChangeEvent<String, String>> engine = DebeziumEngine.create(Json.class)
      .using(config)
      .notifying(listener)
      // 引擎停止 (含异常终止, 如 binlog 被 purge, 连接被拒) 时回调
      // 此时 JVM/Redis 缓存将不再同步, 必须暴露出来而不是静默失败
      .using((success, message, error) -> {
        if (error != null) {
          log.error("Debezium 引擎异常终止, 缓存同步已停止, message={}", message, error);
        } else {
          log.info("Debezium 引擎已停止, message={}", message);
        }
      })
      .build();

    // 引擎异步运行, 关闭时由 Spring 调用 close()
    // 注意: 引擎在 RedisHandler 缓存预热完成后才会启动 -- ItemCdcListener 依赖
    // RedisHandler, 而本 Bean 的创建又晚于 listener, Spring 按依赖顺序保证预热先行
    debeziumExecutor.execute(engine);
    return engine;
  }

  private void createParentDirs(String filePath) throws IOException {
    if (filePath == null || filePath.isBlank()) {
      return;
    }
    Path parent = Path.of(filePath).getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
  }
}
