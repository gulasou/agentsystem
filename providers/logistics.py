from abc import ABC, abstractmethod
from concurrent.futures import ThreadPoolExecutor
import os
import re

from customer import fail


class LogisticsProvider(ABC):
    provider_name: str

    def validate_config(self, env_mode):
        return []

    def validate_waybill(self, company, tracking_no):
        if not 2 <= len(company) <= 40 or not re.fullmatch(r"[A-Za-z0-9-]{6,40}", tracking_no):
            fail(422, "INVALID_LOGISTICS_INFO", "承运商需 2–40 字，运单号需 6–40 位字母、数字或连字符")

    @abstractmethod
    def query_tracks(self, company, tracking_no, local_events): ...

    def verify_webhook(self, headers, raw_body):
        fail(501, "PROVIDER_NOT_IMPLEMENTED", "物流回调尚未接入")


class ManualLogisticsProvider(LogisticsProvider):
    provider_name = "MANUAL"

    def query_tracks(self, company, tracking_no, local_events):
        return dict(events=local_events, track_source="LOCAL", degraded=False)


pool = ThreadPoolExecutor(max_workers=8)


def fallback(events):
    return dict(events=events, track_source="LOCAL_FALLBACK", degraded=True)


class ThirdPartyLogisticsProvider(LogisticsProvider):
    timeout = 3

    def fetch_tracks(self, company, tracking_no):
        raise NotImplementedError

    def query_tracks(self, company, tracking_no, local_events):
        future = pool.submit(self.fetch_tracks, company, tracking_no)
        try:
            events = future.result(timeout=self.timeout)
            if not isinstance(events, list) or not all(isinstance(event, dict) for event in events):
                return fallback(local_events)
            return dict(events=events, track_source="THIRD_PARTY", degraded=False)
        except Exception:
            future.cancel()
            return fallback(local_events)


class Kuaidi100LogisticsProvider(ThirdPartyLogisticsProvider):
    provider_name = "KUAIDI100"


class CainiaoLogisticsProvider(ThirdPartyLogisticsProvider):
    provider_name = "CAINIAO"


def logistics_provider():
    name = os.getenv("RAG_LOGISTICS_PROVIDER", "manual")
    provider = {"manual": ManualLogisticsProvider, "kuaidi100": Kuaidi100LogisticsProvider,
                "cainiao": CainiaoLogisticsProvider}.get(name)
    if not provider:
        fail(503, "PROVIDER_CONFIG_INVALID", "物流渠道配置无效")
    return provider()
