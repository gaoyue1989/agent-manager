#!/usr/bin/env python3
"""本地端到端验证：MCP 取数 → 生成报告/看板 → 签名上传 → 浏览器 URL。

只依赖 data-gateway 的 venv（mcp SDK + 标准库），用于在无集群环境下验证
「模型会走的同一条链路」。真实 Agent 在沙箱里用 pandas/plotly 渲染高质量报告，
这里用内联 SVG + 原生 JS，重点验证交互脚本能在 present_url 打开的页面里执行。
"""

from __future__ import annotations

import asyncio
import csv
import io
import json
import os
import sys
import urllib.request
from datetime import datetime
from decimal import Decimal
from pathlib import Path

from mcp import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client

BASE = os.environ.get("GATEWAY_URL", "http://127.0.0.1:18090")
TOKEN = os.environ.get("GATEWAY_AUTH_TOKEN", "devtoken")
OUT = Path(os.environ.get("DEMO_OUT", Path(__file__).resolve().parent.parent / ".runtime" / "report"))
START, END = "2026-11-01", "2026-12-01"

failures: list[str] = []


def check(name: str, condition: bool, detail: str = "") -> None:
    mark = "PASS" if condition else "FAIL"
    print(f"[{mark}] {name}{(' — ' + detail) if detail else ''}")
    if not condition:
        failures.append(name)


def money(value: object) -> str:
    return f"{Decimal(str(value or 0)):,.2f}"


class Gateway:
    def __init__(self, session: ClientSession) -> None:
        self.session = session

    async def call(self, name: str, **arguments: object) -> dict:
        result = await self.session.call_tool(name, arguments)
        if result.is_error:
            raise RuntimeError(f"{name} returned isError: {result.content!r}")
        return json.loads(result.content[0].text)


def svg_line(daily: list[dict], width: int = 860, height: int = 260) -> str:
    pad_l, pad_r, pad_t, pad_b = 56, 16, 18, 34
    plot_w = width - pad_l - pad_r
    plot_h = height - pad_t - pad_b
    values = [float(row["gmv"]) for row in daily] or [0.0]
    vmax = max(values) * 1.15 or 1.0
    step = plot_w / max(len(values) - 1, 1)
    points = [
        (pad_l + index * step, pad_t + plot_h - (value / vmax) * plot_h)
        for index, value in enumerate(values)
    ]
    poly = " ".join(f"{x:.1f},{y:.1f}" for x, y in points)
    area = f"{points[0][0]:.1f},{pad_t + plot_h:.1f} {poly} {points[-1][0]:.1f},{pad_t + plot_h:.1f}"
    grid = "".join(
        f'<line x1="{pad_l}" y1="{pad_t + plot_h - index * plot_h / 4:.1f}" '
        f'x2="{width - pad_r}" y2="{pad_t + plot_h - index * plot_h / 4:.1f}" '
        'stroke="#e2e8f0" stroke-dasharray="4 4"/>'
        f'<text x="{pad_l - 8}" y="{pad_t + plot_h - index * plot_h / 4 + 4:.1f}" text-anchor="end" '
        f'font-size="10" fill="#94a3b8">{vmax * index / 4:,.0f}</text>'
        for index in range(5)
    )
    dots = "".join(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="3" fill="#2563eb"/>' for x, y in points)
    labels = "".join(
        f'<text x="{x:.1f}" y="{height - 10}" text-anchor="middle" font-size="10" fill="#64748b">'
        f'{daily[index]["dt"][5:]}</text>'
        for index, (x, _) in enumerate(points)
        if index % 2 == 0 or len(points) <= 8
    )
    return (
        f'<svg viewBox="0 0 {width} {height}" width="100%" role="img" aria-label="每日 GMV 趋势">'
        f'{grid}<polygon points="{area}" fill="#2563eb" opacity="0.12"/>'
        f'<polyline points="{poly}" fill="none" stroke="#2563eb" stroke-width="2"/>{dots}{labels}</svg>'
    )


def svg_bars(channels: list[dict], width: int = 860, height: int = 240) -> str:
    if not channels:
        return ""
    pad_l, pad_b, bar_gap = 150, 28, 10
    bar_h = max((height - pad_b - 20) / len(channels) - bar_gap, 8)
    vmax = max(float(row["gmv"]) for row in channels) or 1.0
    rows = []
    for index, row in enumerate(channels):
        y = 12 + index * (bar_h + bar_gap)
        bar_w = (float(row["gmv"]) / vmax) * (width - pad_l - 90)
        rows.append(
            f'<text x="{pad_l - 10}" y="{y + bar_h / 2 + 4:.1f}" text-anchor="end" font-size="12" fill="#334155">'
            f'{row["channel"]}</text>'
            f'<rect x="{pad_l}" y="{y:.1f}" width="{bar_w:.1f}" height="{bar_h:.1f}" rx="4" fill="#0ea5e9"/>'
            f'<text x="{pad_l + bar_w + 8:.1f}" y="{y + bar_h / 2 + 4:.1f}" font-size="11" fill="#475569">'
            f'{money(row["gmv"])}</text>'
        )
    return (
        f'<svg viewBox="0 0 {width} {height}" width="100%" role="img" aria-label="渠道 GMV">'
        f'{"".join(rows)}</svg>'
    )


def table_html(columns: list[str], rows: list[list], limit: int = 12) -> str:
    head = "".join(f"<th>{column}</th>" for column in columns)
    body = "".join(
        "<tr>" + "".join(f"<td>{value}</td>" for value in row) + "</tr>"
        for row in rows[:limit]
    )
    return f"<table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>"


def report_html(ctx: dict) -> str:
    kpis = "".join(
        f'<div class="kpi"><b>{item["value"]}</b><span>{item["label"]}</span></div>'
        for item in ctx["kpis"]
    )
    return f"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>订单销售分析（2026-11）</title>
<style>
 body{{font-family:"Noto Sans CJK SC","PingFang SC",system-ui,sans-serif;margin:0;background:#f8fafc;color:#0f172a}}
 main{{max-width:960px;margin:0 auto;padding:32px 24px}}
 h1{{font-size:24px;margin:0 0 4px}} .meta{{color:#64748b;font-size:13px}}
 .kpis{{display:flex;gap:16px;margin:24px 0}}
 .kpi{{flex:1;background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:16px}}
 .kpi b{{display:block;font-size:26px}} .kpi span{{color:#64748b;font-size:12px}}
 section{{background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:16px;margin-bottom:16px}}
 table{{width:100%;border-collapse:collapse;font-size:13px}}
 th,td{{padding:8px 10px;text-align:left;border-bottom:1px solid #f1f5f9}}
 details{{margin-top:8px}} pre{{white-space:pre-wrap;font-size:12px;color:#334155}}
</style></head><body><main>
<h1>订单销售分析（2026-11）</h1>
<p class="meta">数据源 {ctx["datasource"]} · 区间 {ctx["range"]} · 生成于 {ctx["generated_at"]} · 静态报告（无脚本）</p>
<div class="kpis">{kpis}</div>
<section><h2>每日 GMV（元）</h2>{ctx["line_svg"]}</section>
<section><h2>渠道构成（元）</h2>{ctx["bars_svg"]}</section>
<section><h2>渠道明细</h2>{ctx["channel_table"]}</section>
<section><h2>订单明细（前 12 行）</h2>{ctx["detail_table"]}
<details><summary>最终 SQL</summary><pre>{ctx["sql"]}</pre></details></section>
</main></body></html>"""


def dashboard_html(ctx: dict) -> str:
    template = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>销售看板（交互）</title>
<style>
 body{font-family:"Noto Sans CJK SC","PingFang SC",system-ui,sans-serif;margin:0;background:#0f172a;color:#e2e8f0}
 main{max-width:1020px;margin:0 auto;padding:28px 24px}
 h1{font-size:22px;margin:0 0 6px} .meta{color:#94a3b8;font-size:12px}
 .kpis{display:flex;gap:14px;margin:20px 0}
 .kpi{flex:1;background:#1e293b;border-radius:12px;padding:14px}
 .kpi b{display:block;font-size:24px;color:#f8fafc} .kpi span{color:#94a3b8;font-size:12px}
 section{background:#1e293b;border-radius:12px;padding:16px;margin-bottom:16px}
 .filters{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:12px}
 button{background:#334155;color:#e2e8f0;border:0;border-radius:8px;padding:6px 14px;font-size:13px;cursor:pointer}
 button.active{background:#2563eb;color:#fff}
 svg{width:100%} .grid{stroke:#334155;stroke-dasharray:4 4}
 text{fill:#94a3b8}
</style></head><body><main>
<h1>销售看板（交互）</h1>
<p class="meta">__META__ · 点击渠道筛选，图表与 KPI 实时重算（脚本在真实标签页执行）</p>
<div class="kpis" id="kpis"></div>
<section>
  <div class="filters" id="filters"></div>
  <svg viewBox="0 0 900 300" id="chart"></svg>
</section>
</main>
<script>
const DATA = __DATA__;
let active = "全部";
const money = v => v.toLocaleString("zh-CN", {minimumFractionDigits: 2, maximumFractionDigits: 2});
function rows() {
  return active === "全部" ? DATA.days : DATA.byChannel.filter(r => r.channel === active);
}
function render() {
  const data = rows();
  document.querySelectorAll("#filters button").forEach(b => b.classList.toggle("active", b.dataset.channel === active));
  const gmv = data.reduce((s, r) => s + r.gmv, 0);
  const orders = data.reduce((s, r) => s + r.orders, 0);
  document.getElementById("kpis").innerHTML = [
    ["GMV（元）", money(gmv)], ["订单数", orders], ["客单价（元）", orders ? money(gmv / orders) : "0.00"]
  ].map(([label, value]) => `<div class="kpi"><b>${value}</b><span>${label}</span></div>`).join("");
  const svg = document.getElementById("chart");
  const padL = 60, padB = 30, w = 900, h = 300;
  const max = Math.max(...data.map(r => r.gmv), 1) * 1.15;
  const step = (w - padL - 20) / Math.max(data.length - 1, 1);
  const pts = data.map((r, i) => [padL + i * step, h - padB - (r.gmv / max) * (h - padB - 20)]);
  const grid = [0, 1, 2, 3, 4].map(i => {
    const y = 20 + (h - padB - 20) * i / 4;
    return `<line class="grid" x1="${padL}" y1="${y}" x2="${w - 20}" y2="${y}"/>` +
      `<text x="${padL - 8}" y="${y + 4}" text-anchor="end" font-size="10">${Math.round(max * (4 - i) / 4).toLocaleString()}</text>`;
  }).join("");
  const poly = pts.map(([x, y]) => `${x.toFixed(1)},${y.toFixed(1)}`).join(" ");
  const dots = pts.map(([x, y], i) => `<circle cx="${x.toFixed(1)}" cy="${y.toFixed(1)}" r="4" fill="#38bdf8"><title>${data[i].dt} ${money(data[i].gmv)}</title></circle>`).join("");
  const labels = pts.map(([x], i) => i % 3 === 0
    ? `<text x="${x.toFixed(1)}" y="${h - 8}" text-anchor="middle" font-size="10">${data[i].dt.slice(5)}</text>`
    : "").join("");
  svg.innerHTML = grid + `<polyline points="${poly}" fill="none" stroke="#38bdf8" stroke-width="2"/>` + dots + labels;
}
document.getElementById("filters").innerHTML = ["全部", ...DATA.channels]
  .map(c => `<button data-channel="${c}">${c}</button>`).join("");
document.getElementById("filters").addEventListener("click", e => {
  const btn = e.target.closest("button");
  if (!btn) return;
  active = btn.dataset.channel;
  render();
});
render();
</script></body></html>"""
    return (
        template.replace("__META__", ctx["meta"])
        .replace("__DATA__", json.dumps(ctx["dashboard_data"], ensure_ascii=False))
    )


def fetch(url: str) -> bytes:
    with urllib.request.urlopen(url, timeout=30) as response:
        return response.read()


def put(url: str, payload: bytes, mime: str) -> dict:
    request = urllib.request.Request(
        url, data=payload, method="PUT", headers={"Content-Type": mime}
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read())


async def run() -> None:
    headers = {"Authorization": f"Bearer {TOKEN}", "X-User-Id": "local-demo"}
    async with create_mcp_http_client(headers=headers) as http:
        async with streamable_http_client(f"{BASE}/mcp", http_client=http) as (read, write):
            async with ClientSession(read, write) as session:
                await session.initialize()
                tools = sorted(tool.name for tool in (await session.list_tools()).tools)
                check("MCP 工具目录完整（10 个）", len(tools) == 10, ", ".join(tools))
                gw = Gateway(session)

                sources = await gw.call("list_datasources")
                check(
                    "list_datasources",
                    sources["ok"] and any(item["id"] == "sales" for item in sources["datasources"]),
                    ", ".join(f'{item["id"]}({item["type"]})' for item in sources["datasources"]),
                )

                tables = await gw.call("describe_schema", datasource="sales")
                objects = [item["object"] for item in tables.get("objects", [])]
                check("describe_schema 列表", "sales.orders" in objects, ", ".join(objects))

                columns = await gw.call("describe_schema", datasource="sales", object="sales.orders")
                names = [column["name"] for column in columns.get("columns", [])]
                check("describe_schema 列表结构", names == ["id", "customer", "channel", "amount", "status", "created_at"], ", ".join(names))

                sample = await gw.call("sample_rows", datasource="sales", object="sales.orders", limit=3)
                check("sample_rows", sample["ok"] and sample["row_count"] == 3, f"{sample['row_count']} 行")

                sql_line = (
                    "SELECT DATE(created_at) AS dt, SUM(amount) AS gmv, COUNT(*) AS orders "
                    "FROM sales.orders "
                    f"WHERE created_at >= '{START}' AND created_at < '{END}' "
                    "GROUP BY DATE(created_at) ORDER BY dt"
                )
                validated = await gw.call("validate_sql", datasource="sales", sql=sql_line)
                check("validate_sql 通过", validated["ok"] is True, validated.get("normalized_sql", "")[:60])

                rejected = await gw.call("validate_sql", datasource="sales", sql="delete from sales.orders")
                check("写操作被拒绝", rejected["ok"] is False, rejected.get("error", ""))

                escaped = await gw.call("validate_sql", datasource="sales", sql="select * from hr.orders")
                check("越界 schema 被拒绝", escaped["ok"] is False, escaped.get("error", ""))

                outside = await gw.call("sample_rows", datasource="sales", object="hr.orders", limit=2)
                check("sample_rows 越界被拒绝", outside["ok"] is False, outside.get("error", ""))

                explain = await gw.call("explain_sql", datasource="sales", sql=sql_line)
                check("explain_sql", explain["ok"] is True and bool(explain.get("rows")), "返回执行计划")

                daily = await gw.call("run_sql", datasource="sales", sql=sql_line, max_rows=100)
                rows = [dict(zip(daily["columns"], row, strict=False)) for row in daily["rows"]]
                check(
                    "run_sql 按天聚合",
                    daily["ok"] and len(rows) == 12,
                    f"{len(rows)} 天，GMV {money(sum(float(r['gmv']) for r in rows))}",
                )

                sql_channel = (
                    "SELECT channel, COUNT(*) AS orders, ROUND(SUM(amount), 2) AS gmv "
                    "FROM sales.orders "
                    f"WHERE created_at >= '{START}' AND created_at < '{END}' "
                    "GROUP BY channel ORDER BY gmv DESC"
                )
                channel = await gw.call("run_sql", datasource="sales", sql=sql_channel, max_rows=20)
                channel_rows = [
                    {"channel": row[0], "orders": row[1], "gmv": float(row[2] or 0)}
                    for row in channel["rows"]
                ]
                check("run_sql 渠道构成", channel["ok"] and len(channel_rows) == 3, ", ".join(row["channel"] for row in channel_rows))

                detail_sql = (
                    "SELECT id, customer, channel, amount, status, created_at FROM sales.orders "
                    "ORDER BY created_at"
                )
                exported = await gw.call(
                    "export_sql", datasource="sales", sql=detail_sql, format="csv", file_name="orders-202611.csv"
                )
                check(
                    "export_sql 全量导出",
                    exported["ok"] and exported["row_count"] == 12 and "sig=" in exported["download_url"],
                    f'{exported["bytes"]} 字节',
                )
                csv_bytes = fetch(exported["download_url"])
                detail = list(csv.DictReader(io.StringIO(csv_bytes.decode("utf-8"))))
                check("签名下载 CSV", len(detail) == 12, f"{len(detail)} 行（不走模型上下文）")

                listed = await gw.call("list_exports", datasource="sales")
                check("list_exports", any(item["file_id"] == exported["file_id"] for item in listed["exports"]), f'{len(listed["exports"])} 条')

                gmv_total = sum(float(row["gmv"]) for row in rows)
                orders_total = sum(int(row["orders"]) for row in rows)
                channel_map = {row["channel"]: row for row in channel_rows}
                ctx = {
                    "datasource": "sales.orders",
                    "range": f"{START} ~ {END}",
                    "generated_at": datetime.now().strftime("%Y-%m-%d %H:%M"),
                    "kpis": [
                        {"label": "GMV（元）", "value": money(gmv_total)},
                        {"label": "订单数", "value": str(orders_total)},
                        {"label": "客单价（元）", "value": money(gmv_total / orders_total if orders_total else 0)},
                    ],
                    "line_svg": svg_line(rows),
                    "bars_svg": svg_bars(channel_rows),
                    "channel_table": table_html(
                        ["channel", "orders", "gmv"],
                        [[row["channel"], row["orders"], money(row["gmv"])] for row in channel_rows],
                    ),
                    "detail_table": table_html(
                        ["id", "customer", "channel", "amount", "status", "created_at"],
                        [[row["id"], row["customer"], row["channel"], row["amount"], row["status"], row["created_at"]] for row in detail],
                    ),
                    "sql": sql_channel,
                    "meta": f"数据源 sales.orders · 区间 {START} ~ {END} · 交互看板（脚本执行）",
                    "dashboard_data": {
                        "channels": sorted(channel_map),
                        "rows": [
                            {"dt": row["dt"], "gmv": float(row["gmv"]), "orders": int(row["orders"]), "channel": "全部"}
                            for row in rows
                        ],
                    },
                }

                OUT.mkdir(parents=True, exist_ok=True)
                report_path = OUT / "report-orders-202611.html"
                dashboard_path = OUT / "dashboard-orders.html"
                report_path.write_text(report_html(ctx), encoding="utf-8")
                dashboard_path.write_text(
                    dashboard_html({"meta": ctx["meta"], "dashboard_data": dashboard_data(detail)}), encoding="utf-8"
                )
                check("生成静态报告", report_path.stat().st_size > 4000, f"{report_path.stat().st_size} 字节")
                check("生成交互看板", dashboard_path.stat().st_size > 3000, f"{dashboard_path.stat().st_size} 字节")

                urls = {}
                for path, mime in ((report_path, "text/html"), (dashboard_path, "text/html")):
                    created = await gw.call("create_upload_url", file_name=path.name)
                    stored = put(created["upload_url"], path.read_bytes(), mime)
                    urls[path.name] = stored["download_url"]
                    check(f'上传递交 {path.name}', stored["bytes"] == path.stat().st_size, f'{stored["mime_type"]}')

                check("报告可下载", fetch(urls[report_path.name]).startswith(b"<!doctype html"))
                check("看板含脚本", b"<script>" in fetch(urls[dashboard_path.name]))

                print("\n浏览器打开：")
                print(f'  静态报告（present_file 形态）: {urls["report-orders-202611.html"]}')
                print(f'  交互看板（present_url 形态）: {urls["dashboard-orders.html"]}')
                print(f'\n落盘文件（沙箱内等价路径）: {OUT}')

    if failures:
        print(f"\n{len(failures)} 项失败: {', '.join(failures)}")
        sys.exit(1)
    print("\n全部通过")


def dashboard_data(detail: list[dict]) -> dict:
    by_channel: dict[tuple[str, str], dict] = {}
    days: dict[str, dict] = {}
    for row in detail:
        day, channel = row["created_at"][:10], row["channel"]
        amount = float(row["amount"] or 0)
        bucket = by_channel.setdefault(
            (day, channel), {"dt": day, "channel": channel, "gmv": 0.0, "orders": 0}
        )
        bucket["gmv"] += amount
        bucket["orders"] += 1
        total = days.setdefault(day, {"dt": day, "gmv": 0.0, "orders": 0})
        total["gmv"] += amount
        total["orders"] += 1
    return {
        "channels": sorted({row["channel"] for row in detail}),
        "days": [days[key] for key in sorted(days)],
        "byChannel": [by_channel[key] for key in sorted(by_channel)],
    }


if __name__ == "__main__":
    asyncio.run(run())
