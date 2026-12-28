# ADC 患者端小程序

原生微信小程序（WXML / WXSS / JS，无第三方框架）。患者端只有两屏——**自助预约**与**我的预约·取消**，外加一个必填的**实名建档**页。
业务规则一条都不在小程序里重写：两端共用同一套 REST 接口，校验、库存、权限判定都在后端。

```
adc-miniapp/
├─ app.js / app.json / app.wxss     登录态、tabBar、全局样式
├─ config.js                         BASE_URL 与前后端共享的常量
├─ utils/api.js                      接口封装（带票、401 自动重登）
├─ utils/format.js                   日期与金额展示
├─ cloudfunctions/adcApi/            微信云函数：只做 /api/ 透明转发（体验版免备案方案）
└─ pages/
   ├─ home/   首页：快捷入口、推荐牙医、就诊须知
   ├─ book/   自助预约：诊所 → 治疗需求 → 日期 → 时段/牙医 → 确认
   ├─ mine/   我的：待就诊 / 历史预约 / 账单 / 就诊记录 / 演示账号入口
   ├─ dentist/ 牙医简介
   └─ bind/   实名建档：姓名、性别、出生日期、手机号
```

## 怎么跑起来

1. 先启动后端（默认 `http://127.0.0.1:8080`）：

   ```bash
   java -jar system/apps/adc-api/target/adc-api-0.1.0.jar --server.port=8080
   ```

2. 打开**微信开发者工具** → 导入项目 → 目录选 `system/apps/adc-miniapp`。
   `project.config.json` 里的 `appid` 是 `touristappid`（游客模式），有自己的小程序 AppID 就换掉。

3. 开发者工具 → 详情 → 本地设置 → 勾选「不校验合法域名、web-view（业务域名）、TLS 版本以及 HTTPS 证书」。
   否则 `http://127.0.0.1` 会被拦。

4. 真机预览时，`config.js` 的 `BASE_URL` 改成电脑的局域网地址（如 `http://192.168.1.8:8080`），手机与电脑同一 Wi-Fi。

## 登录与鉴权

```
wx.login()  →  code  →  POST /api/wx/login  →  服务端调 jscode2session 换 openid
                                            →  签一张 HMAC 票返回
后续请求    →  Authorization: Bearer <票>  →  拦截器验票 → openid 放进请求属性
                                            →  控制器用 openid 换患者，接口里没有 patientId
```

关键点：**接口不接收患者编号**。改一个数字就想看别人预约，在结构上就做不到；服务端还会再判一次归属，越权返回 403。

`adc.wx.app-id` / `app-secret` 没配时后端走开发模式，openid 由 code 派生，方便在开发者工具里把链路跑通。上线前必须配齐。
生产环境还要把 `adc.wx.token-secret` 换成随机长串（通过环境变量 `ADC_WX_TOKEN_SECRET` 注入）。

## 页面上的几条规则

| 行为 | 规则 |
| --- | --- |
| 只能看 / 取消本人预约 | 接口不接受 patientId，身份只从票里取 |
| 取消必须早于 24 小时，否则提示致电诊所 | 自助取消时间闸 |
| 90 天内两次未到诊，暂停自助预约 | 未到诊次数判定（与前台提示共用同一计数） |
| 未建档时先填四项实名信息，过敏史留给前台 | 到诊时由前台补录，避免患者自填误导医生 |
| 有未结清结算单时仍可预约，但把提示带进预约 | 未结清费用提示（不阻断） |
| 时段被别人抢走时刷新列表并提示重选 | 后端排他约束冲突返回 409 |
| 单价只读，不提供在线支付 | 收款是到店行为，小程序只查不改 |

## 体验版（免备案域名）

微信体验版/正式版只允许请求已备案的 HTTPS 域名，而后端是明文 IP。方案：用微信云开发云函数 `adcApi` 做透明转发
（`wx.cloud.callFunction` 走微信自有通道，不校验 request 合法域名）。`config.js` 里的 `CLOUD_ENV` 有值走云函数，为空走直连。
详见仓库根目录 [MINIAPP-TRIAL.md](../../MINIAPP-TRIAL.md)。

## 本地版式预览（没装开发者工具时）

```bash
node tools/wxml-preview/render.js
```

会读真实的 wxml/wxss，生成 `docs/miniapp-preview.html`，用浏览器打开即可看三屏版式。
它不实现事件与生命周期，只用来核对排版；交互仍需在开发者工具或真机验证。

## 已知边界

- 员工端有账号登录与角色权限（种子账号见 `V7__staff_accounts.sql`），员工接口按角色放行；
  小程序用到的诊所、治疗项目、可约时段属于参考数据，服务端显式放行，不需要员工票。
- 小程序没有接微信「手机号快速验证」，目前手机号靠用户手填；生产环境建议换成 `getPhoneNumber`，服务端解出手机号后再建档，避免用户填别人的号。
