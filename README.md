# 松屿商城（AgentSystem）

> 多租户全栈电商与 AI 智能客服平台（历经 4 期迭代）

![Python](https://img.shields.io/badge/Python-3776AB?style=flat-square&logo=python&logoColor=white)
![FastAPI](https://img.shields.io/badge/FastAPI-009688?style=flat-square&logo=fastapi&logoColor=white)
![SQLite](https://img.shields.io/badge/SQLite-003B57?style=flat-square&logo=sqlite&logoColor=white)
![Android](https://img.shields.io/badge/Android-Java%20(API%2026+)-3DDC84?style=flat-square&logo=android&logoColor=white)
![Tests](https://img.shields.io/badge/Tests-151%20Backend%20%2B%2033%20Android-22C55E?style=flat-square)

面向多商家的全栈电商与智能客服系统，覆盖 **商品库存、幂等下单、多渠道支付对账、物流售后退款、权限隔离 RAG / 人工协同客服、Web 商家后台及原生 Android 客户端** 全业务链路。

## 系统架构

```mermaid
flowchart TB
    subgraph Client["客户端层"]
        WebUser["Web 顾客端 (静态页面 / RAG 对话 / 工单)"]
        WebAdmin["Web 商家工作台 (商品 / 知识库 / 物流 / 接管)"]
        Android["原生 Android 客户端 (Java / API 26+)"]
    end

    subgraph Backend["FastAPI 业务与安全层"]
        Router["RESTful API 路由与鉴权中间件"]
        Commerce["交易与库存模块 (幂等下单 / 超时回补 / 售后)"]
        PayCore["统一支付网关层 (PaymentProvider / 跨店风控)"]
        RAG["权限隔离 RAG 与人工协同 (Pre-retrieval Scopes)"]
        Logistics["物流服务 (3s 超时降级 / 上下文手机号脱敏)"]
        Guard["安全加固 (RedactFilter 脱敏 / HTTPS Origin / 探针)"]
    end

    subgraph Storage["存储与运维层"]
        MainDB["主账号与会话库 (merchant.db)"]
        StoreDB["按店物理分库 (merchant.store_id.db)"]
        Cache["StoreIndexCache (版本号失效 LRU 缓存)"]
        Ops["SQLite 运维 CLI (SHA-256 热备 / 迁移 / 回滚)"]
    end

    subgraph External["外部渠道与降级"]
        WeChat["微信支付 V3 (RSA2048 / AES-GCM)"]
        Alipay["支付宝 (RSA2 / Decimal 精度)"]
        Kuaidi["快递100 轨迹接口 (异常回退本地)"]
        Qwen["Qwen LLM (Function Calling / 规则兜底)"]
    end

    WebUser --> Router
    WebAdmin --> Router
    Android --> Router
    Router --> Commerce
    Router --> PayCore
    Router --> RAG
    Router --> Logistics
    Router --> Guard
    Commerce --> MainDB
    Commerce --> StoreDB
    RAG --> Cache
    Cache --> StoreDB
    Ops --> MainDB
    Ops --> StoreDB
    PayCore --> WeChat
    PayCore --> Alipay
    Logistics --> Kuaidi
    RAG --> Qwen
```

## 运行界面预览

### Web 端：顾客 AI 客服、多店工作台与人工接管

| 顾客端智能客服（支持原文引用核对） | 多店商家注册 / 登录工作台 | 人工坐席实时接管会话 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/web-customer-chat.jpg" width="320" alt="顾客端智能客服" /> | <img src="docs/screenshots/web-merchant-portal.jpg" width="320" alt="商家工作台注册登录" /> | <img src="docs/screenshots/web-agent-takeover.jpg" width="180" alt="人工坐席接管会话" /> |

### Android 原生端：多渠道收银台、支付到账与实时物流

<p align="center">
  <img src="docs/screenshots/android-cashier.png" width="240" alt="Android 收银台" />
  &nbsp;&nbsp;
  <img src="docs/screenshots/android-payment-success.png" width="240" alt="Android 支付成功" />
  &nbsp;&nbsp;
  <img src="docs/screenshots/android-logistics.png" width="240" alt="Android 快递100 实时物流" />
</p>

## 核心特性

- **多租户架构与交易库存闭环**：采用“账号主库 + 按店分库（`merchant.<store_id>.db`）”物理隔离商家数据与知识库；基于按版本号失效的 LRU 索引缓存（`StoreIndexCache`）降低重复加载开销；下单通过 SQLite `BEGIN IMMEDIATE` 写锁与 `client_request_id` + 请求摘要哈希实现幂等防重放，配合价格核验、条件扣减防超卖与 30 分钟超时自动关单回补库存。
- **多渠道支付对账与跨店风控**：抽象统一 `PaymentProvider` 网关层，集成 **微信支付 V3**（`SHA256-RSA2048` 签名、300s 防重放、`AEAD_AES_256_GCM` 回调解密与预下单缓存）与 **支付宝**（`RSA2` 验签、`Decimal` 精确分元换算）；设计 `payment_ownership` 跨店归属校验、重复实扣自动退款与超时延迟支付追踪，打通仅退款/退货退款售后闭环。
- **权限隔离型 RAG 智能客服与物流降级**：通过 **Pre-retrieval Permission Scopes** 在检索前彻底隔离内部坐席文档；接入 Qwen（`qwen3.8-flash`）Function Calling 并对订单/运单号自动占位脱敏，强校验连续原文引用与商品数值边界，异常无缝回退本地规则并支持人工接管；对接快递100（线程池 3s 超时自动降级本地记录）与上下文感知正则脱敏。
- **原生 Android 客户端与生产安全加固**：支持 Android 8.0+，Release 构建阶段强制校验公网 HTTPS 域名、仓库外签名密钥库与 R8 混淆压缩；服务端集成 `RedactFilter` 全局日志脱敏、`/healthz` `/readyz` 探针、`sqlite3.backup` + SHA-256 热备/干跑迁移/回滚 CLI 及 systemd/Caddy/Nginx 部署预检脚本。

## 快速运行与验收

```powershell
# 1. 启动本地后端服务（默认无模型配置时自动走本地规则）
.\.venv\Scripts\python.exe -m uvicorn app:app --host 127.0.0.1 --port 8075

# 2. 运行后端全量自动化测试（151 项 unittest）
.\.venv\Scripts\python.exe -X utf8 -B -m unittest -q

# 3. 运行 Android 联调与 Robolectric 单元测试（33 项）
.\.venv\Scripts\python.exe -X utf8 -B android\check.py
```

## 配套文档

- 客服检索与多商家验收指引：[acceptance.md](acceptance.md)
- Android 客户端构建与发布门禁：[android/README.md](android/README.md)
- 生产单机部署、备份迁移与回滚手册：[deploy/README.md](deploy/README.md)
