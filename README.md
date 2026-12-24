# 多级缓存

**传统缓存的问题**

传统的缓存策略一般是请求到达 Tomcat 后，先查询 Redis，如果未命中则查询数据库，存在下面的问题：

- 请求要经过 Tomcat 处理，Tomcat 的性能成为整个系统的瓶颈
- Redis 缓存失效时，会对数据库产生冲击

**多级缓存方案**

多级缓存就是充分利用请求处理的每个环节，分别添加缓存，减轻 Tomcat 压力，提升服务性能：

- 浏览器访问静态资源时，优先读取浏览器本地缓存
- 访问非静态资源（ajax 查询数据）时，访问服务端
- 请求到达 Nginx 后，优先读取 Nginx 本地缓存
- 如果 Nginx 本地缓存未命中，则去直接查询 Redis（不经过 Tomcat）
- 如果 Redis 查询未命中，则查询 Tomcat
- 请求进入 Tomcat 后，优先查询 JVM 进程缓存
- 如果 JVM 进程缓存未命中，则查询数据库

在多级缓存架构中，Nginx 内部需要编写本地缓存查询，Redis 查询，Tomcat 查询的业务逻辑，因此这样的 Nginx 服务不再是一个 **反向代理服务器**，而是一个编写 **业务** 的 Web 服务器了

- 因此这样的业务 Nginx 服务也需要搭建集群来提高并发，再由专门的 Nginx 服务来做反向代理
- 另外，我们的 Tomcat 服务将来也会部署为集群模式

可见，多级缓存的关键有两个：

- 一个是在 Nginx 中编写业务，实现 Nginx 本地缓存，Redis，Tomcat 的查询
- 另一个就是在 Tomcat 中实现 JVM 进程缓存

其中 Nginx 编程则会用到 `OpenResty` 框架结合 `Lua` 这样的语言

## 1. JVM 进程缓存

### 1.1 初识 Caffeine

**本地进程缓存**

缓存在日常开发中起到至关重要的作用，由于是存储在内存中，数据的读取速度是非常快的，能大量减少对数据库的访问，减少数据库的压力。我们把缓存分为两类：

- 分布式缓存，例如 Redis：
  - 优点：存储容量更大、可靠性更好、可以在集群间共享
  - 缺点：访问缓存有网络开销
  - 场景：缓存数据量较大、可靠性要求较高、需要在集群间共享
- 进程本地缓存，例如 HashMap，GuavaCache：
  - 优点：读取本地内存，没有网络开销，速度更快
  - 缺点：存储容量有限、可靠性较低、无法共享
  - 场景：性能要求较高，缓存数据量较小

**Caffeine** 是一个基于 Java 开发的，提供了近乎最佳命中率的高性能的本地缓存库。Spring Boot 在检测到 Caffeine 时会用它作为缓存实现，详见 [Caffeine 官方文档](https://github.com/ben-manes/caffeine)

**Caffeine 示例**

可以通过 item-service 项目中的单元测试 `org.example.item.test.CaffeineTest` 来学习 Caffeine 的使用：

```java
@Test
void testBasicOps() {
  // 构建 cache 对象
  Cache<String, String> cache = Caffeine.newBuilder().build();

  // 存数据
  cache.put("name", "张三");

  // 取数据
  String name = cache.getIfPresent("name");
  assertEquals("张三", name);

  /*
   * 取数据, 包含两个参数:
   *  参数一: 缓存的 key
   *  参数二: Lambda 表达式, 表达式参数就是缓存的 key, 方法体是查询数据库的逻辑
   * 优先根据 key 查询 JVM 缓存, 如果未命中, 则执行参数二的 Lambda 表达式
   */
  String defaultName = cache.get("defaultName", key -> {
    // 根据 key 去数据库查询数据
    return "李四";
  });
  assertEquals("李四", defaultName);
}
```

Caffeine 提供了三种缓存驱逐策略：

- **基于容量**：设置缓存的数量上限

```java
// 创建缓存对象
Cache<String, String> cache = Caffeine.newBuilder()
  .maximumSize(1) // 设置缓存大小上限为 1
  .build();
```

- **基于时间**：设置缓存的有效时间

```java
// 创建缓存对象
Cache<String, String> cache = Caffeine.newBuilder()
  // 设置缓存有效期为 10 秒, 从最后一次写入开始计时
  .expireAfterWrite(Duration.ofSeconds(10))
  .build();
```

- **基于引用**：设置缓存为软引用或弱引用，利用 GC 来回收缓存数据。性能较差，不建议使用

> **注意**：在默认情况下，当一个缓存元素过期的时候，Caffeine 不会自动立即将其清理和驱逐。而是在一次读或写操作后，或者在空闲时间完成对失效数据的驱逐

### 1.2 实现进程缓存

利用 Caffeine 实现下列需求：

- 给根据 id 查询商品的业务添加缓存，缓存未命中时查询数据库
- 给根据 id 查询商品库存的业务添加缓存，缓存未命中时查询数据库
- 缓存初始大小为 100
- 缓存上限为 10000
- 设置兜底过期时间：商品 30 分钟，库存 10 分钟

**实现**

定义两个 Caffeine 的缓存对象，分别保存商品，库存的缓存数据。在 item-service 的 `org.example.item.config` 包下定义 `CaffeineConfig` 类

```java
@Configuration
public class CaffeineConfig {
  @Bean
  public Cache<Long, Optional<Item>> itemCache() {
    return Caffeine.newBuilder()
      .initialCapacity(100)
      .maximumSize(10_000)
      // 兜底过期时间: 缓存一致性以 CDC 同步为主通道 (见 3.8 节)
      // 引擎异常停止时数据最多陈旧 30 分钟
      .expireAfterWrite(Duration.ofMinutes(30))
      .build();
  }

  @Bean
  public Cache<Long, Optional<ItemStock>> stockCache() {
    return Caffeine.newBuilder()
      .initialCapacity(100)
      .maximumSize(10_000)
      // 库存对陈旧更敏感, 兜底过期时间更短
      .expireAfterWrite(Duration.ofMinutes(10))
      .build();
  }
}
```

- 修改 item-service 中的 `org.example.item.controller` 包下的 ItemController 类，添加缓存逻辑

```java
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

  // ...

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
}
```

## 2. Lua 语法入门

### 2.1 初识 Lua

Lua 是一种轻量小巧的脚本语言，用标准 C 语言编写并以源代码形式开放，其设计目的是为了嵌入应用程序中，从而为应用程序提供灵活的扩展和定制功能

### 2.2 变量和循环

- 数据类型

| 数据类型 | 描述 |
| --- | --------------------------------------------------------------------------------------------------------------------------------- |
| nil | 这个最简单，只有值 nil 属于该类，表示一个无效值（在条件表达式中相当于 false） |
| boolean | 包含两个值：false 和 true |
| number | 表示双精度类型的实浮点数 |
| string | 字符串由一对双引号或单引号来表示 |
| function | 由 C 或 Lua 编写的函数 |
| table | Lua 中的表（table）其实是一个“关联数组”（associative arrays），数组的索引可以是数字，字符串或表类型。在 Lua 里，table 的创建是通过“构造表达式”来完成，最简单构造表达式是 `{}`，用来创建一个空表 |

可以利用 type 函数测试给定变量或者值的类型：

```lua
-- 测试字符串字面量的类型
print(type("Hello World")) -- 输出: string
```

- 变量

Lua 声明变量的时候无需指定数据类型，而是用 local 来声明变量为局部变量

```lua
-- 声明字符串, 可以用单引号或双引号
local str = 'hello'
-- 字符串拼接可以使用 ..
local str2 = 'hello' .. 'world'
-- 声明数字
local num = 1
-- 声明布尔类型
local flag = true
-- 声明数组 key 为索引的 table
local arr = {'java', 'python', 'lua'}
-- 声明 table, 类似 java 的 map
local map = {name='Jack', age=18}
```

访问 table：

```lua
-- 访问数组, lua 数组的角标从 1 开始
print(arr[1])
-- 访问 table
print(map['name'])
print(map.name)
```

- 循环

数组，table 都可以利用 for 循环来遍历：

```lua
-- 遍历数组
-- 声明数组 key 为索引的 table
local arr = {'java', 'python', 'lua'}
-- 遍历数组
for index,value in ipairs(arr) do
  print(index, value)
end

-- 遍历 table
-- 声明 map, 也就是 table
local map = {name='Jack', age=21}
-- 遍历 table
for key,value in pairs(map) do
  print(key, value)
end
```

### 2.3 函数与条件控制

- 函数

```lua
function 函数名(argument1, argument2, ...)
  -- 函数体
  return 返回值
end
```

例如，定义一个函数，用来打印数组

```lua
-- 定义一个函数, 用来打印数组
function printArr(arr)
  for index, value in ipairs(arr) do
    print(value)
  end
end
```

- 条件控制

类似 Java 的条件控制，例如 if，else 语法：

```lua
if(布尔表达式)
then
  --[[ 布尔表达式为 true 时执行该语句块 ]]
else
  --[[ 布尔表达式为 false 时执行该语句块 ]]
end
```

与 java 不同，布尔表达式中的逻辑运算是基于英文单词：

```lua
-- 逻辑与
print(true and true) -- 输出: true
-- 逻辑或
print(true or false) -- 输出: true
-- 逻辑非
print(not true) -- 输出: false
```

**案例**

自定义一个函数，可以打印 table，当参数为 nil 时，打印错误信息

```lua
function printTable(tbl)
  if not tbl then
    print('table 不能为空!')
    return
  end
  for key, value in pairs(tbl) do
    print(key, value)
  end
end
```

## 3. 多级缓存

### 3.1 初识 OpenResty

OpenResty 是一个基于 Nginx 的高性能 Web 平台，用于方便地搭建能够处理超高并发，扩展性极高的动态 Web 应用，Web 服务和动态网关。具备下列特点：

- 具备 Nginx 的完整功能
- 基于 Lua 语言进行扩展，集成了大量精良的 Lua 库，第三方模块
- 允许使用 Lua **自定义业务逻辑**，**自定义库**

**安装 OpenResty**

- 启动

```bash
mkdir -p /opt/openresty/conf /opt/openresty/lua /opt/openresty/lualib

# 预创建单文件挂载目标, 避免 Docker 自动建为目录 (启动前需向 nginx.conf 写入完整配置)
touch /opt/openresty/conf/nginx.conf /opt/openresty/lualib/common.lua

docker run -d --name openresty \
  -p 8081:80 \
  -v /opt/openresty/conf/nginx.conf:/usr/local/openresty/nginx/conf/nginx.conf \
  -v /opt/openresty/lua:/usr/local/openresty/nginx/lua \
  -v /opt/openresty/lualib/common.lua:/usr/local/openresty/lualib/common.lua \
  openresty/openresty:1.29.2.5-bookworm-fat
```

> **注意**：
> - 官方镜像的主配置是 `/usr/local/openresty/nginx/conf/nginx.conf`，这里只挂载该文件，避免覆盖镜像自带的 `mime.types` 等文件；宿主机 `conf/nginx.conf` 需要是完整的 nginx 配置（包含 `http` 与 `server` 块）
> - `content_by_lua_file` 的相对路径以 nginx prefix 为基准，因此 `lua/item.lua` 对应容器内 `/usr/local/openresty/nginx/lua/item.lua`
> - `common.lua` 单独挂载到 `/usr/local/openresty/lualib/common.lua`，不要整体覆盖 `lualib`（里面有 `resty.redis`，`cjson` 等内置库）
> - 修改宿主机文件后执行 `docker exec openresty openresty -s reload`
> - 上面是独立虚拟机单节点示例（集群部署时再启动一个映射 `8082:80` 的容器）；若与本机 `item-service`（默认 8081 端口）同机联调，请将宿主机映射端口改为未占用端口（如 `-p 8091:80`）

### 3.2 OpenResty 快速入门

- Windows 上的 Nginx 用来做反向代理服务，将前端的查询商品的 ajax 请求代理到 OpenResty 集群
- OpenResty 集群用来编写多级缓存业务

#### 3.2.1 反向代理流程

商品详情页面目前展示的是假数据，在浏览器的控制台可以看到查询商品信息的请求：

```text
http://localhost/api/item/10001
```

请求地址是 localhost，端口是 80，就被 Windows 上安装的 Nginx 服务给接收到了。然后代理给了 OpenResty 集群：

> 说明：本节沿用课程中的商品详情页示例；本仓库的静态页是商品管理页面，请求的是 `/item/list` 等接口，并不存在 `/api/item/10001` 这个详情页

```conf
# OpenResty 集群, 在虚拟机中, 实现多级缓存业务
upstream nginx-cluster {
  server 192.168.150.101:8081;
  server 192.168.150.101:8082;
}

server {
  listen        80;
  server_name   localhost;

  location /api {
    proxy_pass http://nginx-cluster;
  }
}
```

在 OpenResty 中接收这个请求，并返回一段商品的假数据

#### 3.2.2 OpenResty 监听请求

在宿主机 `/opt/openresty/conf/nginx.conf` 的 http 下面，添加对 OpenResty 的 Lua 模块的加载：

```conf
# lua 模块
lua_package_path "/usr/local/openresty/lualib/?.lua;;";
# c 模块
lua_package_cpath "/usr/local/openresty/lualib/?.so;;";
```

在同一个配置文件的 server 下面，添加对 `/api/item` 这个路径的监听：

```conf
location /api/item {
  # 默认的响应类型
  default_type application/json;
  # 响应结果由 lua/item.lua 文件来决定
  content_by_lua_file lua/item.lua;
}
```

#### 3.2.3 编写 item.lua

- 在宿主机 `/opt/openresty/lua` 目录下新建文件 `item.lua`
- 容器内对应路径为 `/usr/local/openresty/nginx/lua/item.lua`

```lua
ngx.say('{"id":10001,"name":"SALSA AIR","title":"RIMOWA 21 寸托运箱拉杆箱 SALSA AIR 系列果绿色 820.70.36.4","price":17900,"image":"https://m.360buyimg.com/mobilecms/s720x720_jfs/t6934/364/1195375010/84676/e9f2c55f/597ece38N0ddcbc77.jpg!q70.jpg.webp","category":"拉杆箱","brand":"RIMOWA","spec":"","status":1,"createTime":"2019-04-30T16:00:00.000+00:00","updateTime":"2019-04-30T16:00:00.000+00:00","stock":2999,"sold":31290}')
```

- 重新加载配置

```bash
docker exec openresty openresty -s reload
```

### 3.3 请求参数处理

#### 3.3.1 获取请求参数

OpenResty 提供了各种 API 用来获取不同类型的请求参数：

- 路径占位符，`item/1001`

```conf
# 正则表达匹配
location ~ /item/(\d+) {
  content_by_lua_file lua/item.lua;
}
```

匹配到的参数会存入 ngx.var 数组中，可以用角标获取

```lua
local id = ngx.var[1]
```

- 请求头，`id: 1001`

```lua
-- 获取请求头, 返回值是 table 类型
local headers = ngx.req.get_headers()
```

- Get 请求参数，`?id=1001`

```lua
-- 获取 GET 请求参数, 返回值是 table 类型
local getParams = ngx.req.get_uri_args()
```

- Post 表单参数，`id = 1001`

```lua
-- 获取请求体
ngx.req.read_body()
-- 获取 POST 表单参数, 返回值是 table 类型
local postParams = ngx.req.get_post_args()
```

- JSON 参数，`{"id": 1001}`

```lua
-- 读取请求体
ngx.req.read_body()
-- 获取 body 中的 json 参数, 返回值是 string 类型
local jsonBody = ngx.req.get_body_data()
```

#### 3.3.2 获取参数并返回

在查询商品信息的请求中，通过路径占位符的方式，传递了商品 id 到后台：

```text
http://localhost/api/item/10001
```

- 获取商品 ID

```conf
location ~ /api/item/(\d+) {
  # 默认的响应类型
  default_type application/json;
  # 响应结果由 lua/item.lua 文件来决定
  content_by_lua_file lua/item.lua;
}
```

- 拼接 ID 并返回

```lua
-- 获取商品 id
local id = ngx.var[1]
-- 拼接并返回
ngx.say('{"id":' .. id .. ',"name":"SALSA AIR","title":"RIMOWA 21 寸托运箱拉杆箱 SALSA AIR 系列果绿色 820.70.36.4","price":17900,"image":"https://m.360buyimg.com/mobilecms/s720x720_jfs/t6934/364/1195375010/84676/e9f2c55f/597ece38N0ddcbc77.jpg!q70.jpg.webp","category":"拉杆箱","brand":"RIMOWA","spec":"","status":1,"createTime":"2019-04-30T16:00:00.000+00:00","updateTime":"2019-04-30T16:00:00.000+00:00","stock":2999,"sold":31290}')
```

- 重新加载

```bash
docker exec openresty openresty -s reload
```

### 3.4 查询 Tomcat

**案例**

获取请求路径中的商品 id 信息，根据 id 向 Tomcat 查询商品信息

这里要修改 item.lua，满足下面的需求：

- 获取请求参数中的 id
- 根据 id 向 Tomcat 服务发送请求，查询商品信息
- 根据 id 向 Tomcat 服务发送请求，查询库存信息
- 组装商品信息，库存信息，序列化为 JSON 格式并返回

#### 3.4.1 发送 http 请求的 API

Nginx 提供了内部 API 用以发送 http 请求：

```lua
local resp = ngx.location.capture("/path", {
  method = ngx.HTTP_GET, -- 请求方式
  args = {a=1,b=2}, -- get 方式传参数
  body = "c=3&d=4" -- post 方式传参数
})
```

返回的响应内容包括：

- resp.status：响应状态码
- resp.header：响应头，是一个 table
- resp.body：响应体，就是响应数据

> **注意**：这里的 path 是路径，并不包含 IP 和端口。这个请求会被 Nginx 内部的 server 监听并处理

但是我们希望这个请求发送到 Tomcat 服务器，所以还需要在同一个 server 中编写一个 location 来对这个路径做反向代理：

```conf
location /path {
  # 这里是 windows 电脑的 IP 和 Java 服务端口, 需要确保 windows 防火墙处于关闭状态
  proxy_pass http://192.168.150.1:8081;
}
```

#### 3.4.2 封装 http 工具

- 添加反向代理，到 windows 的 Java 服务

因为 `item-service` 中的接口都是 `/item` 开头，所以我们监听 `/item` 路径，代理到 windows 上的 tomcat 服务

修改宿主机 `/opt/openresty/conf/nginx.conf`（容器内 `/usr/local/openresty/nginx/conf/nginx.conf`），添加一个 location：

```conf
location /item {
  proxy_pass http://192.168.150.1:8081;
}
```

以后，只要我们调用 `ngx.location.capture("/item")`，就一定能发送请求到 windows 的 tomcat 服务

- 封装工具类

我们可以把 http 查询的请求封装为一个函数，放到 OpenResty 函数库中，方便后期使用

在宿主机 `/opt/openresty/lualib` 目录下创建 `common.lua` 文件（容器内 `/usr/local/openresty/lualib/common.lua`）：

```bash
vi /opt/openresty/lualib/common.lua
```

在 common.lua 中封装 http 查询的函数

```lua
-- 封装函数, 发送 http 请求, 并解析响应
local function read_http(path, params)
  local resp = ngx.location.capture(path, {
    method = ngx.HTTP_GET,
    args = params,
  })
  if not resp or resp.status ~= 200 then
    -- 记录错误信息, 透传后端状态码 (如 404) 或默认返回 404
    ngx.log(ngx.ERR, "http 查询失败, path:", path, ", status:", resp and resp.status)
    ngx.exit(resp and resp.status or 404)
  end
  return resp.body
end
-- 将方法导出
local _M = {
  read_http = read_http
}
return _M
```

这个工具将 `read_http` 函数封装到 `_M` 这个 table 类型的变量中，并且返回，这类似于导出

使用的时候，可以利用 `require('common')` 来导入该函数库，这里的 common 是函数库的文件名

#### 3.4.3 实现商品查询

修改 `item.lua` 文件

```lua
-- 引入自定义 common 工具模块, 返回值是 common 中返回的 _M
local common = require("common")
-- 从 common 中获取 read_http 这个函数
local read_http = common.read_http
-- 获取路径参数
local id = ngx.var[1]
-- 根据 id 查询商品
local itemJSON = read_http("/item/".. id, nil)
-- 根据 id 查询商品库存
local itemStockJSON = read_http("/item/stock/".. id, nil)
```

查询到的是商品，库存的 json 格式数据，我们需要将两部分数据组装，需要用到 JSON 处理函数库

#### 3.4.4 JSON 结果处理

OpenResty 提供了一个 cjson 的模块用来处理 JSON 的序列化和反序列化

- 引入 `cjson` 模块：

```lua
local cjson = require "cjson"
```

- 序列化：

```lua
local obj = {
  name = 'jack',
  age = 18
}
-- 把 table 序列化为 json
local json = cjson.encode(obj)
```

- 反序列化：

```lua
local json = '{"name": "jack", "age": 18}'
-- 反序列化 json 为 table
local obj = cjson.decode(json)
print(obj.name)
```

#### 3.4.5 实现 Tomcat 查询

我们修改之前的 `item.lua` 中的业务，添加 json 处理功能：

```lua
-- 导入 common 函数库
local common = require('common')
local read_http = common.read_http
-- 导入 cjson 库
local cjson = require('cjson')

-- 获取路径参数
local id = ngx.var[1]
-- 根据 id 查询商品
local itemJSON = read_http("/item/".. id, nil)
-- 根据 id 查询商品库存
local itemStockJSON = read_http("/item/stock/".. id, nil)

-- JSON 转化为 lua 的 table
local item = cjson.decode(itemJSON)
local stock = cjson.decode(itemStockJSON)

-- 组合数据
item.stock = stock.stock
item.sold = stock.sold

-- 把 item 序列化为 json 返回结果
ngx.say(cjson.encode(item))
```

#### 3.4.6 基于 ID 负载均衡

刚才的代码中，我们的 tomcat 是单机部署。而实际开发中，tomcat 一定是集群模式：

因此，OpenResty 需要对 tomcat 集群做负载均衡。而默认的负载均衡规则是轮询模式，当我们查询 `/item/10001` 时，会产生如下情况

- 第一次会访问 8081 端口的 tomcat 服务，在该服务内部就形成了 JVM 进程缓存
- 第二次会访问 8082 端口的 tomcat 服务，该服务内部没有 JVM 缓存（因为 JVM 缓存无法共享），会查询数据库

**原理**

Nginx 提供了基于请求路径做负载均衡的算法：

Nginx 根据请求路径做 hash 运算，把得到的数值对 tomcat 服务的数量取余，余数从 0 开始对应服务：0 对应第一台，1 对应第二台，以此类推

例如：

- 客户端原始请求路径是 `/api/item/10001`（子请求路径为 `/item/10001`）
- tomcat 总数为 2 台（8081，8082）
- 对请求路径做 hash 运算求余的结果为 1
- 余数 1 对应第二台 tomcat 服务，也就是 8082

只要 id 不变，每次 hash 运算结果也不会变，那就可以保证同一个商品，一直访问同一个 tomcat 服务，确保 JVM 缓存生效

**实现**

修改宿主机 `/opt/openresty/conf/nginx.conf`（容器内 `/usr/local/openresty/nginx/conf/nginx.conf`），实现基于 ID 做负载均衡

首先，定义 tomcat 集群，并设置基于路径做负载均衡：

```conf
upstream tomcat-cluster {
  hash $request_uri;
  server 192.168.150.1:8081;
  server 192.168.150.1:8082;
}
```

> **说明**：在 `ngx.location.capture` 发起的子请求中，`$request_uri` 是**客户端原始请求 URI（含查询参数）**（如 `/api/item/10001`），因此同一次详情查询发出的 `/item/10001` 与 `/item/stock/10001` 都会路由到同一台 Tomcat（若客户端带有变化的查询参数则会影响命中率）；如果希望按重写后的**子请求路径本身**（不含查询参数，如 `/item/10001`）做 hash，可使用 `hash $uri;`

然后，修改对 tomcat 服务的反向代理，目标指向 tomcat 集群：

```conf
location /item {
  proxy_pass http://tomcat-cluster;
}
```

重新加载 OpenResty

```bash
docker exec openresty openresty -s reload
```

### 3.5 Redis 缓存预热

**冷启动**：服务刚刚启动时，Redis 中并没有缓存，如果所有商品数据都在第一次查询时添加缓存，可能会给数据库带来较大压力

**缓存预热**：在实际开发中，我们可以利用大数据统计用户访问的热点数据，在项目启动时将这些热点数据提前查询并保存到 Redis 中

我们数据量较少，可以在启动时将所有未逻辑删除的商品和库存数据都放入缓存中

- 在 item-service 服务中引入 Redis 依赖

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

- 配置 Redis 地址

```yaml
spring:
  data:
    redis:
      # 课程虚拟机环境为 192.168.150.101; 本仓库默认本地 127.0.0.1, 见 4.3 节
      host: 192.168.150.101
```

- 编写初始化类 `org.example.item.config.RedisHandler`

```java
@Component
public class RedisHandler implements InitializingBean {
  private static final String ITEM_KEY_PREFIX = "item:id:";
  private static final String STOCK_KEY_PREFIX = "item:stock:id:";

  // Jackson 3 的 ObjectMapper 不可直接 new, 须用 JsonMapper.builder() 构建 (见 4.1 节)
  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  @Autowired
  private StringRedisTemplate redisTemplate;
  @Autowired
  private IItemService itemService;
  @Autowired
  private IItemStockService stockService;

  @Override
  public void afterPropertiesSet() {
    // 先清理旧缓存, 避免已删除数据在 Redis 中永久残留
    // (如偏移量文件丢失后重启, CDC 不会重放删除事件)
    evictByPattern(ITEM_KEY_PREFIX + "*");
    evictByPattern(STOCK_KEY_PREFIX + "*");

    // 商品排除逻辑删除 status=3
    List<Item> itemList = itemService.query().ne("status", 3).list();
    Map<String, String> itemJsonMap = new HashMap<>();
    for (Item item : itemList) {
      itemJsonMap.put(ITEM_KEY_PREFIX + item.getId(), MAPPER.writeValueAsString(item));
    }

    // 库存为全量数据
    List<ItemStock> stockList = stockService.list();
    Map<String, String> stockJsonMap = new HashMap<>();
    for (ItemStock stock : stockList) {
      stockJsonMap.put(STOCK_KEY_PREFIX + stock.getId(), MAPPER.writeValueAsString(stock));
    }

    // pipeline 批量写入, 避免逐条 SET 的 N 次网络往返
    pipelineSet(itemJsonMap);
    pipelineSet(stockJsonMap);
  }
}
```

完整的 `evictByPattern`（SCAN 渐进扫描并分批 DEL）与 `pipelineSet`（`RedisCallback` + `executePipelined` 批量写入）实现见 `org.example.item.config.RedisHandler`

### 3.6 查询 Redis 缓存

现在，Redis 缓存已经准备就绪，我们可以在 OpenResty 中实现查询 Redis 的逻辑了，当请求进入 OpenResty 之后：

- 优先查询 Redis 缓存
- 如果 Redis 缓存未命中，再查询 Tomcat

#### 3.6.1 封装 Redis 工具

OpenResty 提供了操作 Redis 的模块，我们只要引入该模块就能直接使用。但是为了方便，我们将 Redis 操作封装到之前的 common.lua 工具库中

修改宿主机 `/opt/openresty/lualib/common.lua` 文件（容器内 `/usr/local/openresty/lualib/common.lua`）：

- 引入 Redis 模块（注意：`redis:new()` 必须在每次请求函数内部创建，不可放在模块顶层被并发请求共享，否则高并发下会触发 cosocket 冲突）

```lua
-- 导入 redis 模块
local redis = require('resty.redis')
```

- 封装函数，用来释放 Redis 连接，其实是放入连接池

```lua
-- 关闭 redis 连接的工具方法, 其实是放入连接池
local function close_redis(red)
  local pool_max_idle_time = 10000 -- 连接的空闲时间, 单位是毫秒
  local pool_size = 100 -- 连接池大小
  local ok, err = red:set_keepalive(pool_max_idle_time, pool_size)
  if not ok then
    ngx.log(ngx.ERR, "放入 redis 连接池失败:", err)
  end
end
```

- 封装函数，根据 key 查询 Redis 数据

```lua
-- 查询 redis 的方法, ip 和 port 是 redis 地址, key 是查询的 key
local function read_redis(ip, port, key)
  -- 每次请求独立创建客户端实例 (底层 TCP 连接由连接池复用)
  local red = redis:new()
  red:set_timeouts(1000, 1000, 1000)
  -- 获取一个连接
  local ok, err = red:connect(ip, port)
  if not ok then
    ngx.log(ngx.ERR, "连接 redis 失败:", err)
    return nil
  end
  -- 查询 redis
  local resp, err = red:get(key)
  -- 查询失败处理
  if not resp then
    ngx.log(ngx.ERR, "查询 redis 失败:", err, ", key = ", key)
    red:close()
    return nil
  end
  -- 得到的数据为空处理
  if resp == ngx.null then
    resp = nil
    ngx.log(ngx.INFO, "查询 redis 数据为空, key = ", key)
  end
  close_redis(red)
  return resp
end
```

- 导出

```lua
-- 将方法导出
local _M = {
  read_http = read_http,
  read_redis = read_redis
}
return _M
```

完整的 `common.lua`：

```lua
-- 导入 redis 模块
local redis = require('resty.redis')

-- 关闭 redis 连接的工具方法, 其实是放入连接池
local function close_redis(red)
  local pool_max_idle_time = 10000 -- 连接的空闲时间, 单位是毫秒
  local pool_size = 100 -- 连接池大小
  local ok, err = red:set_keepalive(pool_max_idle_time, pool_size)
  if not ok then
    ngx.log(ngx.ERR, "放入 redis 连接池失败:", err)
  end
end

-- 查询 redis 的方法, ip 和 port 是 redis 地址, key 是查询的 key
local function read_redis(ip, port, key)
  -- 每次请求独立创建客户端实例, 避免并发请求共享同一 cosocket
  local red = redis:new()
  red:set_timeouts(1000, 1000, 1000)
  -- 获取一个连接
  local ok, err = red:connect(ip, port)
  if not ok then
    ngx.log(ngx.ERR, "连接 redis 失败:", err)
    return nil
  end
  -- 查询 redis
  local resp, err = red:get(key)
  -- 查询失败处理
  if not resp then
    ngx.log(ngx.ERR, "查询 redis 失败:", err, ", key = ", key)
    red:close()
    return nil
  end
  -- 得到的数据为空处理
  if resp == ngx.null then
    resp = nil
    ngx.log(ngx.INFO, "查询 redis 数据为空, key = ", key)
  end
  close_redis(red)
  return resp
end

-- 封装函数, 发送 http 请求, 并解析响应
local function read_http(path, params)
  local resp = ngx.location.capture(path, {
    method = ngx.HTTP_GET,
    args = params,
  })
  if not resp or resp.status ~= 200 then
    -- 记录错误信息, 透传后端状态码 (如 404) 或默认返回 404
    ngx.log(ngx.ERR, "http 查询失败, path:", path, ", status:", resp and resp.status)
    ngx.exit(resp and resp.status or 404)
  end
  return resp.body
end

-- 将方法导出
local _M = {
  read_http = read_http,
  read_redis = read_redis
}
return _M
```

#### 3.6.2 实现 Redis 查询

接下来，我们就可以去修改 item.lua 文件，实现对 Redis 的查询了，查询逻辑是：

- 根据 id 查询 Redis
- 如果查询失败则继续查询 Tomcat
- 将查询结果返回

修改宿主机 `/opt/openresty/lua/item.lua` 文件（容器内 `/usr/local/openresty/nginx/lua/item.lua`），添加一个查询函数：

> 下面示例使用课程虚拟机 Redis 地址 `192.168.150.101`；如果 OpenResty 与 Redis 直接装在同一台机器（非容器），可改为 `127.0.0.1`

```lua
-- 导入 common 函数库
local common = require('common')
local read_http = common.read_http
local read_redis = common.read_redis

-- 封装查询函数
local function read_data(key, path, params)
  -- 查询 Redis 缓存
  local val = read_redis("192.168.150.101", 6379, key)
  -- 判断查询结果
  if not val then
    ngx.log(ngx.INFO, "redis 未命中, 尝试查询 http, key:", key)
    -- redis 查询未命中, 去查询 http
    val = read_http(path, params)
  end
  -- 返回数据
  return val
end
```

修改商品查询、库存查询的业务：

```lua
-- 获取路径参数
local id = ngx.var[1]

-- 查询商品信息
local itemJSON = read_data("item:id:" .. id, "/item/" .. id, nil)

-- 查询库存信息
local stockJSON = read_data("item:stock:id:" .. id, "/item/stock/" .. id, nil)
```

完整的 item.lua 代码

```lua
-- 导入 common 函数库
local common = require('common')
local read_http = common.read_http
local read_redis = common.read_redis
-- 导入 cjson 库
local cjson = require('cjson')

-- 封装查询函数
local function read_data(key, path, params)
  -- 查询 Redis 缓存
  local val = read_redis("192.168.150.101", 6379, key)
  -- 判断查询结果
  if not val then
    ngx.log(ngx.INFO, "redis 未命中, 尝试查询 http, key:", key)
    -- redis 查询未命中, 去查询 http
    val = read_http(path, params)
  end
  -- 返回数据
  return val
end

-- 获取路径参数
local id = ngx.var[1]

-- 查询商品信息
local itemJSON = read_data("item:id:" .. id, "/item/" .. id, nil)
-- 查询库存信息
local stockJSON = read_data("item:stock:id:" .. id, "/item/stock/" .. id, nil)

-- JSON 转化为 lua 的 table
local item = cjson.decode(itemJSON)
local stock = cjson.decode(stockJSON)
-- 组合数据
item.stock = stock.stock
item.sold = stock.sold

-- 把 item 序列化为 json 返回结果
ngx.say(cjson.encode(item))
```

### 3.7 Nginx 本地缓存

优先查询 OpenResty 本地缓存，如果未命中，才查询 Redis，Redis 未命中，再查询 Tomcat，最终结果放入本地缓存

#### 3.7.1 本地缓存 API

OpenResty 为 Nginx 提供了 **shared dict** 的功能，可以在 Nginx 的多个 worker 之间共享数据，实现缓存功能

- 开启共享字典，在 nginx.conf 的 http 下添加配置：

```conf
# 共享字典, 也就是本地缓存, 名称叫做: item_cache, 大小 150m
lua_shared_dict item_cache 150m;
```

- 操作共享字典：

```lua
-- 获取本地缓存对象
local item_cache = ngx.shared.item_cache
-- 存储, 指定 key, value, 过期时间, 单位 s, 默认为 0 代表永不过期
item_cache:set('key', 'value', 1000)
-- 读取
local val = item_cache:get('key')
```

#### 3.7.2 实现本地缓存查询

- 修改宿主机 `/opt/openresty/lua/item.lua` 文件（容器内 `/usr/local/openresty/nginx/lua/item.lua`），修改 read_data 查询函数，添加本地缓存逻辑：

```lua
-- 导入共享字典, 本地缓存
local item_cache = ngx.shared.item_cache

-- 封装查询函数
local function read_data(key, expire, path, params)
  -- 查询本地缓存
  local val = item_cache:get(key)
  if not val then
    ngx.log(ngx.INFO, "本地缓存未命中, 尝试查询 redis, key:", key)
    -- 查询 redis
    val = read_redis("192.168.150.101", 6379, key)
    -- 判断查询结果
    if not val then
      ngx.log(ngx.INFO, "redis 未命中, 尝试查询 http, key:", key)
      -- redis 查询未命中, 去查询 http
      val = read_http(path, params)
    end
    -- 只在未命中后写入, 避免命中时反复刷新 TTL
    item_cache:set(key, val, expire)
  end
  -- 返回数据
  return val
end
```

- 修改 item.lua 中查询商品和库存的业务，实现最新的 read_data 函数：

```lua
-- 查询商品信息, 缓存 30 分钟
local itemJSON = read_data("item:id:" .. id, 1800, "/item/" .. id, nil)

-- 查询库存信息, 缓存 1 分钟
local stockJSON = read_data("item:stock:id:" .. id, 60, "/item/stock/" .. id, nil)
```

其实就是多了缓存时间参数，过期后 Nginx 缓存会自动删除，下次访问即可更新缓存

注意 `item_cache:set` 只在缓存未命中后执行；如果放在 `if` 外，每次命中都会刷新 TTL，热门数据将不会过期

因为库存更新频率较高，如果缓存时间过长，可能与数据库差异较大

- 完整的 item.lua 文件：

```lua
-- 导入 common 函数库
local common = require('common')
local read_http = common.read_http
local read_redis = common.read_redis
-- 导入 cjson 库
local cjson = require('cjson')
-- 导入共享字典, 本地缓存
local item_cache = ngx.shared.item_cache

-- 封装查询函数
local function read_data(key, expire, path, params)
  -- 查询本地缓存
  local val = item_cache:get(key)
  if not val then
    ngx.log(ngx.INFO, "本地缓存未命中, 尝试查询 redis, key:", key)
    -- 查询 redis
    val = read_redis("192.168.150.101", 6379, key)
    -- 判断查询结果
    if not val then
      ngx.log(ngx.INFO, "redis 未命中, 尝试查询 http, key:", key)
      -- redis 查询未命中, 去查询 http
      val = read_http(path, params)
    end
    -- 只在未命中后写入, 避免命中时反复刷新 TTL
    item_cache:set(key, val, expire)
  end
  -- 返回数据
  return val
end

-- 获取路径参数
local id = ngx.var[1]

-- 查询商品信息
local itemJSON = read_data("item:id:" .. id, 1800, "/item/" .. id, nil)
-- 查询库存信息
local stockJSON = read_data("item:stock:id:" .. id, 60, "/item/stock/" .. id, nil)

-- JSON 转化为 lua 的 table
local item = cjson.decode(itemJSON)
local stock = cjson.decode(stockJSON)
-- 组合数据
item.stock = stock.stock
item.sold = stock.sold

-- 把 item 序列化为 json 返回结果
ngx.say(cjson.encode(item))
```

### 3.8 缓存同步

大多数情况下，浏览器查询到的都是缓存数据，如果缓存数据与数据库数据存在较大差异，可能会产生比较严重的后果

所以我们必须保证数据库数据、缓存数据的一致性，这就是缓存与数据库的同步

#### 3.8.1 数据同步策略

缓存数据同步的常见方式有三种：

**设置有效期**：给缓存设置有效期，到期后自动删除，再次查询时更新

- 优势：简单、方便
- 缺点：时效性差，缓存过期之前可能不一致
- 场景：更新频率较低，时效性要求低的业务

**同步双写**：在修改数据库的同时，直接修改缓存

- 优势：时效性强，缓存与数据库强一致
- 缺点：有代码侵入，耦合度高
- 场景：对一致性、时效性要求较高的缓存数据

**异步通知**：修改数据库时发送事件通知，相关服务监听到通知后修改缓存数据

- 优势：低耦合，可以同时通知多个缓存服务
- 缺点：时效性一般，可能存在中间不一致状态
- 场景：时效性要求一般，有多个服务需要同步

而异步实现又可以基于 MQ 或者 Debezium 来实现：

- 基于 MQ 的异步通知
  - 商品服务完成对数据的修改后，只需要发送一条消息到 MQ 中
  - 缓存服务监听 MQ 消息，然后完成对缓存的更新
  - 依然有少量的代码侵入
- 基于 Debezium 的通知
  - 商品服务完成商品修改后，业务直接结束，没有任何代码侵入
  - Debezium 监听 MySQL binlog 变化，当发现变化后，立即通知缓存服务
  - 缓存服务接收到变更事件，更新缓存
  - 代码零侵入

> - 原方案使用 Canal，但 Canal 社区活跃度下降，更新趋缓，本项目改用目前企业中最常用的 CDC 工具 **Debezium**；生产环境通常以 `Kafka Connect Source -> Kafka -> 消费者` 的方式部署，以实现解耦与多服务共享
> - 使用前需配置 MySQL binlog 及复制权限（详见 4.3 节）

#### 3.8.2 Debezium 实现

本项目采用 **嵌入式 Debezium 引擎**，在 item-service 进程内监听 MySQL binlog，无需额外部署 Kafka 或独立服务。相关代码位于 `org.example.item.cdc` 包：

- `DebeziumConfig`：构建 `DebeziumEngine` 并交由单线程守护线程池异步运行，容器关闭时调用 `close()` 持久化偏移量后优雅停止。配置 `converter.schemas.enable=false` 直接输出扁平 JSON；偏移量与 schema 历史使用文件存储（`FileOffsetBackingStore` / `FileSchemaHistory`），重启后从上次位置继续消费 binlog
- `DebeziumProperties`：对应 `application.yml` 中 `debezium` 前缀的配置项
- `ItemCdcListener`：实现 `Consumer<ChangeEvent<String, String>>`，处理变更事件：
  - 监听 `tb_item` 与 `tb_item_stock` 两张表，同时兼容扁平 JSON 与包含 `payload` 外层包装的事件结构
  - 新增/更新（`c`/`u`/`r`）：将最新数据写入 Caffeine 进程缓存与 Redis
  - 删除（`d`）：失效两层缓存
  - 逻辑删除（`status=3`）：同删除处理，避免已删除商品继续留在缓存中被 `findById` 命中
  - Debezium 以 MySQL 列名（下划线风格）输出字段，使用 Jackson `SNAKE_CASE` 映射到驼峰字段；`ItemStock.id` 因主键列为 `item_id`，额外标注 `@JsonAlias("item_id")`；MySQL `DATETIME` 毫秒时间戳按 `Asia/Shanghai` 还原为与 JDBC 一致的 `Date`

`application.yml` 中的关键配置：

```yaml
debezium:
  host: 127.0.0.1
  port: 3306
  user: root
  password: root
  server-id: ${DEBEZIUM_SERVER_ID:8081} # MySQL 复制 server-id, 需在所有 binlog 订阅者中唯一
  topic-prefix: item_cdc
  db-include: db
  table-include: db.tb_item,db.tb_item_stock
  offset-file: ${DEBEZIUM_DATA_DIR:debezium-data}/offsets.dat
  schema-history-file: ${DEBEZIUM_DATA_DIR:debezium-data}/history.dat
  snapshot-mode: no_data
```

> 由于启动时 `RedisHandler` 已将未逻辑删除的商品与全部库存预热到 Redis，因此 `snapshot-mode` 设为 `no_data`，仅监听启动后的增量变更，与原 Canal 行为一致

## 4. 构建与部署说明

### 4.1 版本与构建

- 技术栈：Spring Boot 4.0.11 / Java 25 / MyBatis-Plus 3.5.19 / Debezium 3.7.1.Final / Jackson 3
- Spring Boot 4 默认使用 Jackson 3（`tools.jackson` 命名空间，注解包仍是 `com.fasterxml.jackson.annotation`，`@JsonAlias` 等无需改动）：自定义 `ObjectMapper` 改用 `JsonMapper.builder()` 构建；Jackson 3 默认忽略未知字段，日期输出 ISO-8601 字符串，序列化异常改为 unchecked
- MyBatis-Plus 面向 Spring Boot 4 需使用 `mybatis-plus-spring-boot4-starter`，且 3.5.x 中 `IService`/`ServiceImpl` 的包名从 `com.baomidou.mybatisplus.extension.service` 迁移到了 `com.baomidou.mybatisplus.spring.service`
- 若使用 JDK 23+ 构建，javac 默认禁用隐式注解处理，Lombok 不会生效，`mvn compile` 会报大量“找不到符号 getXxx()”；`pom.xml` 已在 `maven-compiler-plugin` 中通过 `<annotationProcessorPaths>` 显式声明 `lombok` 与 `spring-boot-configuration-processor`，直接 `mvn package` 即可，无需额外参数

### 4.2 多实例部署的 CDC 配置

JVM 进程缓存与 Redis 缓存的同步依赖本进程内的 Debezium 引擎监听 binlog。多实例部署时（如 8081/8082 两台 Tomcat），每个实例必须使用**不同的** MySQL 复制 server-id 与**独立的**偏移量/schema 历史文件，否则复制连接会被 MySQL 踢掉或偏移量互相覆盖，导致其中一台的缓存同步静默失效：

```bash
# 实例一 (使用默认配置, 端口 8081)
java -jar item-service-1.0.0-SNAPSHOT.jar

# 实例二: 通过系统属性覆盖端口与 CDC 配置
java -Dserver.port=8082 \
     -Ddebezium.server-id=8082 \
     -Ddebezium.offset-file=debezium-data-8082/offsets.dat \
     -Ddebezium.schema-history-file=debezium-data-8082/history.dat \
     -jar item-service-1.0.0-SNAPSHOT.jar
```

构建产物默认是 `item-service-1.0.0-SNAPSHOT.jar`；如果部署时重命名了 jar，使用实际文件名即可

也可通过环境变量 `DEBEZIUM_SERVER_ID`，`DEBEZIUM_DATA_DIR` 覆盖（见 `application.yml` 中的占位符默认值）

> Debezium 引擎在 `RedisHandler` 缓存预热完成后才启动（`ItemCdcListener` 依赖 `RedisHandler`，而引擎 Bean 创建于监听器之后），保证预热写入与 CDC 事件的先后顺序

### 4.3 本地环境

- MySQL / Redis 默认连接 `127.0.0.1`（见 `application.yml`）；部署到虚拟机时修改 `spring.data.redis.host` 等对应配置（第 3 章示例使用虚拟机 IP `192.168.150.101`）
- MySQL 需开启 `binlog_format=ROW`，`binlog_row_image=FULL`，且连接账号具备 `REPLICATION SLAVE`，`REPLICATION CLIENT` 权限
- 建库建表：执行 `sql/tb_item.sql`

### 4.4 接口语义

- 查询不存在的商品/库存返回 `404`；Caffeine 中会写入空值占位（`Optional.empty`），防止缓存穿透
- 参数校验：`POST /item` 校验名称非空，价格/库存非负，状态仅允许 1/2（不传默认 1）；`PUT /item` 校验 id 非空，名称非空白，价格非负，并忽略 `createTime`/`updateTime`/`status` 字段；`PUT /item/stock` 校验库存/销量非负；`PUT /item/status/{id}/{status}` 仅允许 1/2。校验失败返回 `400`，响应体为 RFC 7807 ProblemDetail
- 更新，删除与上下架接口作用于不存在或已逻辑删除（`status=3`）的商品 id 时返回 `404`
- Caffeine 缓存设置了兜底过期时间（商品 30 分钟，库存 10 分钟）：CDC 同步是主通道，若引擎异常停止（会输出 ERROR 日志），Caffeine 缓存最多陈旧一个过期周期
- Redis 中的预热/CDC 写入没有设置 TTL：若引擎异常停止，Redis 会持续陈旧；生产环境建议为 Redis key 设置过期，或在引擎停止时告警并清理缓存
