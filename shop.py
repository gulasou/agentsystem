import json
import os
import re
from http.client import HTTPSConnection, HTTPException
from pathlib import Path
from urllib.parse import urlsplit

from merchant import Shipment, current


ROOT = Path(__file__).parent
BASE_PRODUCTS = json.loads((ROOT / "knowledge/products.json").read_text(encoding="utf-8"))
BASE_ORDERS = json.loads((ROOT / "demo_orders.json").read_text(encoding="utf-8"))
# 原网页使用固定演示顾客，App 单独验证设备凭证。
DEMO_CUSTOMER = "demo"


def demo_shop():
    return {
        "name": current.get().name, "id": current.get().id,
        "products": [{"id": sku, "name": p["name"], "price": p["specs"]["售价"]}
                     for sku, p in current.get().products.items()],
        "orders": [{"number": number, "name": current.get().catalog[order["product"]]["name"]}
                   for number, order in current.get().orders.items() if order["customer"] == DEMO_CUSTOMER],
    }


def remote_shipment(order_id, order):
    url = urlsplit(os.environ.get("RAG_LOGISTICS_URL", ""))
    if url.scheme != "https" or not url.hostname:
        raise ValueError("物流接口未配置")
    conn = HTTPSConnection(url.hostname, url.port, timeout=8)
    headers = {"Content-Type": "application/json"}
    if key := os.environ.get("RAG_LOGISTICS_KEY"):
        headers["Authorization"] = f"Bearer {key}"
    try:
        body = json.dumps({"order_id": order_id, "tracking": order.get("tracking")})
        path = (url.path or "/") + ("?" + url.query if url.query else "")
        conn.request("POST", path, body, headers)
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError("物流接口不可用")
        return Shipment.model_validate_json(response.read(65536)).model_dump()
    finally:
        conn.close()


def lookup_shipment(customer, number):
    for order_id, order in current.get().orders.items():
        if number and order["customer"] == customer and number in (order_id, order.get("tracking")):
            shipment = remote_shipment(order_id, order) if current.get().remote else order
            return {
                "order_id": order_id, "product": order["name"] if "name" in order else current.get().catalog[order["product"]]["name"],
                "status": shipment["status"], "carrier": shipment.get("carrier"),
                "tracking": shipment.get("tracking"), "events": shipment["events"],
            }
    return None


def reply(mode, answer, action="answer", **extra):
    return {"mode": mode, "action": action, "answer": answer, "citations": [], **extra}


NUMBER = re.compile(r"(?<![A-Z0-9])[A-Z]{0,4}\d{6,24}(?![A-Z0-9])", re.I)


def shipping_reply(question, previous, *, requested=False):
    numbers = NUMBER.findall(question.upper())
    intent = re.search(r"物流|快递(?!费|外箱)|包裹|运单|发货|发了没|到哪|到货|什么时候到|"
                       r"查.*订单|订单(号|状态|进度|发|呢|在哪)|我的货|配送|派送", question)
    if not requested and not intent and not numbers and not (previous == "shipping" and re.fullmatch(r"[a-zA-Z0-9 -]+", question)):
        return None
    if len(numbers) != 1:
        return reply("shipping", "请提供一个订单号或运单号，也可以直接在订单列表中选择。",
                     "clarify", follow_up_to="shipping")
    try:
        shipment = lookup_shipment(current.get().customer, numbers[0])
    except (OSError, HTTPException, ValueError):
        return reply("shipping", "物流接口暂时不可用，请稍后重试或联系人工客服。", "handoff")
    if not shipment:
        return reply("shipping", "在您的订单中未查到这个号码，请核对后重新输入，或联系人工客服。",
                     "clarify", follow_up_to="shipping")
    lines = [f"订单 {shipment['order_id']} · {shipment['product']} · {shipment['status']}"]
    if shipment["tracking"]:
        lines.append(f"{shipment['carrier']}  {shipment['tracking']}")
    lines.extend(shipment["events"])
    return reply("shipping", "\n".join(lines), shipment=shipment, remote=current.get().remote)


FIELDS = {
    "售价": "价格|价钱|售价|多少钱|多少元|怎么卖|多贵",
    "容量": "容量|多少毫升|能装多少水|多少ml",
    "尺寸": "尺寸|长宽|多宽|多高|大小|a4",
    "材质": "材质|材料|面料|什么做的|不锈钢|纯棉",
    "颜色": "颜色|配色|几种色|什么色|白色|绿色",
    "保温": "保温|能保多久|保几小时",
    "清洗": "清洗|怎么洗|机洗|洗碗机|能洗|水洗",
}


def format_specs(specs):
    return "\n".join(f"{k}　{v}" for k, v in specs.items())


def product_article(sku):
    product = current.get().products[sku]
    return {
        "id": sku, "title": product["name"], "document": current.get().name + " · 商品资料",
        "source": current.get().source(sku), "visibility": "public",
        "text": format_specs(product["specs"]),
    }


def product_prompt():
    if not current.get().products:
        return reply("product", "目前没有可查询的商品，请联系人工客服。", "handoff")
    names = "、".join(p["name"] for p in current.get().products.values())
    return reply("product", f"本店有{names}。您想了解哪一款？请回复商品名或点选商品。", "clarify")


def product_reply(question, product_id):
    q = question.lower()
    matches = [sku for sku, p in current.get().products.items()
               if any(word.lower() in q for word in [sku.lower(), p["name"], *p["aliases"]])]
    if len(matches) > 1:
        return reply("product", "请一次选择一款商品，我帮您核对具体参数。", "clarify")
    # 商品名中的“保温”本身不表示询问保温时长。
    query = q.replace("保温杯", "")
    fields = [key for key, pattern in FIELDS.items() if re.search(pattern, query)]
    if not matches and not fields and not re.search("多大|这款|这个商品|商品介绍|有哪些商品|有什么商品|卖什么|有货|库存", q):
        return None
    if matches:
        product_id = matches[0]
    elif product_id not in current.get().products or not re.match("这|它|那|还有|有|请问|多|能|怎么|什么|几|价格|售价|容量|颜色|配色|尺寸|材质|面料|保温|清洗", q):
        return product_prompt()
    product = current.get().products[product_id]
    specs = product["specs"]
    if "多大" in query and "尺寸" not in fields:
        fields.append("容量" if "容量" in specs else "尺寸")
    if not fields and (re.search("介绍|参数|详情|规格|怎么样", q)
                       or q.strip(" ?？。！") in [product_id.lower(), product["name"], *product["aliases"]]):
        fields = list(specs)
    if not fields or any(k not in specs for k in fields) or re.search("库存|有货|现货|优惠|打折", q):
        return reply("product", f"现有资料无法确认{product['name']}的这项信息，请联系人工客服核实。",
                     "handoff", product_id=product_id)
    text = format_specs({k: specs[k] for k in fields})
    return reply("product", f"{product['name']}\n{text}", product_id=product_id,
                 citations=[product_article(product_id)])


def handoff():
    return reply("shop", "请填写下面的工单，提交后坐席可以查看并回复。", "handoff")


def direct_reply(question):
    if re.search("(退货|寄回|退回).*(物流|运单|到哪|签收了吗)", question):
        return reply("shipping", "目前只能查询发给您的包裹。退货物流请联系人工客服核实。", "handoff")
    if re.fullmatch(r"(你好|您好|在吗|在不在|哈喽|hi|hello)[呀啊嘛吗？！!?.。~～ ]*", question.lower()):
        return reply("shop", "您好！我可以帮您选商品、查物流，也可以解答退换货问题。")


def shop_reply(question, previous, product_id):
    if re.search("转人工|找人工|人工客服", question):
        return handoff()
    if re.search("退款|退货|退换|换货|退回|运费|邮费|邮资|快递费|拆封|破损|能退|可以退|发错|退的钱", question):
        return None
    return shipping_reply(question, previous) or product_reply(question, product_id)
