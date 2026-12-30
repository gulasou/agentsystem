import argparse
import os
from pathlib import Path
import re

from ops import ROOT, production, run
from providers.gateway import placeholder


def load_env(path):
    for key in list(os.environ):
        if key.startswith(("RAG_", "ALIPAY_", "WECHAT_", "KUAIDI100_")):
            del os.environ[key]
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep or not re.fullmatch("[A-Za-z_][A-Za-z_0-9]*", key):
            raise ValueError("env-file")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        if key.startswith(("RAG_", "ALIPAY_", "WECHAT_", "KUAIDI100_")):
            os.environ[key] = value


def deploy_errors(args):
    errors = []
    for name in ("caddyfile", "nginx_conf", "systemd_unit"):
        try:
            text = getattr(args, name).read_text(encoding="utf-8-sig")
        except (OSError, UnicodeError):
            errors.append(name + ":unreadable")
            continue
        text = re.sub(r"(?m)#.*$", "", text)
        if not args.allow_placeholders and placeholder(text):
            errors.append(name + ":placeholder")
        if "0.0.0.0" in text:
            errors.append(name + ":bind")
        if name == "systemd_unit":
            required = (r"User=songyu", r"Group=songyu", r"NoNewPrivileges=true", r"ProtectSystem=strict", r"PrivateTmp=true",
                        r"ReadWritePaths=/var/lib/songyu-mall /var/backups/songyu-mall",
                        r"EnvironmentFile=/etc/songyu-mall/production\.env",
                        r"ExecStartPre=/\S+/python(?:3)? -B scripts/preflight_check\.py --env production",
                        r"ExecStart=/\S+/uvicorn app:app --host 127\.0\.0\.1 --port 8075(?: --proxy-headers --forwarded-allow-ips 127\.0\.0\.1)?")
            for pattern in required:
                field = pattern.split("=")[0]
                values = re.findall(r"(?m)^\s*(" + field + r"\s*=[^\n]*)", text)
                if len(values) != 1 or not re.fullmatch(pattern, values[0].strip()):
                    errors.append(name + ":" + field)
            continue
        checks = {"HSTS": r'Strict-Transport-Security\s+"max-age=[1-9]\d+; includeSubDomains"',
                  "nosniff": r"X-Content-Type-Options\s+nosniff", "framing": r"X-Frame-Options\s+DENY",
                  "referrer": r"Referrer-Policy\s+no-referrer", "hidden": re.escape(r"(/\.|\.(env|db|sqlite3?)([-./]|$))")}
        if name == "caddyfile":
            checks.update(redirect=r"redir\s+https://\{host\}\{uri\}\s+308", size=r"max_size\s+10MB\b",
                          site=r"^(?:https://)?(?:[a-zA-Z0-9.-]+\.[a-zA-Z]+|\{\$MALL_DOMAIN[^}]*\})\s*\{",
                          denied=r"respond\s+@private\s+403", tls=r"protocols\s+tls1\.2\s+tls1\.3\s*$")
            targets = re.findall(r"\breverse_proxy\s+([^\n{]+)", text)
            if re.search(r"(?im)\bauto_https\s+(off|disable_redirects|disable_certs)|^\s*(to|dynamic|import)\s", text):
                errors.append(name + ":auto_https")
            expected = r"(?:127\.0\.0\.1|localhost):8075"
            header = "header_up"
            values = ("{host}", "{remote_host}", "{remote_host}", "{scheme}")
        else:
            checks.update(http=r"listen\s+80;", https=r"listen\s+443\s+ssl;", redirect=r"return\s+301\s+https://",
                          tokens=r"server_tokens\s+off;", size=r"client_max_body_size\s+10m;", denied=r"return\s+403;",
                          certificate=r"ssl_certificate\s+\S+;", private=r"ssl_certificate_key\s+\S+;",
                          ciphers=r"ssl_ciphers\s+'ECDHE\+AESGCM:ECDHE\+CHACHA20';")
            protocols = re.findall(r"\bssl_protocols\s+([^;]+);", text)
            if not protocols or any(set(value.split()) != {"TLSv1.2", "TLSv1.3"} for value in protocols) or re.search(r"\bserver_tokens\s+on", text):
                errors.append(name + ":TLS/tokens")
            targets = re.findall(r"\bproxy_pass\s+([^;]+);", text)
            expected = r"http://(?:127\.0\.0\.1|localhost):8075"
            header = "proxy_set_header"
            values = ("$host;", "$remote_addr;", "$remote_addr;", "$scheme;")
        if not targets or not all(re.fullmatch(expected, value.strip()) for value in targets):
            errors.append(name + ":upstream")
        for field, value in zip(("Host", "X-Real-IP", "X-Forwarded-For", "X-Forwarded-Proto"), values):
            checks[field] = header + r"\s+" + field + r"\s+" + re.escape(value) + r"\s*$"
        errors.extend(name + ":" + field for field, pattern in checks.items() if not re.search(pattern, text, re.M))
    return errors


def main(args):
    if args.env_file:
        load_env(args.env_file)
    errors = deploy_errors(args) if args.deploy_check else []
    if not args.deploy_check or args.env_file or args.env:
        mode = args.env or os.getenv("RAG_ENV", "production")
        if args.env_file and args.env and os.getenv("RAG_ENV", mode) != mode:
            errors.append("RAG_ENV")
        if args.env_file and not all(os.getenv(key) for key in ("RAG_MERCHANT_DB", "RAG_TICKETS_DB")):
            errors.extend(production.config_errors(mode) + production.provider_errors(mode) + ["database_paths"])
        else:
            errors.extend(production.preflight(mode))
    return dict(ok=not errors, errors=errors)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--env", choices=("development", "staging", "production"))
    parser.add_argument("--env-file", type=Path)
    parser.add_argument("--deploy-check", action="store_true")
    parser.add_argument("--allow-placeholders", action="store_true")
    parser.add_argument("--caddyfile", type=Path, default=ROOT / "deploy/caddy/Caddyfile.example")
    parser.add_argument("--nginx-conf", type=Path, default=ROOT / "deploy/nginx/songyu-mall.conf.example")
    parser.add_argument("--systemd-unit", type=Path, default=ROOT / "deploy/systemd/songyu-mall.service.example")
    parser.add_argument("--json", action="store_true")
    run(main, parser.parse_args())
