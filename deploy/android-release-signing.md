# Android 正式签名（由客户端负责人在受控主机执行）

在仓库外生成并限制目录 ACL。使用交互式提示输入强密码，不把密码放入命令行、Gradle 文件或日志。将 keystore 和密码分开做加密离线双备份，验证可恢复后再发布。

```powershell
$store = Join-Path $HOME 'private-signing\songyu-release.jks'
New-Item -ItemType Directory -Force (Split-Path $store)
keytool -genkeypair -keystore $store -storetype JKS -alias songyu-release -keyalg RSA -keysize 4096 -validity 10000
```

在已接入四期签名门禁的 `android` 目录、新开的 PowerShell 进程内执行。将已安装的 Android SDK Build Tools 加入 PATH。签名变量仅临时注入本进程：

```powershell
try {
    $env:MALL_RELEASE_STORE_FILE = $store
    $env:MALL_RELEASE_KEY_ALIAS = 'songyu-release'
    $env:MALL_RELEASE_STORE_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Store password')).Password
    $env:MALL_RELEASE_KEY_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Key password')).Password
    .\gradlew.bat --no-daemon assembleRelease '-PMALL_API_BASE_URL=https://REPLACE_WITH_MALL_DOMAIN'
    if ($LASTEXITCODE) { throw 'Release build failed' }
    apksigner verify --verbose --print-certs .\app\build\outputs\apk\release\app-release.apk
    if ($LASTEXITCODE) { throw 'APK verification failed' }
} finally {
    Remove-Item Env:MALL_RELEASE_STORE_FILE,Env:MALL_RELEASE_KEY_ALIAS,Env:MALL_RELEASE_STORE_PASSWORD,Env:MALL_RELEASE_KEY_PASSWORD -ErrorAction SilentlyContinue
}
```

替换正式 HTTPS 域名后再构建。用 `keytool -list -v -keystore $store` 核对证书 SHA-256 与 APK 一致，禁止发布 debug 或 unsigned 包；按版本另存 APK、证书指纹及 `mapping.txt`，不得提交密钥、密码或映射文件。
