# 禾集优选 · 农产品团购平台（farm-groupbuy）

基于 Spring Boot + Redis 的农产品团购平台，包含**农场展示、团购套餐、限时秒杀、农场食记**等模块，并自带一套开箱即用的原生前端页面。

本项目基于经典团购秒杀系统改造而来，**Java 核心业务代码、Lua 脚本、接口路径、表结构全部保持不变**，只替换了项目外壳与业务数据（农场/农产品/团购券），并新增了对接现有接口的前端页面。项目重点建设的**秒杀链路高并发一致性**、**农场查询多级缓存**、**服务可观测性**完整保留。

---

## 前端页面（内置静态站点）

前端为原生 HTML + CSS + JS 单页应用（零依赖、零构建），位于 `src/main/resources/static/`，由 Spring Boot 直接托管：

启动后访问 **http://localhost:8083/** 即可。

| 页面 | 路由 | 对接接口（原路径不变） |
|---|---|---|
| 首页（分类/搜索/秒杀条/食记） | `#/` | `GET /shop-type/list`、`GET /shop/of/name`、`GET /shop/of/type`、`GET /voucher/list/{id}`（聚合秒杀）、`GET /blog/hot` |
| 农场详情（画廊 + 套餐 + 秒杀） | `#/shop/{id}` | `GET /shop/{id}`（走三级缓存）、`GET /voucher/list/{shopId}` |
| 限时秒杀专场 | `#/seckill` | 聚合各农场 `type=1` 秒杀券 |
| 我的订单（本地抢购记录） | `#/orders` | 浏览器 localStorage 展示抢购凭证（下单结果来自 `POST /voucher-order/seckill/{id}` 返回的 orderId） |
| 登录弹窗（手机号 + 验证码） | 全局 | `POST /user/code`、`POST /user/login`、`GET /user/me` |
| 食记点赞 | 首页卡片 | `PUT /blog/like/{id}`（需登录） |

**演示提示：**

- 登录验证码不会真实发送短信，点击「获取验证码」后查看**后端控制台日志**（搜索 `发送短信验证码`），或执行 `redis-cli -n 1 GET login:code:你的手机号`（验证码 2 分钟有效）。
- 测试账号直接用 `13686869696`（tb_user 表中已有用户），任意合法 11 位手机号也可自动注册。
- 普通团购套餐为到店/自提核销（演示项目未接支付）；**在线下单仅开放「限时秒杀」券**，用于体验完整秒杀链路：扫码级并发限流 → Lua 原子预扣 → Stream 异步落库 → 15 秒未支付自动关单回补库存。
- 页面的农场图片为本地 SVG（`static/images/farm/farm-1..14.svg`），完全离线可用。

---

## 项目介绍

农产品团购的典型特征同样是「读多写少 + 热点集中 + 瞬时高并发」：农场详情会被反复读取（三级缓存扛读），限量秒杀券开抢瞬间请求量是平时的几个数量级（秒杀链路扛写）。围绕这两个矛盾，项目做了如下建设：

| 方向 | 解决的问题 | 核心手段 |
|---|---|---|
| 秒杀链路 | 超卖、重复下单、DB 被打穿 | Redis Lua 原子预扣与投递（含 traceId）→ Stream 异步下单 → 消费端锁/幂等/条件更新 → 重试计数与死信流 → 定时对账校准 |
| 多级缓存 | 读性能与多实例缓存一致性 | Caffeine → Redis → MySQL 三级读取，逻辑过期 + 锁重建，更新写逻辑过期新值 + Pub/Sub 广播 |
| 稳定性 | 流量突刺、下游抖动 | Sentinel 接口限流 + 热点参数限流 + 熔断降级 |
| 可观测性 | 异步链路问题难以定位 | MDC traceId 全链路串联 + Actuator/Prometheus 业务指标 |
| 前端 | 演示可视化 | 原生 JS 单页应用 + 本地 SVG 插画，零依赖零构建 |

功能模块：农场/商铺查询与更新、团购套餐与秒杀券、秒杀下单、订单超时关单、农场食记与点赞、关注与 Feed 流、用户登录（Redis 共享会话）。接口与表结构沿用原项目：`tb_shop` 即农场、`tb_voucher` 即团购套餐/秒杀券。

---

## 技术栈

| 分类 | 技术 |
|---|---|
| 语言 / 框架 | Java 8、Spring Boot 2.3.12、Spring MVC、Spring AOP |
| 数据访问 | MyBatis-Plus 3.4.3、MySQL 5.x、HikariCP |
| 缓存 | Redis、Redisson 3.23.5、Caffeine 2.8.8 |
| 稳定性 | Sentinel 1.8.8（core / annotation / param-flow / transport） |
| 可观测性 | SLF4J MDC、Logback、Spring Boot Actuator、Micrometer、Prometheus |
| 其他 | Lua 脚本、Redis Stream、Redis Pub/Sub、Hutool 5.7.17 |
| 前端 | 原生 HTML + CSS + JS（无框架、无构建） |

---

## 技术架构

### 整体结构

```mermaid
flowchart TB
    C["浏览器前端 / 压测工具"] --> A["应用 :8083"]
    A --> R[("Redis db1<br/>缓存 · 分布式锁 · Stream · 会话")]
    A --> M[("MySQL farm_groupbuy<br/>tb_shop · tb_voucher_order")]
    A --> P["Actuator / Prometheus"]
    A -.-> D["Sentinel Dashboard :8080"]
```

应用支持多实例部署：本地 `start-local.bat` 启动 8083/8084 双实例，云服务器 Docker Compose 内置双实例 + Nginx 负载均衡；会话与业务数据都存放在 Redis 中（db1）。

### 秒杀下单链路

```mermaid
flowchart LR
    S["POST /voucher-order/seckill/{id}"] --> G["Sentinel<br/>接口 QPS · 热点参数 · 熔断"]
    G --> L["Redis Lua 原子执行<br/>库存校验 · 一人一单 · 扣减 · 投递消息（含 traceId）"]
    L -->|"return 1"| R1["库存不足"]
    L -->|"return 2"| R2["不能重复下单"]
    L -->|"return 0"| Q["返回 orderId（不等待 DB）"]
    L --> X["Stream stream.orders"]
    X --> CS["消费线程<br/>Redisson 锁 + 有效订单幂等 + 条件更新"]
    CS --> DB[("MySQL")]
    CS -->|"消费异常"| PL["pending-list 重试<br/>stream:orders:retry 累计次数"]
    PL -->|"超过 max-retry（默认 3）"| DX["死信流 stream.orders.dlq<br/>原始消息 + retryCount + failedAt"]
    Q --> DL["Redisson 延迟队列 15s"]
    DL --> CL["未支付：status 1 → 3<br/>Lua 回补 Redis 库存/标记"]
    CL --> DB
    CL --> RC["SeckillReconcileTask<br/>DB 为准定时对账"]
```

**六层防护依次挡什么：**

| 层 | 手段 | 挡住的问题 |
|---|---|---|
| 入口 | Sentinel 三类规则 | 刷接口、单个商品被打爆、下游变慢拖垮线程池 |
| Redis | Lua 原子脚本（扣减与投递一体） | 超卖、重复下单（入口层）、扣了库存没消息 |
| 消费 | Stream 消费组 + Redisson 锁（`userId + voucherId`）+ 有效订单幂等 + `stock > 0` 条件更新 | 消息重投、多实例并发消费、DB 扣成负数 |
| 死信 | pending-list 重试计数，超过 `max-retry` 转存 `stream.orders.dlq` 并 ACK | 毒消息永久阻塞队列头、无限重试 |
| 兜底 | Redisson 延迟队列关单 + Lua 回补库存/标记 | 未支付订单长期占用库存 |
| 对账 | `SeckillReconcileTask` 以 DB 为准校准 | 消息彻底丢失、消费静默降级导致的长期偏差 |

### 农场查询三级缓存

```mermaid
flowchart LR
    REQ["GET /shop/{id}"] --> L1["Caffeine L1<br/>10 分钟 / 最大 1000 条"]
    L1 -->|命中| OK["直接返回<br/>零 Redis 访问"]
    L1 -->|未命中| L2["Redis L2<br/>逻辑过期 30 分钟 / 物理 TTL 60 分钟"]
    L2 -->|未命中| DB[("MySQL tb_shop")]
    DB -->|"存在：写逻辑过期数据"| L2
    L2 -->|"命中未过期"| OK2["返回并回填 L1"]
    L2 -->|逻辑过期| OLD["先返回旧值<br/>SETNX 抢锁 lock:shop:{id}"]
    OLD -->|抢到锁| RE["线程池异步重建<br/>仅一个线程回源"]
    RE --> DB
    L2 -->|"空串（2 分钟）"| NULL["返回 null<br/>防穿透"]
```

**写链路（逻辑过期标记）：** 事务提交后（afterCommit）先更新 MySQL，再把**新值**以"已逻辑过期"的 `RedisData` 写回 L2（不删 key），然后清本机 L1 → 通过频道 `cache:invalidate:shop` 广播，其余实例收到后删各自 L1；读请求命中过期标记时立即返回新值，并由抢锁线程异步重置 TTL。写 Redis 失败时降级删除 key，TTL 兜底广播丢失。

**参数表：**

| 层 | 组件 | Key | 过期策略 | 容量 / 淘汰 |
|---|---|---|---|---|
| L1 | Caffeine | `cache:shop:{id}` | `expireAfterWrite` 10 分钟 | `maximumSize(1000)`，W-TinyLFU |
| L2 | Redis | `cache:shop:{id}` | 逻辑过期 30 分钟，物理 TTL 60 分钟 | 由 Redis 内存策略决定 |
| L2 空值 | Redis | `cache:shop:{id}` | 2 分钟，存空串 `""` | 不写 L1，避免污染 JVM 内存 |

物理 TTL 比逻辑过期长，是为了保证「逻辑过期后仍有旧值可返回」——这是逻辑过期方案成立的前提。

### 可观测性

```mermaid
flowchart LR
    H["HTTP 请求"] --> F["TraceIdFilter<br/>复用/生成 traceId"]
    F --> I["登录拦截器<br/>写入 userId"]
    I --> BIZ["业务日志 / SQL 日志<br/>[traceId, userId]"]
    BIZ --> ST["traceId 随 Stream 消息透传"]
    ST --> CW["消费线程恢复 MDC → finally clear"]
    BIZ --> MT["Micrometer 指标<br/>/actuator/prometheus"]
```

- **traceId**：入口复用上游 `X-Trace-Id`（正则 `^[A-Za-z0-9_-]{1,64}$` 白名单校验防日志注入），无则生成 UUID，响应头回写，`finally` 清理防线程复用串链；异步场景 traceId 随消息体透传，超时线程使用 `timeout-{orderId}`。
- **自定义指标**：`hmdp_seckill_requests_total`（标签 `result=created/out_of_stock/duplicate`）、`hmdp_seckill_blocked_total`（标签 `type=FlowException/...`）、`hmdp_seckill_reconcile_total`（标签 `action=marker_added/marker_removed/stock_fixed`）、`hmdp_seckill_dead_letter_total`（标签 `action=moved`，超过重试上限转入死信流的消息数）。标签只放有限枚举，避免基数爆炸。
- **日志**：Logback 按天滚动，ERROR 独立落盘（`logs/farm-groupbuy.log`、`logs/farm-groupbuy-error.log`）。

---

## 压测数据

> 以下为原项目（接口路径与技术实现完全相同）的压测基线，改造后依然适用。

农场/商铺查询接口的 A/B 对照实验，两组仅差一个配置开关（`hmdp.cache.local.enabled`），其余条件完全相同：

```powershell
# A 组：开启 L1（默认）      B 组：关闭 L1
mvn spring-boot:run          mvn spring-boot:run -Dspring-boot.run.arguments=--hmdp.cache.local.enabled=false
```

| 指标 | L1 开启 | L1 关闭 | 变化 |
|---|---|---|---|
| Redis GET（每轮 2400 请求） | 0（冷启动首次回源 1 次，预热后计量 0 次） | 2500 | **-100%** |
| QPS | 3934 | 3270 | **+20.3%** |
| 平均耗时 | 2.00 ms | 2.41 ms | -17.0% |
| P95 | 4.93 ms | 6.20 ms | -20.5% |
| P99 | 8.80 ms | 11.39 ms | **-22.7%** |

**口径说明（重要）：**

- 压测在本机完成，客户端 / 应用 / Redis / MySQL 同机部署，Redis 往返延迟远低于生产环境，因此耗时收益被低估——L1 真正省掉的是生产环境的网络 RTT。
- 8 线程 × 300 次 = 2400 次请求，热点 key，预热 100 次后计量，每组连续 3 轮取中位数，关闭 DEBUG 日志。
- Redis GET 口径：L1 关闭时每个请求都要读 Redis，2500 = 100 次预热 + 2400 次正式请求；L1 开启时冷启动后的第一次请求必然 miss L1、访问 Redis 1 次并回填 Caffeine，之后（包括 2400 次正式请求）均命中 L1，不再访问 Redis。表中 L1 开启记 0 是「预热之后、2400 次正式请求」的口径（若压测前已访问过该接口，整轮 commandstats 增量也是 0）；若从完全冷启动统计整轮增量，则为 1 次。
- 秒杀接口不做吞吐/RT 宣称，仅用 JMeter 验证限流与库存一致性（见下）。

压测工具位于 `tools/ShopBench.java`（JDK 11+ 单文件源码启动，零外部依赖）与 `tools/bench.ps1`。

### JMeter 模块压测

覆盖主要读写链路：服务以 `--logging.level.com.hmdp=warn --spring.redis.port=6380` 启动（避免 INFO 日志与连接池初始化污染数据），100 次串行预热后连续 3 轮取中位数。客户端、应用、Redis、MySQL 同机部署。

| 场景（并发） | 请求数 | QPS | 平均 | P95 | P99 | 错误 |
|---|---|---|---|---|---|---|
| 农场详情 · 热点 `/shop/1`（100） | 10000 | 5126 | 1.0 ms | 3 ms | 6 ms | 0 |
| 农场详情 · 随机 1~1000（50） | 2500 | 1249 | 0.9 ms | 2 ms | 2 ms | 0 |
| 农场按类型分页 · 直查 MySQL（40） | 2000 | 1878 | 1.7 ms | 3 ms | 3 ms | 0 |
| 农场名称搜索 · 直查 MySQL（40） | 2000 | 1830 | 2.3 ms | 3 ms | 4 ms | 0 |
| 农场类型列表（20） | 2000 | 1951 | 1.0 ms | 2 ms | 2 ms | 0 |
| 用户信息 · 登录态（40） | 2000 | 1936 | 1.7 ms | 3 ms | 4 ms | 0 |
| 团购券列表 · 登录态（20） | 1000 | 931 | 2.5 ms | 3 ms | 4 ms | 0 |

秒杀链路验证（专用压测券库存 5000，80 个唯一用户，避开一人一单）：

| 场景 | 请求数 | 结果 |
|---|---|---|
| 10 线程 × 3 次，600 ms 间隔 | 30 | 部分成功 |
| 50 线程瞬时冲击（同步定时器） | 50 | 部分触发热点参数限流 |

最终 **36 单创建成功、44 次被 `ParamFlowException` 限流**；15 秒后 36 单全部超时关闭，`tb_seckill_voucher.stock` 与 `seckill:stock:{id}` 均回到 5000，`seckill:order:{id}` 清零——高并发下未超卖，关单回补链路一致。

**口径说明：** 各场景为独立线程组串行执行，表中 QPS 是组内吞吐而非全站并发能力；同机部署时 JMeter 与应用争抢 CPU，数据只用于横向对比。秒杀数据用于验证「限流兜底 + 不超卖 + 关单补偿」，不代表生产容量。

### 在当前项目复跑 JMeter

两个计划已按当前项目改好默认值：`host=localhost`、`port=8083`（直连单实例），CSV 改为计划同目录的相对路径，秒杀路径改为 `/voucher-order/seckill/${voucherId}`（默认 `102`）；农场随机详情范围改为 `1~14`、名称搜索关键字改为「农场」。变量都可用 `-J` 覆盖，无需改文件：

```powershell
# 1. 准备登录 token（tokens-common 20 个 / tokens-seckill-a 10 个 / tokens-seckill-b 50 个）
powershell -ExecutionPolicy Bypass -File tools\perf\gen-tokens.ps1
# 压云服务器时（经 Nginx 80 访问，同时通过 SSH 查询服务器 Redis 验证码）
powershell -ExecutionPolicy Bypass -File tools\perf\gen-tokens.ps1 -BaseUrl http://47.111.158.57 -RemoteSsh root@47.111.158.57 -SshKeyFile D:\java.pem

# 2. 运行（直连 8083；压本机 Nginx 用 -Jport=8088，压云服务器用 -Jhost=47.111.158.57 -Jport=80）
jmeter -n -t tools\perf\perf-read.jmx    -Jhost=localhost -Jport=8083 -l tools\perf\read-result.jtl
jmeter -n -t tools\perf\perf-seckill.jmx -Jhost=localhost -Jport=8083 -JvoucherId=102 -l tools\perf\seckill-result.jtl
```

- **登录态**：`gen-tokens.ps1` 走真实登录流程 `POST /user/code?phone=...` → 从 Redis db1 读 `login:code:{phone}` → `POST /user/login` → `GET /user/me` 取 `userId`，写入 `tools/perf/tokens-*.csv`（两列 `token,userId`，首行表头，计划里 `ignoreFirstLine=true`）。默认从 `13800000001` 起连续 80 个手机号，首次登录会自动注册用户；本地 Redis 非默认端口/路径可用 `-RedisPort/-RedisDb/-RedisCli` 指定。token 在 Redis 中有效期 36000 分钟，Redis 被清空或换库后需重新生成。CSV 已加入 `.gitignore`，不会提交 token。
- **秒杀券 id**：当前项目秒杀券为 `102 / 104 / 107 / 114 / 119`（库存 100 / 80 / 60 / 200 / 120），计划默认压 `102`。不要把 `voucherId` 换成不存在的券或普通券，否则 Redis 无 `seckill:stock:{id}`，会按库存不足处理。
- **重复跑秒杀**：一人一单标记 `seckill:order:{id}` 会在 15 秒超时关单后自动回补库存并清除，等待 15 秒即可复跑；也可手动执行 `redis-cli -p 6380 -n 1 DEL seckill:order:102` 与 `SET seckill:stock:102 100` 重置。瞬时冲击（TG09）会触发热点参数限流（同一券默认 20 QPS），属于预期行为。
- **压测 Nginx**：双实例共享同一 Redis db1，token 只需生成一次；`perf-read.jmx` 的 `/user/me` 依赖 `tokens-common.csv`，缺 token 会返回 401 并让 JSONPath 断言失败。

---

## 技术要点

### 秒杀：为什么这样设计

1. **用 Lua 而不是「查完再改」**：库存判断、一人一单判断、扣减、投递消息必须在 Redis 单线程内一次原子完成，否则高并发下判断与修改之间存在竞态。
2. **异步下单削峰**：Redis 预扣后立即返回 orderId，DB 操作交给 Stream 消费线程，把 RT 和 DB 压力从用户请求中剥离。
3. **为什么消费端还要三层**：Lua 只保证入口不超卖；消息可能重投（pending-list 补偿）、可能多实例并发消费，所以还需要 Redisson `userId + voucherId` 级锁、`user_id + voucher_id` 幂等查询、`stock > 0` 条件更新。
4. **为什么用延迟队列而不是定时扫表**：扫表有延迟且全表有压力；延迟队列到点按订单维度触发，天然精准。
5. **优雅停机**：`stopFlag + shutdown + awaitTermination`，让消费线程处理完当前消息再退出，避免关闭瞬间丢单。
6. **毒消息不能堵死队列头**：同一条消息每进一次 pending-list 重试就累加 `stream:orders:retry` 计数，超过 `hmdp.seckill.consumer.max-retry`（默认 3）后连同原始消息体、`retryCount`、`failedAt`、`sourceId` 转入 `stream.orders.dlq` 并 ACK 原消息；重试 Hash 整体 24 小时过期。消费组未创建时 `XREADGROUP` 报 `NOGROUP`，此时 PEL 必然为空，直接跳过而不是循环重试刷日志。排障入口：`XRANGE stream.orders.dlq - +`。

**已知边界（主动说明）：** Redis Lua 没有事务回滚——`xadd` 失败或进程在投递后崩溃时，预扣已生效但可能没有消息，由 `SeckillReconcileTask` 以 DB 为准定时对账收敛（宽限期 + CAS，误判窗口约两轮）；库存 key 不存在已做 nil 防护；`seckill:stock:{id}` 需预热；延迟队列 `order:timeout` 仍是单线程且无死信，关单异常只记日志不重试；死信流只做「安全转存」，没有自动回放与告警；延迟队列条目丢失导致的「漏关单」尚无兜底扫描任务。

### 缓存：三个经典问题与对应手段

| 问题 | 手段 | 关键细节 |
|---|---|---|
| 穿透 | Redis 空串，2 分钟 | 空值不写 L1：随机 id 不应占用 JVM 内存、挤掉热点 |
| 击穿 | 逻辑过期 + 锁异步重建 | 读请求返回旧值不阻塞；`SETNX + UUID` 抢锁，Lua 比对 value 释放防止误删；锁内双重检查 |
| 一致性 | 写逻辑过期新值 + Pub/Sub | afterCommit 写回新值（不删 key）、清 L1、广播；读命中过期标记立即返回新值并异步重建；Pub/Sub 可能丢，靠 L1 TTL 兜底 |

**设计取舍：**

- **写逻辑过期新值而不是删缓存**：删 key 会让并发读瞬间回源重建，产生空洞与旧值回填窗口；写「新值 + 已过期时间」保证读永远命中且立即看到新值，刷 TTL 交给抢锁线程。
- **缓存动作放在 afterCommit**：事务回滚就不该动缓存，避免「缓存已改、DB 回滚」的不一致。
- **选 Caffeine 而不是 Guava Cache / ConcurrentHashMap**：Guava 已停止演进；裸 `ConcurrentHashMap` 无容量上限、无淘汰、无过期，等于内存泄漏。
- **Pub/Sub 而不是 MQ**：本地缓存失效是「尽力而为、可丢、低延迟」的场景，丢一条的代价只是该实例在 TTL 内读旧值，不值得引入 MQ。

**一致性边界：** 更新前已启动的重建线程可能用旧值覆盖新标记（靠 TTL/下一轮更新收敛）；广播可能丢失，多实例 L1 最长 10 分钟脏数据（仅展示字段可接受，价格/库存类字段需缩短 TTL 或版本号拉取）；逻辑过期重建期间返回旧值。整体是**最终一致**，不是强一致。

### 稳定性：Sentinel 三层规则

| 规则 | 阈值 | 兜底 |
|---|---|---|
| 接口限流 | 200 QPS | `blockHandler` 返回统一限流文案 |
| 热点参数限流 | 按 `voucherId`，默认 20 QPS，热点商品 5 QPS | 提示「该商品太火爆」 |
| 熔断降级 | 慢调用比例 RT > 200ms 且占比 60%，或异常比例 50%，熔断 30 秒 | `fallback` 快速失败 |

单机限流，单实例生效即 200 QPS。HALF_OPEN 状态用真实请求探测，探测失败立即重新 OPEN。

### 可观测性：边界要清楚

- 这是**单应用的日志关联 + 消息透传**，不是分布式链路追踪——没有 span、采样、服务拓扑。
- MDC 基于 ThreadLocal，线程池 / MQ 天然丢失上下文，所以 traceId 必须随消息体走、消费端恢复、用完清理。
- 指标是懒注册的：首次事件发生后才会出现在 `/actuator/prometheus`，不是配置未生效。
- 只做到指标暴露，没有 Grafana 面板与告警规则。

---

## 快速开始

### 环境要求

| 组件 | 要求 |
|---|---|
| JDK | 8（项目编译目标）；压测工具需 11+ |
| MySQL | 5.x / 8.x / 9.x，导入 `src/main/resources/db/farm_groupbuy.sql`（内含建库语句；脚本已设 `SESSION sql_mode` 兼容 8/9 默认严格模式） |
| Redis | **5.0+**（Stream 是 5.0 特性，3.x 会导致秒杀消费链路不可用）；项目使用 **db1** 独立库号，与其他本地项目隔离 |

### 启动（本地）

```powershell
# 1. 导入 SQL（建库 farm_groupbuy + 表结构 + 农场/券/秒杀数据）
mysql -uroot -p123456 < src\main\resources\db\farm_groupbuy.sql

# 2. 预热 Redis db1：秒杀库存 + Stream 消费组（非常重要！）
redis-cli -n 1 SET seckill:stock:102 100
redis-cli -n 1 SET seckill:stock:104 80
redis-cli -n 1 SET seckill:stock:107 60
redis-cli -n 1 SET seckill:stock:114 200
redis-cli -n 1 SET seckill:stock:119 120
redis-cli -n 1 XGROUP CREATE stream.orders g1 0 MKSTREAM

# 3. 修改 src/main/resources/application.yaml 中的 MySQL / Redis 连接（如有需要）
# 4. 启动（默认端口 8083）
mvn spring-boot:run

# 5. 验证
curl.exe -s http://localhost:8083/shop/1
curl.exe -s http://localhost:8083/actuator/health
curl.exe -s http://localhost:8083/actuator/prometheus | Select-String "hmdp_seckill"
# 浏览器打开前端
start http://localhost:8083/
```

**为什么必须预热？** `seckill.lua` 在 `seckill:stock:{id}` 不存在时会按「库存不足」处理；直接 SQL 插入秒杀券不会写 Redis。也可以改用接口创建秒杀券（`POST /voucher/seckill`，会自动写入 `seckill:stock:{id}`）。消费组 `g1` 未创建时日志会提示 `NOGROUP`，按上面 `XGROUP CREATE` 初始化即可。

> **本机 Redis 版本提示：** 若 6379 被旧版 Redis 占用（例如 Incredibuild 自带的 3.2.100，不支持 Stream），可另起一个 5.0+ 实例（如 `D:\Redis-6.2.10-Windows-x64-msys2\redis-server.exe --port 6380 --bind 127.0.0.1`），预热命令加 `-p 6380`，启动加 `--spring.redis.port=6380`。否则秒杀消费线程会打一条告警后退出（读接口与登录不受影响），秒杀下单不可用。

> **Windows 一键启动（本机已配好）：** 双击项目根目录 `start-local.bat`，自动按序启动 Redis 6.2（6380）→ 预热 db1 → 启动 8083/8084 双实例（javaw 后台运行，日志分别在 `logs\` 与 `logs\8084\`，Stream 消费者名分别为 `c1-8083` / `c1-8084`）→ 打开 http://localhost:8083/ ；`stop-local.bat` 停止 8083、8084 与 6380。脚本内含本机 JDK 与 Redis 的绝对路径，换机器需按实际路径修改。

### 云服务器 / Docker 一键部署（双实例 + Nginx 负载均衡）

整套栈：MySQL 5.7（首次启动自动导入 `farm_groupbuy.sql`）→ Redis 6.2（`redis-init` 一次性容器自动预热 db1 秒杀库存与消费组 g1）→ 应用双实例 8083/8084（共享 MySQL/Redis，Stream 消费者名分别为 `c1-8083` / `c1-8084`）→ Nginx 对外 80 端口轮询负载均衡。

Linux 云服务器（安全组放行 TCP 22 与对外 HTTP 端口，默认 80）上传项目后一键部署：

```bash
bash deploy-cloud.sh
# 可选：自定义对外端口与数据库密码（首次初始化数据卷前设置）
# HTTP_PORT=8088 MYSQL_ROOT_PASSWORD='YourStrongPwd' bash deploy-cloud.sh
```

脚本会检查/安装 Docker、构建镜像、`docker compose up -d --build` 并等待健康检查通过，最后输出访问地址；也可手动执行 `docker compose up -d --build`。宿主机日志目录为 `logs/8083`、`logs/8084`，MySQL/Redis 不对外暴露端口。

---

## 相对原始 Demo 的改动清单

**零改动（核心业务代码全部原样保留）：** `controller/`、`service/` 及 `impl/`、`utils/`、`entity/`、`dto/`、`mapper/`、`listener/`、`seckill.lua` 等全部 Lua 脚本、全部接口路径与返回结构。

只改了"外壳"：

| 文件 | 改动 |
|---|---|
| `pom.xml` | artifactId/name 改为 `farm-groupbuy`，描述改为农产品团购 |
| `application.yaml` | 端口 8081→**8083**；库名 `hmdp`→**`farm_groupbuy`**；应用名 `farm-groupbuy`；新增 `spring.redis.database: 1` |
| `config/RedissonConfig.java` | 新增 `spring.redis.database` 读取并 `setDatabase`（本项目所有 Redis 访问都走该 Redisson 连接工厂，不设置则 db1 不生效） |
| `config/MvcConfig.java` | 登录拦截器放行静态资源（`/`、`/index.html`、`/favicon.*`、`/css/**`、`/js/**`、`/images/**`、`/error`）与 `/voucher/list/**`（团购套餐公开展示） |
| `logback-spring.xml` | 日志文件名 `hmdp*`→`farm-groupbuy*` |
| `Dockerfile` / `docker-compose.yml` | 镜像/容器/jar 名、端口 8083、库名 farm_groupbuy、`SPRING_REDIS_DATABASE=1`；修正原项目 `mavem-settings.xml` 拼写（已改名 `maven-settings.xml`） |
| `db/farm_groupbuy.sql`（新） | 表结构完全不变；数据换为 10 个农产品分类、14 个农场、19 张团购/秒杀券（券 id 从 **101** 起，避开原项目 id 段防止共用 Redis 时 key 冲突）、5 张秒杀券库存、4 篇农场食记；tb_user 1005 条用户数据原样保留；头部加建库语句、尾部加 Redis 预热命令 |
| `static/`（新） | 原生前端：首页/农场详情/秒杀专场/我的订单/登录弹窗，本地 SVG 插画 |
| `README.md` | 重写为农产品团购版本文档 |

> 说明：`hmdp.*` 配置前缀、Java 包名 `com.hmdp`、表名 `tb_shop`/`tb_voucher` 均未改动，以保证核心代码零回归。
> 未改动但须知：验证码错误时后端返回的错误文案仍为原项目的 `sb`，前端已兜底显示为「验证码错误或已过期」。

---

## 项目结构

```
src/main/java/com/hmdp/
├── config/          # Caffeine、Redisson（含 db 库号）、Sentinel、Redis Pub/Sub、TraceIdFilter、业务指标
├── controller/      # 农场（shop）、秒杀、订单、食记、关注、上传
├── service/         # 对账任务 SeckillReconcileTask、超时关单 OrderTimeoutService
├── service/impl/    # 业务实现：秒杀下单与消费线程（重试计数/死信）、三级缓存读写
├── listener/        # Redis 广播监听：删除本机 L1
├── utils/           # CacheClient（逻辑过期 + 锁）、RedisConstants、TraceContext、分布式锁
└── mapper/          # MyBatis-Plus Mapper
src/main/resources/
├── static/          # 农产品团购前端（index.html / css / js / images/farm/*.svg）
├── seckill.lua      # 秒杀原子脚本（扣减 + 投递，含 traceId）
├── restore_seckill.lua  # 关单回补库存/标记
├── unlock.lua       # 锁安全释放
├── logback-spring.xml
└── db/farm_groupbuy.sql  # 建库 + 建表 + 农产品示例数据 + Redis 预热提示
tools/
├── ShopBench.java   # 零依赖压测客户端
├── bench.ps1        # A/B 压测脚本（默认目标 http://localhost:8083/shop/1）
└── perf/            # JMeter 模块压测（默认 8083，可用 -Jhost/-Jport/-JvoucherId 覆盖）
    ├── perf-read.jmx
    ├── perf-seckill.jmx
    └── gen-tokens.ps1  # 批量登录生成 tokens-*.csv（token,userId）
nginx/
├── farm-groupbuy.conf  # 本机 Windows Nginx 负载均衡配置（监听 8088）
└── docker.conf         # 容器内 Nginx 配置（80 端口轮询 app1/app2）
deploy-cloud.sh         # 云服务器一键部署脚本
```

---

## 后续规划

- 为超时关单增加兜底扫描任务：Redisson 延迟队列条目丢失（如整机断电）时，按 `status=1 AND create_time < now-15s` 补关单。
- 死信流转存 + 指标已就绪，下一步升级为「自动回放 + 告警」。
- 关单状态机目前只有 `1 → 3`，缺少支付回调、退款等完整流转；前端「我的订单」目前为浏览器本地记录，后续可加订单查询接口。
- 增加团购套餐（普通券）在线下单与核销流程。
- 引入 Grafana 面板与告警规则，把已暴露的指标真正用起来。
