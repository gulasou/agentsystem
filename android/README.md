# 松屿商城 · Android 本地联调版

原生 Java，支持 Android 8.0 及以上。Debug 默认访问手机本机的 8075 端口，通过 USB 转发到电脑。商家商品、知识库、会话、物流与工单沿用项目根目录的 FastAPI 服务和数据库。请只使用演示数据。

## 在这台电脑上运行

1. 打开 [商家后台](http://127.0.0.1:8075/admin)。打不开时，双击项目根目录的 `启动商城服务.cmd`，保持服务窗口运行。原有 8074 服务可以保留，联调时统一在 8075 后台操作，避免两个进程同时编辑同一店铺。
2. 用 USB 数据线连接一台 Android 手机，开启 USB 调试并授权这台电脑。双击根目录的 `安装并连接手机.cmd`。脚本会转发端口、安装或更新本地调试 APK 并打开商城。断开 USB 后如需重连，可再次运行该脚本。也可用一台已启动的 Android 模拟器。
3. APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。单独安装且未转发端口时，首页可以离线预览内置样品。连接后点“重连电脑端服务”。
4. 在“松屿生活”查看保温杯，点“咨询客服”后追问颜色。将保温杯和帆布包各加一件，合计 158 元。模拟下单后点“问客服查物流”。从后台“物流管理”修改对应订单的状态和轨迹，再查一次。
5. 其他店铺可复制后台的顾客链接，在 App 首页点“切换店铺”粘贴。App 只读取链接中的店铺编号。后台商品售价支持 `19.90 元`、`¥19.90` 或纯数字，不能明确计算单价的商品仅展示和咨询。

## 使用范围

- 订单使用登录账号、收货地址和库存。仅在隔离环境使用演示数据，接入真实商户后微信和支付宝可能产生实际扣款。会话在当前页面进程中保留，最近一张工单的查询凭证按店铺保存在本机。
- 默认使用本地客服规则与商家维护的物流。千问和外部物流配置沿用根目录 `acceptance.md`，密钥留在服务端。
- Debug 使用本地调试签名，仅供测试。请勿将 8075 端口直接暴露到公网。

## 重新构建与测试

在项目根目录用 PowerShell 运行。联调使用临时双库、动态密钥与回环模拟网关，完成后自动停服。首次运行需要联网获取测试依赖。

```powershell
$env:JAVA_HOME = 'D:\AndroidBuildTools\jdk-21'
$env:ANDROID_HOME = 'D:\AndroidBuildTools\android-sdk'
$env:GRADLE_USER_HOME = 'D:\AndroidBuildTools\gradle-home'
.\android\gradlew.bat -p android assembleDebug
.\.venv\Scripts\python.exe -X utf8 -B -m unittest -q
.\.venv\Scripts\python.exe -X utf8 -B android\check.py
```

界面测试由 Robolectric 运行。运行 `android/check.py` 和下方 Release 单测后，四期截图位于 `%TEMP%\songyu-p4-screenshots`。直接运行 Gradle 单元测试会跳过需要临时服务的用例。

## 服务地址与发布门禁

- Debug 默认 `http://127.0.0.1:8075`，可通过 `MALL_DEBUG_BASE_URL` 覆盖。账号与设置 → 开发者环境可检测存活与就绪状态；保存或恢复默认会清空本机账号、购物车和会话。明文仅允许 127.0.0.1、10.0.2.2、localhost。
- Release 必须设置 `MALL_API_BASE_URL`，仅允许公网 HTTPS 地址、系统 CA，无调试入口。两个变量均按 Gradle 命令行 `-P`、`gradle.properties`、同名环境变量的顺序读取。
- Release 单测示例 `.\android\gradlew.bat -p android "-PMALL_API_BASE_URL=https://api.songyu.example" testReleaseUnitTest`。示例域名不提供实际服务。
- 正式打包前按 [签名指引](../deploy/android-release-signing.md) 在仓库外保存密钥库，设置 `MALL_RELEASE_STORE_FILE`、`MALL_RELEASE_STORE_PASSWORD`、`MALL_RELEASE_KEY_ALIAS`、`MALL_RELEASE_KEY_PASSWORD`，同名 Gradle 属性优先。请勿将凭据写入项目文件。运行 `.\android\gradlew.bat -p android assembleRelease` 后验签并单独保管对应的 `app/build/outputs/mapping/release/mapping.txt`。
