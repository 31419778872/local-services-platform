# 黑马点评 · 本地生活服务平台（hm-dianping）

基于 Spring Boot + Redis 的本地生活服务平台，包含商户查询、优惠券秒杀、订单、评价等模块。

项目在教程基础版本上重点做了三件事：**秒杀链路的高并发一致性**、**商铺查询的多级缓存**、**服务可观测性**，并用真实压测和排障记录验证了实现。

---

## 项目介绍

本地生活类业务的典型特征是「读多写少 + 热点集中 + 瞬时高并发」：商铺详情会被反复读取，秒杀券开抢瞬间请求量是平时的几个数量级。围绕这两个矛盾，项目做了如下建设：

| 方向 | 解决的问题 | 核心手段 |
|---|---|---|
| 秒杀链路 | 超卖、重复下单、DB 被打穿 | Redis Lua 原子预扣与投递（含 traceId）→ Stream 异步下单 → 消费端多层兜底 → 定时对账校准 |
| 多级缓存 | 读性能与多实例缓存一致性 | Caffeine → Redis → MySQL 三级读取，逻辑过期 + 锁重建，更新写逻辑过期新值 + Pub/Sub 广播 |
| 稳定性 | 流量突刺、下游抖动 | Sentinel 接口限流 + 热点参数限流 + 熔断降级 |
| 可观测性 | 异步链路问题难以定位 | MDC traceId 全链路串联 + Actuator/Prometheus 业务指标 |

功能模块：商户/商铺查询与更新、优惠券秒杀下单、订单超时关单、探店笔记与点赞、关注与 Feed 流、用户登录（Redis 共享会话）。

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

---

## 技术架构

### 整体结构

```mermaid
flowchart TB
    C["客户端 / 压测工具"] --> A["应用实例 A :8081"]
    C --> B["应用实例 B :8082"]
    A --> R[("Redis<br/>缓存 · 分布式锁 · Stream · 会话")]
    B --> R
    A --> M[("MySQL<br/>tb_shop · tb_voucher_order")]
    B --> M
    A --> P["Actuator / Prometheus"]
    B --> P
    A -.-> D["Sentinel Dashboard :8080"]
    B -.-> D
```

双实例部署，会话与业务数据都在 Redis 中共享：同一 token 在 A 实例登录后可直接访问 B 实例。每个实例的 Sentinel 客户端 command center 端口分别为 8720 / 8721。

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
    Q --> DL["Redisson 延迟队列 15s"]
    DL --> CL["未支付：status 1 → 3<br/>Lua 回补 Redis 库存/标记"]
    CL --> DB
    CL --> RC["SeckillReconcileTask<br/>DB 为准定时对账"]
```

**五层防护依次挡什么：**

| 层 | 手段 | 挡住的问题 |
|---|---|---|
| 入口 | Sentinel 三类规则 | 刷接口、单个商品被打爆、下游变慢拖垮线程池 |
| Redis | Lua 原子脚本（扣减与投递一体） | 超卖、重复下单（入口层）、扣了库存没消息 |
| 消费 | Stream 消费组 + Redisson 锁 + 有效订单幂等 + `stock > 0` 条件更新 | 消息重投、多实例并发消费、DB 扣成负数 |
| 兜底 | Redisson 延迟队列关单 + Lua 回补库存/标记 | 未支付订单长期占用库存 |
| 对账 | `SeckillReconcileTask` 以 DB 为准校准 | 消息彻底丢失、消费静默降级导致的长期偏差 |

### 商铺查询三级缓存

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
- **自定义指标**：`hmdp_seckill_requests_total`（标签 `result=created/out_of_stock/duplicate`）、`hmdp_seckill_blocked_total`（标签 `type=FlowException/...`）、`hmdp_seckill_reconcile_total`（标签 `action=marker_added/marker_removed/stock_fixed`）。标签只放有限枚举，避免基数爆炸。
- **日志**：Logback 按天滚动，ERROR 独立落盘。

---

## 压测数据

商铺查询接口的 A/B 对照实验，两组仅差一个配置开关（`hmdp.cache.local.enabled`），其余条件完全相同：

```powershell
# A 组：开启 L1（默认）      B 组：关闭 L1
mvn spring-boot:run          mvn spring-boot:run -Dspring-boot.run.arguments=--hmdp.cache.local.enabled=false
```

| 指标 | L1 开启 | L1 关闭 | 变化 |
|---|---|---|---|
| Redis GET（每轮 2400 请求） | 0（仅预热回源 1 次） | 2500 | **-100%** |
| QPS | 3934 | 3270 | **+20.3%** |
| 平均耗时 | 2.00 ms | 2.41 ms | -17.0% |
| P95 | 4.93 ms | 6.20 ms | -20.5% |
| P99 | 8.80 ms | 11.39 ms | **-22.7%** |

**口径说明（重要）：**

- 压测在本机完成，客户端 / 应用 / Redis / MySQL 同机部署，Redis 往返延迟远低于生产环境，因此耗时收益被低估——L1 真正省掉的是生产环境的网络 RTT。
- 8 线程 × 300 次 = 2400 次请求，热点 key，预热 100 次后计量，每组连续 3 轮取中位数，关闭 DEBUG 日志。
- Redis GET 2500 = 100 次预热 + 2400 次正式请求（L1 关闭时每请求一次 GET）。
- 秒杀接口**没有**压测数据，不做 QPS / RT 宣称。

压测工具位于 `tools/ShopBench.java`（JDK 11+ 单文件源码启动，零外部依赖）与 `tools/bench.ps1`。

---

## 技术要点

### 秒杀：为什么这样设计

1. **用 Lua 而不是「查完再改」**：库存判断、一人一单判断、扣减、投递消息必须在 Redis 单线程内一次原子完成，否则高并发下判断与修改之间存在竞态。
2. **异步下单削峰**：Redis 预扣后立即返回 orderId，DB 操作交给 Stream 消费线程，把 RT 和 DB 压力从用户请求中剥离。
3. **为什么消费端还要三层**：Lua 只保证入口不超卖；消息可能重投（pending-list 补偿）、可能多实例并发消费，所以还需要 Redisson 用户级锁、`user_id + voucher_id` 幂等查询、`stock > 0` 条件更新。
4. **为什么用延迟队列而不是定时扫表**：扫表有延迟且全表有压力；延迟队列到点按订单维度触发，天然精准。
5. **优雅停机**：`stopFlag + shutdown + awaitTermination`，让消费线程处理完当前消息再退出，避免关闭瞬间丢单。

**已知边界（主动说明）：** Redis Lua 没有事务回滚——`xadd` 失败或进程在投递后崩溃时，预扣已生效但可能没有消息，由 `SeckillReconcileTask` 以 DB 为准定时对账收敛（宽限期 + CAS，误判窗口约两轮）；库存 key 不存在已做 nil 防护；`seckill:stock:{id}` 需预热；Stream 与延迟队列均为单消费线程且无死信，一条毒消息会阻塞队列头；延迟队列条目丢失导致的「漏关单」尚无兜底扫描任务。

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

单机限流，全局容量 = 单机阈值 × 实例数（200 × 2 = 400）。HALF_OPEN 状态用真实请求探测，探测失败立即重新 OPEN。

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
| MySQL | 5.x，导入 `src/main/resources/db/hmdp.sql` |
| Redis | **5.0+**（Stream 是 5.0 特性，3.x 会导致秒杀消费链路不可用） |
| Sentinel Dashboard | 可选，1.8.8，默认 8080 |

### 启动

```powershell
# 1. 修改 src/main/resources/application.yaml 中的 MySQL / Redis 连接
# 2. 启动
mvn spring-boot:run

# 3. 验证
curl.exe -s http://localhost:8081/shop/1
curl.exe -s http://localhost:8081/actuator/health
curl.exe -s http://localhost:8081/actuator/prometheus | Select-String "hmdp_seckill"
```

### 双实例（验证本地缓存广播与会话共享）

```powershell
mvn spring-boot:run
mvn spring-boot:run -Dspring-boot.run.jvmArguments="-Dserver.port=8082 -Dcsp.sentinel.api.port=8721"
```

---

## 项目结构

```
src/main/java/com/hmdp/
├── config/          # Caffeine、Redisson、Sentinel、Redis Pub/Sub、TraceIdFilter、业务指标
├── controller/      # 商铺、秒杀、订单、笔记、关注、上传
├── service/         # 对账任务 SeckillReconcileTask、超时关单 OrderTimeoutService
├── service/impl/    # 业务实现：秒杀下单与消费线程、三级缓存读写
├── listener/        # Redis 广播监听：删除本机 L1
├── utils/           # CacheClient（逻辑过期 + 锁）、RedisConstants、TraceContext、分布式锁
└── mapper/          # MyBatis-Plus Mapper
src/main/resources/
├── seckill.lua      # 秒杀原子脚本（扣减 + 投递，含 traceId）
├── restore_seckill.lua  # 关单回补库存/标记
├── unlock.lua       # 锁安全释放
├── logback-spring.xml
└── db/hmdp.sql      # 建表与初始数据
tools/
├── ShopBench.java   # 零依赖压测客户端
└── bench.ps1        # A/B 压测脚本
```

---

## 后续规划

- 为超时关单增加兜底扫描任务：Redisson 延迟队列条目丢失（如整机断电）时，按 `status=1 AND create_time < now-15s` 补关单。
- 关单状态机目前只有 `1 → 3`，缺少支付回调、退款等完整流转。
- 引入 Grafana 面板与告警规则，把已暴露的指标真正用起来。
