# ADC 牙科连锁信息管理系统（Spring Boot 3 + MyBatis + PostgreSQL 16 + Redis 7 + Vue 3 + 微信小程序）

> 面向连锁口腔诊所（安德鲁牙科连锁 ADC：底层按广东省 15 家连锁门店建模，演示期经 V16/V17 迁移收口为广州天河店 1 家对外营业，其余 14 家软停业保留历史外键与报表完整）的一体化信息管理系统：**员工端工作台（前台 / 牙医 / 总部三角色）+ 患者端微信小程序 + 对外官网门户 + 后端 REST API**，覆盖「患者建档 → 预约 → 到诊 → 就诊治疗 → 收费结算 → 经营报表」完整业务链。
>
> 后端 **Java 21 + Spring Boot 3.3.5 + MyBatis 3 + PostgreSQL 16 + Redis 7 + Flyway（V1–V23，23 张表）**；员工端 **Vue 3 + TypeScript + Vite + Pinia**；患者端**原生微信小程序**（微信云开发云函数白名单透明转发，免备案域名）；部署 **Docker Compose（四容器：web / api / db / redis）+ nginx**。重点攻克 **预约时段并发排他（PostgreSQL GiST 排他约束兜底，50 并发 1 胜 49 个 409、0 撞车）**、**单号生成串行化（事务级咨询锁 + 唯一约束双保险）**、**Redis Cache-Aside 事务提交后失效（读吞吐 1,268 QPS，6.9× 提升）+ Lua 滑动窗口防刷限流**、**双通道 HMAC 票据 + 账号启用态校验 + 横向越权（IDOR）防护** 与 **资金链路可追溯（价目快照 / `FOR UPDATE` 行锁防丢更新 / `gateway_txn_no` 收款幂等 / 红冲负额单严格归零）**。
>
> **在线演示**：<http://47.111.70.208:8080/> —— 员工端演示账号 `demo` / `123456`，操作路线见 [SYSTEM.md](./SYSTEM.md)；深度架构与面试复盘见 [docs/INTERVIEW_QA.md](./docs/INTERVIEW_QA.md)。

---

## 一、核心业务与系统架构

```mermaid
flowchart LR
    subgraph Client["入口"]
        Web["员工端 Web<br/>Vue 3 + TS + Vite（三工作台）"]
        Mini["患者端小程序<br/>原生微信小程序"]
        Portal["官网门户 / 在线预约"]
    end
    Web --> Nginx["nginx：静态托管 + /api 反代"]
    Portal --> Nginx
    Mini -->|"云函数 adcApi（只放行 /api/）"| API
    Nginx -->|"/api"| API["Spring Boot 3.3.5 + MyBatis 3<br/>Controller → Service → Mapper"]
    API --> Auth["鉴权拦截器<br/>员工 HMAC 票据 + 患者 openid 票据<br/>@RequireRole / @PublicApi"]
    Auth --> Svc["Service 层（事务边界、审计、规则）"]
    Svc --> DB[("PostgreSQL 16<br/>Flyway V1–V23 · 23 张表<br/>GiST 排他约束 / 咨询锁 / FOR UPDATE")]
    Svc --> Redis[("Redis 7<br/>Cache-Aside 缓存 + Lua 限流<br/>（不可用时自动优雅降级）")]
    Svc --> Job["NightlyNoShowJob<br/>每日 00:05 逾期未到诊判定"]
    Svc --> Audit["audit_log（与业务同事务）"]
```

### 预约 / 就诊状态机

```mermaid
stateDiagram-v2
    [*] --> 待就诊: 选定牙医与时段（排他约束兜底，冲突返回 409）
    待就诊 --> 已就诊: 前台到诊登记（状态唯一改写入口）
    待就诊 --> 未到诊: 每日 00:05 批处理 / 手工补跑（超时 15 分钟 + 预计时长）
    待就诊 --> 已取消: 前台取消（须填原因）/ 小程序距开始 ≥ 24 小时自助取消
    已就诊 --> [*]
    未到诊 --> [*]
    已取消 --> [*]
```

> 取消率口径固定为 `(未到诊 + 已取消) / (已就诊 + 未到诊 + 已取消)`；散客（无预约单）不进该口径。结算单状态：`待出具 → 已出具 → 待支付 → 已结算 → 已红冲`（红冲另开一张负额红字单指回原单，原单与红字单自然抵销）。

---

## 二、核心技术栈与工程亮点

### 核心技术栈清单

| 层级 | 技术选型 | 在本项目中的落地场景 |
|---|---|---|
| 核心框架 | **Java 21 / Spring Boot 3.3.5 / Spring MVC / Validation** | `record` DTO、`@RestControllerAdvice` 统一异常结构、`@Scheduled` 定时任务、`@Transactional` 事务边界 |
| 持久层与缓存 | **MyBatis 3.0.3（XML Mapper）/ HikariCP / Flyway / PostgreSQL 16 / Redis 7** | 23 张表、GiST 排他约束、`pg_advisory_xact_lock` 咨询锁、`FOR UPDATE OF` 行锁、批量回填消 N+1；Redis Cache-Aside（防穿透/击穿/雪崩 + 事务提交后 `SCAN` 失效）+ Lua 滑动窗口验证码限流 |
| 认证与权限 | **BCrypt（spring-security-crypto）/ HMAC-SHA256 签名票据 / 拦截器 + `@RequireRole`** | 前台 / 牙医 / 总部三角色 RBAC；员工票据与患者票据两套密钥、两套拦截器互不串用；患者接口只从票里取 openid，不接收 `patientId` |
| 患者端 | **原生微信小程序（WXML / WXSS / JS）+ 微信云开发云函数** | 实名建档（查重）、选时段预约、我的预约、24 小时取消闸；云函数 `adcApi` 只做 `/api/` 透明转发（免备案域名） |
| 员工端 | **Vue 3.5 + TypeScript 5.7 + Vite 6 + Pinia + vue-router** | 前台 / 牙医 / 总部三工作台、9 个业务窗体 + 时间表视图（周视图 / 30 天热力）、hash 路由按角色拦截 |
| 可观测与运维 | **健康端点 / 缓存观测 / 审计日志 / JUnit 5 / Docker Compose / nginx** | `/api/health`、`/api/health/schema`、`/api/health/cache`、同事务审计、13 项 JUnit 5 单元+并发集成测试、四容器编排（仅 web 对外暴露端口）、`backup.sh` / `restore.sh` |

### 六大核心工程亮点

1. **预约并发零撞车：PostgreSQL GiST 排他约束兜底，不做「先查后写」**
   预约落库直接插入，由数据库约束 `EXCLUDE USING gist (employee_id WITH =, tsrange(appointment_time, appointment_time + expected_minutes, '[)') WITH &&) WHERE (status <> '已取消')` 保证「同一牙医时间区间不重叠」；捕获约束冲突 `ex_appointment_no_overlap` 后转成 `409`，提示前台重选时段。已取消的预约不占位，可被重新预约；`30 分钟` 为最小时段粒度，单次就诊 `30–240 分钟` 且必须为 30 的整数倍。区间按 `[开始, 结束)` 判定，`60 分钟的洁牙在开始后 30 分钟仍在进行` 不会被误判空闲。
2. **单号生成无竞态：事务级咨询锁 + 唯一约束双保险**
   预约单号 / 结算单号统一规则「诊所代码 + 日期 + 四位流水」（如 `GZTH202612010007`）。取号前 `SELECT pg_advisory_xact_lock(hashtext('appointment_no:<前缀>'))` 在事务内串行化同一前缀的并发取号，`UNIQUE` 约束兜底；事务结束锁自动释放，不引入额外表或 Redis。
3. **多维可约时段引擎（资质 × 排班 × 时长 × 占用）**
   `GET /api/availability` 按「治疗项目要求的资质全部被该牙医持有 → 牙医在该诊所当日有排班且完整覆盖整个就诊时长 → 时段内无重叠预约 → 不早于当前时刻」四重条件筛人并切片（30 分钟一格）；任何一项不满足的牙医不会出现在结果里（无资质可做时提示转诊而不是含糊说没空）。可预约窗口为**滚动窗口**「当天起至下个月同一天」（Java `plusMonths(1)` 月末 clamp，前端与小程序同规则，如 1/31 → 2/28）。
4. **无 Spring Security 的轻量 RBAC：HMAC 签名票据 + 拦截器 + 注解**
   登录后签发 `HmacSHA256` 票据（`employeeId|accountId|roleCode|clinicId|exp`，12 小时有效），角色写进票里而不是由前端传；`StaffAuthInterceptor` 验签并解析 `StaffPrincipal`，`@RequireRole` 在方法级准入，`@PublicApi` 显式放行。患者端另一套 `WxAuthInterceptor` + `openid` 票据（7 天），接口不接受 `patientId`，一律从票里的 openid 反查患者——改一个数字就想看别人预约在结构上做不到；服务端再判归属，越权返回 403。口令 BCrypt 哈希存储。
5. **状态收敛 + 机器兜底 + 同事务审计**
   预约状态只能从「待就诊」出发，由前台到诊登记唯一入口改写；`NightlyNoShowJob` 每日 00:05 以「预约时间 + 预计时长 + 15 分钟宽限 < 当前」把仍为待就诊且无就诊记录的预约判为未到诊（也可 `POST /api/appointments/sweep` 手工补跑），避免取消率的分母被悄悄漏掉。`audit_log` 与业务同事务写入（业务回滚则审计无痕），detail 记人话（如「待就诊 → 已就诊（患者到场）」），定时任务落成「系统」操作者。
6. **资金链路可追溯：价目快照 / 行锁防丢更新 / `gateway_txn_no` 收款幂等 / 红冲归零**
   就诊录入治疗项时单价一律取价目表（客户端传不同价格直接拒绝），确认就诊后治疗行冻结；结算单金额只读、逐行来自治疗行快照。收款与红冲均对 `statement` 加行级排他锁（`FOR UPDATE OF s`）防止并发双击丢更新；收款支持请求体 `gatewayTxnNo` 与 `Idempotency-Key` 请求头双通道幂等防重入账；红冲不改原单，另开一张 `reversal_of_id` 指回原单的负额红字单，原单置「已红冲」，报表统计同时纳入「已红冲」原单与负额红字单保证严格抵销归零。
7. **Redis 7 Cache-Aside + Lua 原子限流（支持无 Redis 优雅降级）**
   高频读接口（可约时段、牙医名片、诊所与治疗项目）采用 `ReadCacheService`（空集合短 TTL 防穿透 + 随机抖动防雪崩 + 64 桶分段锁防击穿 + `@Transactional` `afterCommit` 非阻塞 `SCAN` 精准失效）；短信验证码采用单条 Redis Lua ZSET 滑动窗口脚本原子执行 60s 冷却与小时级防刷上限，Redis 不可达时自动降级到有界 TTL 内存表与直查 PG，零业务中断。

### 实测验收与并发压测数据（Java 21 + PostgreSQL 16 + Redis 7）

| 验收项目 | 实测结果 | 复现命令 |
|---|---|---|
| **JUnit 5 单元测试 + 真实 PG/Redis 并发集成测试** | **13 / 13 通过（0 失败，11.3s）**（含 ThreadLocal 防泄漏、红冲报表严格归零、收款幂等与并发零丢更新、IDOR 防护、逾期批处理保护） | `ADC_LIVE_TEST=true mvn test` |
| **前端 TypeScript + Vue 3 生产构建** | **0 errors，1.12s 打包通过** | `npm run build` |
| **接口冒烟回归（4 套脚本）** | **116 / 116 项断言通过**（权限 32/32、档案 43/43、运维红冲 29/29、小程序 12/12） | `system/docs/*-smoke.py` |
| **50 并发抢同一牙医时段（GiST 排他约束）** | **1 次 `201 Created` / 49 次 `409 Conflict` / 0 次 `5xx`**，总耗时 **191.5ms**（P50 148.5ms / P95 180.8ms），0 撞车 | `python3 system/docs/benchmark.py` |
| **`GET /api/availability` 读压测（PG 冷查 vs Redis 热查）** | PG 冷查 **184.7 QPS** → Redis Cache-Aside（12 并发 300 请求）**1,268.4 QPS（6.9× 提升）**，P50 **8.36ms** / P95 **15.65ms**，命中率 **92.7%** | `python3 system/docs/benchmark.py` |
| **10 并发突发获取短信验证码（Redis Lua 滑动窗口）** | **1 次 `200 OK` / 9 次 `429 Too Many Requests`**，原子零超放 | `python3 system/docs/benchmark.py` |

---

## 三、数据库设计（PostgreSQL 16 · Flyway V1–V23 · 23 张表）

| 域 | 表 | 关键约束 / 索引与设计理由 |
|---|---|---|
| 患者 | `patient`、`patient_allergy`、`allergen` | 手机号检索 + 建档查重（同名同电话、出生日期为空时退化匹配）；过敏史逐项关联字典表（不允许只填「有」）；紧急联系人后续迁移补列 |
| 组织与人员 | `clinic`、`clinic_hours`、`employee`、`receptionist`、`dentist`、`administrator`、`dentist_profile`、`dentist_clinic`、`qualification`、`dentist_qualification`、`dentist_schedule`、`user_account` | 角色子类表（前台 / 牙医 / 总部）；牙医资质 = 值表 + 关联表；执业证书编号全连锁唯一、主执业点唯一；诊所代码全连锁唯一且建档后只读（作单号前缀）；排班按「诊所 × 日期 × 时段」铺满一年 |
| 预约与治疗 | `appointment`、`appointment_treatment`、`treatment_item` | `ex_appointment_no_overlap` GiST 排他约束；`appointment_no` 唯一；`treatment_item.required_qualification_id` 落资质要求；治疗项目价格字典 |
| 就诊 | `visit`、`visit_treatment` | 每次就诊 1:1 对应预约（`appointment_id` 唯一）；治疗行记 FDI 牙位（11–48 / 51–85）与单价快照；就诊确认后治疗行不可改 |
| 结算与收款 | `statement`、`payment` | 结算单 `statement_no` 唯一、`visit_id` 唯一；状态机 `待出具→已出具→待支付→已结算→已红冲`；`reversal_of_id` 自反指向原单；收款 `gateway_txn_no` 幂等键，退款为负额 |
| 审计 | `audit_log` | 实体 + 实体 ID + 动作 + 操作者 + 可读描述，`(entity, entity_id)`、`created_at` 索引；与业务同事务 |

---

## 四、核心接口列表（`/api`，统一返回固定结构 JSON）

| 模块 | 方法与路径 | 说明 |
|---|---|---|
| 认证 | `POST /auth/login`、`GET /auth/me` | 员工登录（BCrypt 校验 → HMAC 票据）/ 当前登录者 |
| 患者 | `GET/POST /patients`、`GET /patients/{id}`、`GET /patients/{id}/visits`、`GET /allergens` | 建档（手机号查重提示）、按电话检索、档案与就诊史、过敏字典 |
| 预约 | `GET /availability`、`GET/POST /appointments`、`GET /appointments/{id}`、`POST /appointments/{id}/status`、`POST /appointments/sweep`、`GET /appointments/by-no/{no}`、`GET /my/appointments` | 可约时段计算、受理预约（冲突 409）、状态改写（到诊/未到诊/取消）、逾期未到诊批量补跑、按单号查、牙医「我的预约」 |
| 就诊与治疗 | `POST /visits`、`GET /visits`、`GET /visits/{id}`、`POST /visits/{id}/treatments`、`POST /visits/{id}/confirm`、`GET /visits/ledger`、`GET /dentist/patients`、`GET /dentists/{employeeId}/visits/today` | 开始就诊、追加治疗行（价目校验 + 过敏冲突检查）、确认就诊冻结、前台就诊流水（仅四列）、牙医患者记录 |
| 结算与收款 | `POST /statements`、`GET /statements/{id}`、`GET /statements/by-no/{no}`、`GET /patients/{patientId}/statements`、`POST /statements/{id}/reverse`、`POST /statements/{id}/payments`、`GET /statements/{id}/payments` | 开单（按就诊治疗行快照）、红冲、收款登记、流水查询 |
| 报表 | `GET /reports/cancellation`、`GET /reports/quarter`、`GET /reports/quarter/export`、`GET /reports/cancellation/export` | 经营报表 / 季度业绩（含激励基金试算）/ CSV 导出 |
| 组织档案 | `/dentists`、`/dentist-cards`、`/qualifications`、`/dentists/{id}/qualifications`、`/dentists/{id}/clinics`、`/clinics`、`/clinics/{id}`、`/clinics/{id}/status` | 牙医名片与资质维护、执业点轮转、诊所信息维护（仅总部） |
| 患者端小程序 | `POST /wx/login`、`POST /wx/demo-login`、`POST /wx/bind`、`GET /wx/me`、`GET/POST /wx/appointments`、`POST /wx/appointments/{id}/cancel`、`GET /wx/dentists`、`GET /wx/statements`、`GET /wx/visits` | 微信登录换 openid、实名建档绑定、自助预约（复用预约服务）、24 小时取消、账单与就诊记录（只读） |
| 官网公开预约 | `POST /public/sms-code`、`POST /public/appointments` | 短信验证码（同手机号 60 秒一次，演示环境固定 `123456`）、免登录预约 |
| 审计与健康 | `GET /audit`、`GET /health`、`GET /health/schema`、`GET /health/cache` | 审计日志（总部）；健康检查、Flyway 版本与 Redis 缓存命中率观测 |

> 权限：登录、官网公开预约与 `/wx/**` 由对应拦截器放行；员工接口按 `@RequireRole` 限定前台 / 牙医 / 总部；越权返回 `403`，未登录 `401`。

---

## 五、快速启动与测试

### 1. Docker Compose 一键启动（推荐）

```bash
cp .env.example .env        # 修改三处密钥：POSTGRES_PASSWORD / ADC_AUTH_TOKEN_SECRET / ADC_WX_TOKEN_SECRET
docker compose up -d --build
```

启动后访问：

- 系统首页 / 员工登录：<http://localhost/>（演示账号 `demo` / `123456`）
- 健康检查：`curl http://localhost/api/health`
- 数据库排障：`docker compose exec db psql -U adc -d adc`

四个容器：`web`（nginx 托管静态站 + `/api` 反代，唯一对外端口）、`api`（Spring Boot，仅内网 8080）、`db`（PostgreSQL 16，仅内网 5432）、`redis`（Redis 7，仅内网 6379，限制 128MB LRU）。首次启动自动执行 Flyway V1–V23 建表并写入种子数据。

### 2. 本地开发

```bash
# 后端（需 JDK 21 + Maven 3.9，PostgreSQL 16 监听 127.0.0.1:5433，连接参数见 application.yml）
cd system/apps/adc-api
mvn spring-boot:run

# 员工端（Node 20+）
cd system/apps/adc-web
npm ci
npm run dev          # http://localhost:5173，/api 由 Vite 代理到 127.0.0.1:8080
```

患者端小程序：用微信开发者工具导入 `system/apps/adc-miniapp`，关闭「校验合法域名」后本地直连后端；体验版走云函数 `adcApi` 转发，详见 [MINIAPP-TRIAL.md](./MINIAPP-TRIAL.md)。

### 3. 自动化测试、冒烟验证与并发压测

```bash
# 1. JUnit 5 纯单元测试（零外部依赖）
cd system/apps/adc-api && mvn test

# 2. 全套 JUnit 5 + 真实 PostgreSQL 16 / Redis 7 并发集成测试
ADC_LIVE_TEST=true mvn test

# 3. 接口冒烟回归（116 项断言，无第三方依赖）与并发/缓存压测
python3 system/docs/staff-auth-smoke.py   # 登录与角色权限（401/403）
python3 system/docs/archive-smoke.py      # 诊所 / 资质 / 执业点维护
python3 system/docs/ops-smoke.py          # 红冲、逾期未到诊批处理、审计日志
python3 system/docs/wx-api-smoke.py       # 患者端自助预约接口
python3 system/docs/benchmark.py          # 50 并发抢号 + Redis Cache-Aside + Lua 限流压测
```

---

## 六、目录结构

```
.
├─ docs/
│  └─ INTERVIEW_QA.md     架构深挖与 Java 后端/全栈面试问答（含 PG vs MySQL MVCC 与真实排障复盘）
├─ system/
│  ├─ apps/
│  │  ├─ adc-api/         后端：Spring Boot 3 + Java 21 + MyBatis + Flyway（V1–V23）+ Redis 7 + JUnit 5
│  │  ├─ adc-web/         员工端：Vue 3 + TypeScript + Vite
│  │  └─ adc-miniapp/     患者端：原生微信小程序 + 云函数 adcApi（白名单收口）
│  ├─ deploy/             Dockerfile.api / Dockerfile.web / nginx.conf / backup.sh / restore.sh
│  └─ docs/               接口冒烟脚本、压测脚本（benchmark.py）与数据生成脚本
├─ docker-compose.yml     四容器编排（web / api / db / redis）
├─ .env.example           环境变量模板（密钥均由环境变量注入，仓库内只放占位符）
├─ SYSTEM.md              在线演示操作指南（演示路线、演示账号）
├─ MINIAPP-TRIAL.md       小程序体验版说明（云函数转发方案、二维码更新步骤）
└─ miniapp-shots/         小程序界面截图与体验版二维码
```

---

## 七、演示环境与说明

- 演示环境当前仅「ADC 广州天河店」营业（其余 14 家门店档案保留、状态为停业），门诊时间 08:00–12:00、14:00–18:00。
- 演示账号：员工端 `demo` / `123456`（登录后可在顶栏切换前台 / 牙医 / 总部三个演示视角，权限判定始终在服务端按票据执行）；牙医账号 `chenliqun` / `zhoumin` / `huangzhiyuan`（口令均 `123456`）；患者端小程序可「一键进入演示账号」。
- 演示环境的短信验证码与演示账号是**演示开关**（`application.yml` 中 `adc.sms.demo-enabled` / `adc.wx.demo-enabled`），接入真实短信通道或正式上线时置为 `false`。
- `application.yml` 内所有密钥均为占位符，真实密钥通过环境变量 / `.env` 注入，仓库不包含任何生产密钥。
