# 松屿商城 · Android 本地联调版

原生 Java，支持 Android 8.0 及以上。App 只访问手机本机的 8075 端口，通过 USB 转发到电脑。商家商品、知识库、会话、物流与工单沿用项目根目录的 FastAPI 服务和数据库。请只使用演示数据。

## 在这台电脑上运行

1. 打开 [商家后台](http://127.0.0.1:8075/admin)。打不开时，双击项目根目录的 `启动商城服务.cmd`，保持服务窗口运行。原有 8074 服务可以保留，联调时统一在 8075 后台操作，避免两个进程同时编辑同一店铺。
2. 用 USB 数据线连接一台 Android 手机，开启 USB 调试并授权这台电脑。双击根目录的 `安装并连接手机.cmd`。脚本会转发端口、安装或更新本地调试 APK 并打开商城。断开 USB 后如需重连，可再次运行该脚本。也可用一台已启动的 Android 模拟器。
3. APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。单独安装且未转发端口时，首页可以离线预览内置样品。连接后点“重连电脑端服务”。
4. 在“松屿生活”查看保温杯，点“咨询客服”后追问颜色。将保温杯和帆布包各加一件，合计 158 元。模拟下单后点“问客服查物流”。从后台“物流管理”修改对应订单的状态和轨迹，再查一次。
5. 其他店铺可复制后台的顾客链接，在 App 首页点“切换店铺”粘贴。App 只读取链接中的店铺编号。后台商品售价支持 `19.90 元`、`¥19.90` 或纯数字，不能明确计算单价的商品仅展示和咨询。

## 使用范围

- 不收款、不收集地址、不扣库存、不实际发货。新订单按 App 安装生成的随机凭证区分顾客。卸载或清除数据后无法找回原订单。会话在当前页面进程中保留，最近一张工单的查询凭证按店铺保存在本机。
- 默认使用本地客服规则与商家维护的物流。千问和外部物流配置沿用根目录 `acceptance.md`，密钥留在服务端。
- 本地调试签名，仅供测试。请勿将 8075 端口直接暴露到公网。

## 重新构建与测试

在项目根目录用 PowerShell 运行。安卓联调测试需要先停止占用 8075 的商城服务，测试会临时启动独立数据库和客服进程，完成后自动关闭。首次运行需要联网获取测试依赖。

```powershell
$env:JAVA_HOME = 'D:\AndroidBuildTools\jdk-21'
$env:ANDROID_HOME = 'D:\AndroidBuildTools\android-sdk'
$env:GRADLE_USER_HOME = 'D:\AndroidBuildTools\gradle-home'
.\android\gradlew.bat -p android assembleDebug
.\.venv\Scripts\python.exe -X utf8 -B -m unittest -q
.\.venv\Scripts\python.exe -X utf8 -B android\check.py
```

界面测试由 Robolectric 运行，截图保存在 `app/build`。直接运行 Gradle 单元测试会跳过需要临时服务的用例。
