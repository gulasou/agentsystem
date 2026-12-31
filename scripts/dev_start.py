"""Start an isolated development session, never an existing merchant database."""
import argparse
from importlib.util import find_spec
import os
from pathlib import Path
import secrets
import socket
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from time import monotonic, sleep
from urllib.request import ProxyHandler, build_opener

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--check-only', action='store_true')
    parser.add_argument('--port', type=int, default=8075)
    parser.add_argument('--allow-lan', action='store_true')
    parser.add_argument('--data-dir', type=Path, default=Path(os.getenv('LOCALAPPDATA', Path.home())) / 'SongyuMallDev')
    args = parser.parse_args()
    project = ROOT / '.venv' / 'Scripts' / 'python.exe'
    if project.is_file() and Path(sys.executable).resolve() != project.resolve():
        os.execv(str(project), [str(project), '-B', str(Path(__file__).resolve()), *sys.argv[1:]])
    packages = {'fastapi': 'fastapi', 'uvicorn': 'uvicorn', 'cryptography': 'cryptography', 'Crypto': 'pycryptodome',
                'python_multipart': 'python-multipart', 'PIL': 'Pillow'}
    missing = [package for module, package in packages.items() if not find_spec(module)]
    if sys.prefix == sys.base_prefix:
        missing.insert(0, '.venv 虚拟环境')
    if missing:
        sys.exit('缺少：' + '、'.join(missing) + '\n请在项目根目录运行：python -m venv .venv; .\\.venv\\Scripts\\python.exe -m pip install -r requirements.txt')
    if os.getenv('RAG_ENV', 'development') != 'development':
        sys.exit('仅允许开发环境，请先清除非开发 RAG_ENV 配置。')
    directory = args.data_dir.resolve()
    if directory.is_relative_to(ROOT) or any((path / '.git').exists() for path in (directory, *directory.parents)):
        sys.exit('请指定 Git 仓库外的独立开发目录。')
    if not 1 <= args.port <= 65535:
        sys.exit('端口必须在 1 至 65535 之间。')
    host = '0.0.0.0' if args.allow_lan else '127.0.0.1'
    with socket.socket() as sock:
        try:
            sock.bind((host, args.port))
        except OSError:
            sys.exit(f'端口 {args.port} 已占用或不可用，请用 -Port 指定其他空闲端口。')
        if args.check_only:
            print(f'检查通过：虚拟环境、依赖、开发目录及 {host}:{args.port} 可用。')
            return
        directory.mkdir(parents=True, exist_ok=True)
        with TemporaryDirectory(prefix='session-', dir=directory) as session:
            serve(sock, Path(session), args.port)


def serve(sock, root, port):
    import uvicorn
    sys.path.insert(0, str(ROOT))
    password = secrets.token_urlsafe(12)
    webhook = os.getenv('RAG_PAYMENT_WEBHOOK_SECRET') or secrets.token_hex(24)
    for key in list(os.environ):
        if key.startswith(('RAG_', 'WECHAT_', 'ALIPAY_', 'KUAIDI100_')):
            del os.environ[key]
    os.environ.update(RAG_ENV='development', RAG_PAYMENT_SANDBOX_ENABLED='1', RAG_PAYMENT_ENABLED_PROVIDERS='sandbox',
                      RAG_MERCHANT_DB=str(root / 'merchant.db'), RAG_TICKETS_DB=str(root / 'tickets.db'),
                      RAG_MEDIA_DIR=str(root / 'media'), RAG_AGENT_TOKEN=password, RAG_PAYMENT_WEBHOOK_SECRET=webhook)
    server = uvicorn.Server(uvicorn.Config('app:app', access_log=False, log_level='warning'))
    thread = Thread(target=server.run, kwargs={'sockets': [sock]})
    thread.start()
    base = f'http://127.0.0.1:{port}'
    opener = build_opener(ProxyHandler({}))
    deadline = monotonic() + 15
    try:
        while thread.is_alive() and monotonic() < deadline:
            try:
                for path in ('/healthz', '/readyz'):
                    with opener.open(base + path, timeout=0.5) as response:
                        if response.status != 200:
                            raise OSError()
                break
            except OSError:
                sleep(.1)
        else:
            sys.exit('启动自检失败，请检查 /healthz 和 /readyz。')
        print(f'自检通过：/healthz 200，/readyz 200\n商城：{base}\n商家后台：{base}/admin\n'
              f'临时账号：default  开发口令：{password}\n手机 USB 联调：adb reverse tcp:{port} tcp:{port}\n'
              f'临时数据目录：{root}，按 Ctrl+C 停止并清理本次会话。', flush=True)
        while thread.is_alive():
            thread.join(.5)
    except KeyboardInterrupt:
        pass
    finally:
        server.should_exit = True
        thread.join()


if __name__ == '__main__':
    main()
