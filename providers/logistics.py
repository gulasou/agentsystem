from abc import ABC, abstractmethod
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hashlib
import json
import logging
import os
import re
from threading import Lock
from time import monotonic
from types import MappingProxyType
from urllib.parse import urlencode

from customer import fail
from providers.gateway import compact, request, setting, validate_fields


class LogisticsProvider(ABC):
    provider_name: str

    def validate_config(self, env_mode):
        return []

    def validate_waybill(self, company, tracking_no):
        if not 2 <= len(company) <= 40 or not re.fullmatch(r"[A-Za-z0-9-]{6,40}", tracking_no):
            fail(422, "INVALID_LOGISTICS_INFO", "承运商需 2–40 字，运单号需 6–40 位字母、数字或连字符")

    @abstractmethod
    def query_tracks(self, company, tracking_no, local_events, phone="", store_id="", order_no=""): ...

    def verify_webhook(self, headers, raw_body):
        fail(501, "PROVIDER_NOT_IMPLEMENTED", "物流回调尚未接入")


class ManualLogisticsProvider(LogisticsProvider):
    provider_name = "MANUAL"

    def query_tracks(self, company, tracking_no, local_events, phone="", store_id="", order_no=""):
        return dict(events=local_events, track_source="LOCAL", degraded=False)


pool = ThreadPoolExecutor(max_workers=8)


def fallback(events):
    return dict(events=events, track_source="LOCAL_FALLBACK", degraded=True)


class ThirdPartyLogisticsProvider(LogisticsProvider):
    timeout = 3

    def fetch_tracks(self, company, tracking_no):
        raise NotImplementedError

    def query_tracks(self, company, tracking_no, local_events, phone="", store_id="", order_no=""):
        future = pool.submit(self.fetch_tracks, company, tracking_no)
        try:
            events = future.result(timeout=self.timeout)
            if not isinstance(events, list) or not all(isinstance(event, dict) for event in events):
                return fallback(local_events)
            return dict(events=events, track_source="THIRD_PARTY", degraded=False)
        except Exception:
            future.cancel()
            return fallback(local_events)


CARRIERS = {
    "shunfeng": "顺丰 顺丰速运", "zhongtong": "中通 中通快递", "yuantong": "圆通 圆通速递", "shentong": "申通 申通快递",
    "yunda": "韵达 韵达快递", "jtexpress": "极兔 极兔速递", "jd": "京东 京东物流", "ems": "邮政ems",
    "youzhengguonei": "邮政 中国邮政 邮政快递包裹", "debangkuaidi": "德邦 德邦快递", "cainiaozhisong": "菜鸟 菜鸟速递",
}
CODES = {alias: code for code, names in CARRIERS.items() for alias in [code, *names.split()]}
STATES = {"0": "在途", "1": "揽收", "2": "疑难", "3": "签收", "4": "退签", "5": "派件", "6": "退回", "7": "转投"}


def merged(remote, local):
    events = {}
    for event in local + remote:
        stamp = datetime.fromisoformat(event.get("time") or event["occurred_at"])
        if stamp.tzinfo is None:
            stamp = stamp.replace(tzinfo=timezone(timedelta(hours=8)))
        events[stamp, event["description"].strip()] = event
    return [events[key] for key in sorted(events, reverse=True)]


DASH = r"\u2010-\u2015−﹘﹣－\-"
SEPARATOR = rf"[\s.．·{DASH}]*"
MOBILE = re.compile(
    rf"(?:(?P<country>\+86{SEPARATOR})|(?<!\d))"
    rf"(?P<phone>1{SEPARATOR}[3-9](?:{SEPARATOR}\d){{9}})(?!\d)"
)
CLAUSE_BREAK = re.compile(r"[,，。；;！？!?\n\r]|1[3-9]\d\*{4}\d{4}")
CONTACT = re.compile(
    r"电话|手机|联系|派件员|快递员|收件人|拨打|致电|备用|客服|座机|热线|"
    r"(?<![a-z])(?:tel|phone|mobile|mob|call|contact|courier|cell|fax|sms|ph)(?:ab?|b|id|no|wx|sf|yt)?(?![a-z])",
    re.I | re.ASCII,
)
WAYBILL_LABEL = re.compile(r"(?:运单编号|运单号|快递单号?|物流单号|物流编号|单号)[为是：:#\s【\[（(「『]*\Z")
WAYBILL_BOUNDARY = re.compile(rf"[^A-Za-z0-9\s{DASH}]")
WAYBILL_SUFFIX = re.compile(rf"[A-Za-z0-9{DASH}]*")
WAYBILL_SEPARATOR = re.compile(rf"[\s{DASH}]")


def mask_tracking_text(text, tracking_no):
    normalized_full = WAYBILL_SEPARATOR.sub("", tracking_no or "").upper()
    tracking_digits = re.sub(r"\D", "", normalized_full)
    previous = 0

    def mask(match):
        nonlocal previous
        # The response path also processes already masked cache entries.
        left = CLAUSE_BREAK.split(text[previous:match.start()])[-1]
        previous = match.end()
        digits = re.sub(r"\D", "", match["phone"])
        if normalized_full and not match["country"] and not CONTACT.search(left):
            suffix = WAYBILL_SUFFIX.match(text, match.end())[0]
            full = WAYBILL_SEPARATOR.sub("", match["phone"] + suffix).upper()
            # Include whole adjacent tokens, even when a prefix is split as "SF - 139...".
            for part in reversed(WAYBILL_BOUNDARY.split(left)[-1].split()):
                token = WAYBILL_SEPARATOR.sub("", part).upper()
                full = token + full
                if token and len(full) >= len(normalized_full):
                    break
            if full == normalized_full or (not suffix and digits == tracking_digits and WAYBILL_LABEL.search(left)):
                return match[0]
        return (match["country"] or "") + digits[:3] + "****" + digits[-4:]

    return MOBILE.sub(mask, text)


class Kuaidi100Provider(LogisticsProvider):
    provider_name = "KUAIDI100"

    def __init__(self):
        self.lock = Lock()
        self.reset()

    def reset(self, clock=monotonic):
        with self.lock:
            self.clock = clock
            self.cache = OrderedDict()
            self.pending = {}
            self.counts = dict(hits=0, misses=0, fallbacks=0)

    @property
    def stats(self):
        with self.lock:
            return MappingProxyType(self.counts.copy())

    def validate_config(self, env_mode):
        errors = validate_fields(("KUAIDI100_CUSTOMER", "KUAIDI100_KEY", "KUAIDI100_API_URL"), env_mode)
        try:
            if not 0 < float(os.getenv("KUAIDI100_TIMEOUT_SECONDS", "3")) <= 10:
                errors.append("KUAIDI100_TIMEOUT_SECONDS")
        except ValueError:
            errors.append("KUAIDI100_TIMEOUT_SECONDS")
        return errors

    def fetch_tracks(self, code, number, phone, timeout):
        fields = dict(com=code, num=number)
        if code == "shunfeng" and re.fullmatch(r"[0-9]{4,}", phone):
            fields["phone"] = phone[-4:]
        param, customer = compact(fields), setting("KUAIDI100_CUSTOMER")
        signature = hashlib.md5((param + setting("KUAIDI100_KEY") + customer).encode()).hexdigest().upper()
        body = urlencode(dict(customer=customer, param=param, sign=signature)).encode()
        raw, _ = request(setting("KUAIDI100_API_URL"), body, timeout=timeout)
        reply = json.loads(raw)
        if reply.get("status") != "200" or str(reply.get("returnCode", "200")) != "200" or not isinstance(reply["data"], list):
            raise ValueError("tracking")
        events = []
        for item in reply["data"]:
            text = item.get("context") or item.get("description")
            if not isinstance(text, str) or not text.strip():
                raise ValueError("tracking")
            datetime.fromisoformat(item["ftime"])
            state = str(item.get("status") or reply.get("state", "0"))
            events.append(dict(time=item["ftime"], description=mask_tracking_text(text, number),
                               status=STATES.get(state, state), source="KUAIDI100"))
        return events

    def cached(self, key):
        timeout = float(os.getenv("KUAIDI100_TIMEOUT_SECONDS", "3"))
        limit = max(1, int(os.getenv("KUAIDI100_CACHE_MAX_ITEMS", "1024")))
        ttl = float(os.getenv("KUAIDI100_CACHE_TTL_SECONDS", "300"))
        cooldown = float(os.getenv("KUAIDI100_ERROR_COOLDOWN_SECONDS", "30"))
        with self.lock:
            if key in self.cache and self.cache[key][0] > self.clock():
                self.cache.move_to_end(key)
                self.counts["hits"] += 1
                return self.cache[key][1]
            future = self.pending.get(key)
            if not future:
                self.counts["misses"] += 1
                future = self.pending[key] = pool.submit(self.fetch_tracks, *key[2:], timeout)
        try:
            events = future.result(timeout=timeout)
        except Exception:
            future.cancel()
            events = None
        with self.lock:
            if self.pending.get(key) is future:
                del self.pending[key]
                self.cache[key] = self.clock() + (ttl if events is not None else cooldown), events
                self.cache.move_to_end(key)
                while len(self.cache) > limit:
                    self.cache.popitem(last=False)
        return events

    def query_tracks(self, company, tracking_no, local_events, phone="", store_id="", order_no=""):
        try:
            code = CODES.get((company or "").strip().lower())
            if not code:
                logging.info("Tracking unavailable: unsupported carrier")
            elif tracking_no and not self.validate_config(os.getenv("RAG_ENV", "development")):
                verifier = re.sub(r"[^0-9]", "", phone)[-4:] if code == "shunfeng" else ""
                events = self.cached((store_id, order_no, code, tracking_no, verifier))
                if events is not None:
                    return dict(events=merged(events, local_events), track_source="THIRD_PARTY", degraded=False)
        except Exception:
            logging.warning("Tracking unavailable: invalid response or configuration")
        with self.lock:
            self.counts["fallbacks"] += 1
        return fallback(local_events)


Kuaidi100LogisticsProvider = Kuaidi100Provider
kuaidi100 = Kuaidi100Provider()


class CainiaoLogisticsProvider(ThirdPartyLogisticsProvider):
    provider_name = "CAINIAO"


def logistics_provider():
    name = os.getenv("RAG_LOGISTICS_PROVIDER", "manual")
    if name == "kuaidi100":
        return kuaidi100
    provider = {"manual": ManualLogisticsProvider,
                "cainiao": CainiaoLogisticsProvider}.get(name)
    if not provider:
        fail(503, "PROVIDER_CONFIG_INVALID", "物流渠道配置无效")
    return provider()
