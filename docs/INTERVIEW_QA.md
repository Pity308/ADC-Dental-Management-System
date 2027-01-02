# ADC 牙科连锁信息管理系统 —— Java 后端 / 全栈面试深挖问答（INTERVIEW_QA）

> 面向 **Java 后端开发 / 全栈开发** 实习面试，围绕本仓库真实落地代码整理高频深挖题与答题框架（**所有方案与数据均对应仓库源码与实测结果**）。

---

## 一、核心并发与数据一致性（高频必问）

### Q1：预约同一牙医同一时段怎么防并发撞车？为什么不用「先查后写 + 分布式锁」，而用 PostgreSQL GiST 排他约束？
- **业务本质**：预约冲突不是「等值唯一键」，而是**时间区间重叠**（例如 09:00–10:00 的 60 分钟洁牙，与 09:30–10:00 的复查有交集 `[09:30, 10:00)`），传统 `UNIQUE(employee_id, appointment_time)` 根本挡不住。
- **为什么不靠应用层先查后写**：在 `READ COMMITTED` 下两个并发事务同时 `SELECT` 都会看到「空闲」，随后同时 `INSERT` 造成双约。
- **为什么不单独依赖 Redis 分布式锁**：
  1. 分布式锁锁的是「时间点」还是「牙医整天」？按时间点锁挡不住跨格重叠，按牙医锁又把不冲突的早晚时段全串行化；
  2. Redis 主从切换或 GC STW 过期仍存在锁失效窗口，**数据库约束才是最终一致性的铁底线**。
- **本系统解法**：
  - 在 `appointment` 表建 PostgreSQL `btree_gist` 排他约束（`V1__init.sql`）：
    ```sql
    EXCLUDE USING gist (
      employee_id WITH =,
      tsrange(appointment_time, appointment_time + (expected_minutes * INTERVAL '1 minute'), '[)') WITH &&
    ) WHERE (status <> '已取消');
    ```
  - 特性：半开区间 `[)` 保证 09:00–09:30 与 09:30–10:00 相邻不冲突；部分条件 `WHERE (status <> '已取消')` 使取消后的时段自动释放；Service 捕获 `DataIntegrityViolationException` 中的 `ex_appointment_no_overlap` 精准转成 `409 Conflict` 提示前台重选。

---

### Q2：如果换成 MySQL 8，没有 GiST 排他约束该怎么实现预约防撞车？
- **MySQL 备选方案对比**（面试官很爱把 PG 项目拉回 MySQL 追问）：
  1. **槽位拆分表 + 唯一索引**（最推荐）：因为本系统最小粒度是 30 分钟，建子表 `appointment_slot(employee_id, slot_start)` 并加 `UNIQUE(employee_id, slot_start)`，60 分钟的预约在同一事务里插入 2 行（09:00、09:30），任意一格撞键触发唯一冲突整事务回滚；
  2. **按 `(employee_id, work_date)` 悲观锁串行化**：先 `SELECT ... FROM dentist_schedule WHERE employee_id=? AND work_date=? FOR UPDATE`，再查重叠并插入（锁粒度为「牙医×天」，并发度低于槽位表但实现简单）。

---

### Q3：预约单号与结算单号如何避免并发重号？`pg_advisory_xact_lock` 和普通行锁有什么区别？
- 单号规则：`诊所代码 + yyyyMMdd + 四位流水`（如 `GZTH202701020001`）。
- 当天第 1 单时数据库里**还没有任何行可以 `FOR UPDATE`**，普通行锁无法加在不存在的行上（MySQL 会退化为 Gap Lock 甚至死锁）。
- 本系统在事务内先执行 `SELECT pg_advisory_xact_lock(hashtext('appointment_no:' || prefix))` 串行化同一「诊所 + 日期」的取号，再 `MAX + 1`，并以 `UNIQUE(appointment_no)` 兜底；**事务提交/回滚时咨询锁自动释放**，无死锁残留风险，也不引入额外发号表。

---

### Q4：PostgreSQL MVCC 和 MySQL InnoDB MVCC 有什么核心区别？（PG 项目必问八股）
| 维度 | PostgreSQL MVCC | MySQL InnoDB MVCC |
|---|---|---|
| **旧版本存放在哪** | 直接存在**主表堆页（Heap）**里，通过元组头 `xmin` / `xmax` 标识创建与删除事务 ID（多版本行内并存） | 主表只保留**最新版本**，旧版本链式存放在 **Undo Log** 里，通过 `DB_TRX_ID` + `DB_ROLL_PTR` 回溯 |
| **UPDATE 开销与写放大** | 每次 `UPDATE` 本质是 `INSERT` 新元组 + 标记旧元组 `xmax`，若改到索引列需同步更新所有二级索引（HOT 优化可缓解非索引列更新） | 原地更新聚簇索引，二级索引无需跟着重写（除非索引列本身变更） |
| **空间回收机制** | 依赖 **`VACUUM` / `autovacuum`** 清理死元组，长期大事务会导致表膨胀（Bloat）与事务 ID 回卷风险 | 依赖后台 **Purge 线程** 异步回收不再被任何 ReadView 需要的 Undo Log |
| **默认隔离级别与幻读** | 默认 **`READ COMMITTED`**；`REPEATABLE READ` 基于快照隔离（Snapshot Isolation）天然无幻读（但存在写偏斜，需 `SERIALIZABLE` SSI 或排他约束/行锁防御） | 默认 **`REPEATABLE READ`**；快照读靠 MVCC，当前读靠 **Next-Key Lock（行锁 + 间隙锁）** 解决幻读 |

---

### Q5：收款与红冲场景如何防重复入账（幂等）和并发双击丢更新（Lost Update）？
- **曾经真实踩过的坑**：
  - 早期实现 `recordPayment()` 是普通 `SELECT` → Java 内存计算 `paidAmount + amount` → `UPDATE statement`，也没有落 `gateway_txn_no`；高并发双击收款会导致两个请求读到旧的 `paid_amount`，回写覆盖丢更新，同时 `payment` 表多插流水导致账实不平。
- **修复后的三重防线**（`StatementService.java` + `StatementMapper.xml`）：
  1. **行级排他锁串行化**：在 `@Transactional` 内先执行 `SELECT ... FROM statement s ... WHERE s.statement_id = ? FOR UPDATE OF s`（注意 PostgreSQL 含 `LEFT JOIN` 时必须指定 `OF s`，否则报错）；
  2. **凭据号幂等校验**：接收请求体 `gatewayTxnNo` 或请求头 `Idempotency-Key`（前端收银台自动生成防重凭据号），持锁后先查 `payment.gateway_txn_no`——同单重放直接幂等返回当前结算单，跨单冒用抛 `409 Conflict`；
  3. **数据库唯一约束兜底**：`payment(gateway_txn_no) UNIQUE` 与 `statement(reversal_of_id) UNIQUE` 保证极端情况下底层也绝不重复落账。

---

## 二、Redis 缓存与限流设计

### Q6：本项目怎么接入 Redis？如何防缓存穿透、击穿、雪崩与数据库脏读？
- **真实业务落点**（不硬凑）：
  1. **高频读接口 Cache-Aside**（`ReadCacheService.java`）：`GET /api/availability`（60s）、`GET /api/dentist-cards`（120s）、`GET /api/clinics` & `GET /api/treatment-items`（300s）。
  2. **防穿透**：空列表 `[]`（如某天无排班或时段已满）同样缓存，配 20s 短 TTL。
  3. **防雪崩**：TTL 叠加 `0~25%` 随机抖动打散过期峰值。
  4. **防击穿**：64 桶分段 `ReentrantLock` 做单机 singleflight + 锁内双检 Redis，避免热点 Key 失效瞬间把数据库打满。
  5. **防先删缓存导致的脏读覆盖**：在 `@Transactional` 写操作（新建/改写预约、修改诊所/牙医档案）中通过 `TransactionSynchronizationManager.registerSynchronization(... afterCommit())` 在**事务真正提交后**用非阻塞 `SCAN` 游标精准删除对应日期/前缀缓存，绝不使用阻塞 Redis 单线程的 `KEYS *`。
  6. **优雅降级**：Redis 不可达时捕获异常并自动回源 PostgreSQL，业务零报错；`/api/health/cache` 暴露实时命中率与连接状态。

### Q7：短信验证码防刷为什么要用 Redis + Lua 滑动窗口，而不用 Java 内存 Map？
- **旧实现问题**：早期用两个 `ConcurrentHashMap`（`codes` / `lastSentAt`）存验证码与上次发送时间——存在**三大缺陷**：① 无过期清理，公开接口被刷随机手机号会无限吃内存导致 OOM；② `get` 后 `put` 非原子，并发瞬间可同时放行多条；③ 多实例部署下限流失效。
- **现实现（`SmsCodeService.java`）**：
  - 使用单条 **Redis Lua 原子脚本**操作 ZSET 滑动窗口（`adc:sms:rl:{phone}`）：在一次原子执行内完成 `ZREMRANGEBYSCORE` 清理过期点 → 检查 60s 冷却间隔 → 检查 1 小时次数上限（默认 5 次）→ `ZADD` + `PEXPIRE` + `SET code EX 300`；
  - 校验验证码同样用 **Lua 比对并删除**，确保一个验证码在高并发下最多消费一次（防重放）；
  - Redis 故障时自动降级到带 `ConcurrentHashMap.compute` 原子限流与 10,000 条硬上限的有界 TTL 本地缓存。

---

## 三、鉴权、安全与真实修坑复盘（极加分！）

### Q8：为什么不引入整套 Spring Security，而是手写 HMAC 票据 + 拦截器 + `@RequireRole`？有没有遇到坑？
- **权衡理由**：系统角色固定为前台 / 牙医 / 总部三类 + 患者端小程序两套独立体系，用 `BCryptPasswordEncoder` + 双密钥 `HmacSHA256` 票据 + 两条隔离拦截器（`StaffAuthInterceptor` 管 `/api/**`，`WxAuthInterceptor` 管 `/api/wx/**`）代码不足 300 行、无隐式 FilterChain 黑盒，且患者端所有接口一律从票里解 `openid` 反查患者，接口不接 `patientId`，从结构上杜绝 IDOR。
- **真实修过的 4 个安全与工程深坑（面试杀手锏）**：
  1. **`ThreadLocal` 在 403 下的线程污染 Bug**：Spring MVC **只对 `preHandle` 返回 `true` 的拦截器回调 `afterCompletion`**。早期在 `@RequireRole` 校验前就调用了 `StaffContext.set(principal)`，当角色不符抛 403 时跳过了 `afterCompletion` 的 `clear()`，导致 Tomcat 工作线程残留上个员工身份，可能污染后续 `@PublicApi` 审计操作者。修复：把 `StaffContext.set` 移到全部校验通过之后，且在拦截器入口做防御性 `clear()`。
  2. **无状态票据无法即时吊销**：给 `StaffAuthInterceptor` 增加 30s Redis 缓存的 `user_account.status` 启用态校验，停用账号最多 30s 内彻底失效，不再维持 12 小时。
  3. **员工端横向越权与前台病史隔离**：收口 `VisitController` / `AppointmentController`，牙医查改单条预约或就诊记录强校验 `employeeId == principal.employeeId()`；前台开单列表自动将 `chiefComplaint` / `diagnosis` 置空脱敏。
  4. **小程序云函数路径收口 & CSV 公式注入防护**：云函数 `adcApi` 收窄白名单到患者端前缀并拦截 `..` 路径穿越；CSV 导出对非数值的 `= / + / - / @` 开头字符串前置单引号中和（同时保留真实负额金额如 `-380.00`）。

### Q9：代码审计中还修复过哪些高危业务 Bug？（体现你的工程严谨度）
1. **财务报表红冲双倍扣减 Bug**（`ReportMapper.xml`）：原单红冲后状态变为 `'已红冲'`，报表原 SQL `WHERE status IN ('已出具','待支付','已结算')` 漏掉了 `'已红冲'`，导致原单 `+1000` 被过滤而负额红字单 `-1000` 被计入，结果抵销成了 `-1000`。补上 `'已红冲'` 后严格归零，并补全 `StatementMapper.insert` 漏存的 `payment_method / payment_time`。
2. **`@Transactional` 误贴到只读查询方法**（`VisitService.java`）：`start()` 开诊方法因代码重构插入只读方法导致 `@Transactional` 落到了 `ledger()` 上，开诊写库与审计失去原子性；已归位并补齐并发 `appointment_id` 唯一冲突转 `409`。
3. **定时任务 `NightlyNoShowJob` 误杀已看诊预约**（`AppointmentMapper.xml`）：原 `findOverdue` SQL 漏了 `AND NOT EXISTS (SELECT 1 FROM visit v WHERE v.appointment_id = a.appointment_id)`，导致牙医已开诊但前台忘点到诊的预约会在 00:05 被误判为未到诊；已补全关联过滤并用 `WHERE status = '待就诊'` 条件更新防并发覆盖。
4. **N+1 查询消除**：`VisitService`、`StatementService.ofPatient`、`PatientSelfService.myAppointments` 原在 `for` 循环中逐条查子表，全部改为 `WHERE id IN (...)` 一次批量查询回填。

---

## 四、实测验收与压测数据（Java 21 + PostgreSQL 16 + Redis 7）

| 验证维度 | 实测指标 |
|---|---|
| **JUnit 5 单元 + 真实库并发集成测试** | **13 / 13 全部通过（0 失败，11.3s）**：7 项纯单测 + 6 项真实 PG 16 & Redis 7 并发/财务/越权/缓存集成测试 |
| **前端生产构建（`vue-tsc --noEmit && vite build`）** | **0 errors，1.12s 打包完成** |
| **全套接口冒烟测试（4 套脚本）** | **116 / 116 项断言全部通过**（权限 32/32、档案 43/43、运维红冲 29/29、小程序 12/12） |
| **50 并发抢同一牙医时段（GiST 排他约束）** | **1 次 `201` / 49 次 `409` / 0 次 `5xx`**，总耗时 **191.5ms**（P50 148.5ms / P95 180.8ms），0 撞车 |
| **`GET /api/availability` 读压测（PG vs Redis）** | 冷查 PG **184.7 QPS** → Redis Cache-Aside（12 并发 300 次）**1,268.4 QPS（6.9× 提升）**，P50 **8.36ms** / P95 **15.65ms**，命中率 **92.7%**（`fallbackErrors=0`） |
| **10 并发突发发码（Redis Lua 滑动窗口）** | **1 次 `200` / 9 次 `429`**，原子零超放 |
