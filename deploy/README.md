# 松屿商城单机部署

只对公网开放 80/443，后端固定 `127.0.0.1:8075`。先在预发演练。示例域名不可用于签发证书，替换全部 `REPLACE_WITH_` 和 `api.example.invalid`，核对渠道官方地址、商户绑定、公钥和回调白名单。禁止将部署后的配置、备份和证书放入代码库。

1. 创建系统用户和受限目录；将本版本及按 `requirements.txt` 安装好的 `.venv` 放到 `/opt/songyu-mall`，代码和虚拟环境由 root 管理、服务只读。

```sh
useradd --system --user-group --no-create-home --shell /usr/sbin/nologin songyu
install -d -o songyu -g songyu -m 700 /var/lib/songyu-mall /var/backups/songyu-mall
install -d -o root -g songyu -m 750 /etc/songyu-mall /etc/songyu-mall/keys
install -m 600 deploy/env/production.env.example /etc/songyu-mall/production.env
```

2. 由 root 编辑环境文件（每行一个 `NAME=value`，不使用 shell 展开）；单独安装商户私钥，`chown songyu:songyu` 和 `chmod 600`，平台公钥只读。引导令牌和回调密钥分别使用不同的高熵随机值，微信 v3 密钥恰好 32 字节。CORS 仅列出实际 HTTPS Origin，同源可留空。完成首次引导后更换管理员密码、清除引导令牌。商户号及 `appid` 必须与客户端和平台一致。

3. 以下运维命令均在项目根目录、以 songyu 身份、使用虚拟环境执行。由受信任的服务管理器注入 production.env（例如 root 用 `systemd-run --wait --pipe -p User=songyu -p WorkingDirectory=/opt/songyu-mall -p EnvironmentFile=/etc/songyu-mall/production.env /opt/songyu-mall/.venv/bin/python -B scripts/preflight_check.py --env production`）。先核对双库路径；全新空目录仅首次用 `python -B migration.py` 初始化。既有库先停写并关闭所有连接，执行：

```sh
python -B scripts/db_backup.py --output-dir "$RAG_BACKUP_DIR" --verify
python -B scripts/db_verify.py --manifest "$MANIFEST" --json
python -B scripts/db_migrate.py --dry-run
python -B scripts/db_migrate.py --apply --backup-manifest "$MANIFEST"
python -B scripts/preflight_check.py --env production --json
```

`MANIFEST` 指向本次迁移前的清单。定期热备和异机加密留存，逐库快照并非跨库原子快照。单独静态检查示例：`python -B scripts/preflight_check.py --deploy-check --allow-placeholders`。正式静态检查用 `--deploy-check --caddyfile <已替换文件> --nginx-conf <已替换文件> --systemd-unit <已替换文件>`，检查两份模板但只启用一种。配置及数据库可另用 `--env-file /etc/songyu-mall/production.env --env production` 自检；不回显值。

4. 将服务示例安装到 `/etc/systemd/system/songyu-mall.service`，运行 `systemd-analyze verify /etc/systemd/system/songyu-mall.service`、`systemctl daemon-reload`、`systemctl enable --now songyu-mall`。确认 `curl -fsS http://127.0.0.1:8075/healthz` 返回版本 4，`curl -fsS http://127.0.0.1:8075/readyz` 为 ready。不得绕过 ExecStartPre。

5. 反代二选一：单机首选 Caddy，将已替换域名的配置放入 `/etc/caddy/Caddyfile`，确保 DNS 与 ACME 端口可达，`caddy validate --config /etc/caddy/Caddyfile` 后 `systemctl reload caddy`，自动 HTTPS。已有 Nginx 则配置有效证书链和受限私钥及续期，放入 `/etc/nginx/conf.d/songyu-mall.conf`，`nginx -t && systemctl reload nginx`。启用 HSTS 前确认全部子域支持 HTTPS。检查公网 HTTP 跳转、TLS、HSTS、敏感文件 403、HTTPS `/healthz` 和 `/readyz`，再小额验收支付、退款与物流；静态检查不代替真实环境验证。

6. 回滚：摘流、停服务、停止所有写入，先核对迁移后交易及退款差异，保全现库，禁止直接丢弃新收款。用本版 `python -B scripts/db_rollback.py --manifest "$MANIFEST" --dry-run`，确认后改为 `--confirm-restore`，保留应急备份；逐库恢复中断时继续停服。切回与快照匹配的程序、配置和服务文件，重新执行对应版本预检、核对渠道对账、探针通过后恢复流量。
