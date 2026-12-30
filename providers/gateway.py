from base64 import b64decode, b64encode
from http.client import HTTPException as TransportError
import json
import os
from pathlib import Path
import re
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, ProxyHandler, Request

from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pkcs1_15

from customer import fail


DEFAULTS = {"ALIPAY_GATEWAY_URL": "https://openapi.alipay.com/gateway.do",
            "WECHAT_API_BASE_URL": "https://api.mch.weixin.qq.com",
            "KUAIDI100_API_URL": "https://poll.kuaidi100.com/poll/query.do"}


def setting(name):
    return os.getenv(name, DEFAULTS.get(name, ""))


def placeholder(value):
    return bool(re.search(r"REPLACE_WITH_|example\.invalid|changeme|placeholder", value, re.I))


def valid_url(value, mode):
    try:
        url = urlsplit(value)
        return (bool(url.hostname) and url.port != 0 and url.username is None and not url.fragment
                and re.fullmatch(r"[A-Za-z0-9.-]+(?::[0-9]+)?", url.netloc) is not None
                and not re.search(r"[\s\\\x00-\x1f]", value)
                and (url.scheme == "https" or (mode != "production" and url.scheme == "http"
                                               and url.hostname in ("127.0.0.1", "localhost"))))
    except ValueError:
        return False


def rsa_key(name):
    data = Path(setting(name)).read_bytes()
    key = RSA.import_key(data)
    if key.size_in_bits() < 2048 or key.has_private() != name.endswith("PRIVATE_KEY_PATH"):
        raise ValueError(name)
    if name == "ALIPAY_PRIVATE_KEY_PATH" and not data.strip().startswith(b"-----BEGIN " + b"PRIVATE KEY-----"):
        raise ValueError(name)
    return key


def validate_fields(names, mode):
    errors = []
    for name in names:
        value = setting(name)
        if not value.strip() or placeholder(value) or (name.endswith("_URL") and not valid_url(value, mode)):
            errors.append(name)
        elif name.endswith("_PATH"):
            try:
                rsa_key(name)
            except (ValueError, OSError, IndexError, TypeError):
                errors.append(name)
    return errors


def sign(name, text):
    return b64encode(pkcs1_15.new(rsa_key(name)).sign(SHA256.new(text.encode()))).decode()


def verify(name, data, signature):
    pkcs1_15.new(rsa_key(name)).verify(SHA256.new(data), b64decode(signature, validate=True))


def compact(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def request(url, data=None, headers=None, timeout=10):
    opener = build_opener(ProxyHandler({}), NoRedirect())
    try:
        response = opener.open(Request(url, data, headers or {}), timeout=timeout)
    except HTTPError as error:
        error.close()
        raise ValueError("gateway response") from None
    with response:
        raw = response.read(1048577)
        if response.status != 200 or len(raw) > 1048576:
            raise ValueError("gateway response")
        return raw, response.headers


def payment_call(method, *args):
    try:
        return method(*args)
    except (TransportError, OSError, ValueError, TypeError, KeyError, IndexError, AttributeError):
        fail(503, "PAYMENT_PROVIDER_UNAVAILABLE", "支付渠道暂不可用，请稍后重试")
