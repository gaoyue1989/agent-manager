---
name: report-builder
displayName: 报告构建
description: 生成可交付的 HTML/PDF 分析报告：自包含模板、base64 内嵌图表、KPI 区块、SQL 附录与 PDF 导出步骤。需要产出报告文件时加载本技能。
license: "MIT"
metadata:
  author: "agentmanager"
  version: "1.0.0"
---

# 分析报告构建

## 报告结构（固定顺序）

1. **标题 + 副标题**：主题、数据源、统计区间。
2. **KPI 卡片**：3-4 个核心指标（值 + 口径简称）。
3. **结论**：3-5 条，带数字，事实与推断分开。
4. **图表**：每图一个小标题，图下写一句读图结论。
5. **明细表**：TopN 或分组结果，列名用业务语言。
6. **附录**：口径说明、最终 SQL（`<details>` 折叠）、生成时间。

## 自包含 HTML（前端 present_file 可直接预览）

关键约束：前端预览 iframe 禁用脚本，HTML 里的图表必须是 **base64 内嵌 PNG**，不能依赖 CDN 或外部 JS。

```python
import base64
from pathlib import Path

import pandas as pd
from jinja2 import Template

report_dir = Path("/workspace/report")
metrics = pd.read_csv("/workspace/analysis/metrics.csv")
chart_b64 = base64.b64encode((report_dir / "charts.png").read_bytes()).decode()

template = Template("""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>{{ title }}</title>
<style>
 body{font-family:"Noto Sans CJK SC","PingFang SC",system-ui,sans-serif;margin:0;background:#f8fafc;color:#0f172a}
 main{max-width:960px;margin:0 auto;padding:32px 24px}
 h1{font-size:24px;margin:0 0 4px}.meta{color:#64748b;font-size:13px}
 .kpis{display:flex;gap:16px;margin:24px 0}
 .kpi{flex:1;background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:16px}
 .kpi b{display:block;font-size:26px}.kpi span{color:#64748b;font-size:12px}
 img{width:100%;border-radius:12px;background:#fff}
 table{width:100%;border-collapse:collapse;background:#fff;border-radius:12px;overflow:hidden;font-size:13px}
 th,td{padding:8px 12px;text-align:left;border-bottom:1px solid #f1f5f9}
 details{background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:12px 16px;margin-top:24px}
 pre{white-space:pre-wrap;font-size:12px;color:#334155}
</style></head><body><main>
<h1>{{ title }}</h1><p class="meta">{{ subtitle }}</p>
<div class="kpis">{% for k in kpis %}<div class="kpi"><b>{{ k.value }}</b><span>{{ k.label }}</span></div>{% endfor %}</div>
{% for item in sections %}
<h2>{{ item.heading }}</h2>{% if item.chart %}<img src="data:image/png;base64,{{ chart_b64 }}" alt="{{ item.heading }}">{% endif %}
{% if item.text %}<p>{{ item.text }}</p>{% endif %}
{% if item.table %}<table><thead><tr>{% for c in item.table.columns %}<th>{{ c }}</th>{% endfor %}</tr></thead>
<tbody>{% for row in item.table.rows %}<tr>{% for c in item.table.columns %}<td>{{ row[c] }}</td>{% endfor %}</tr>{% endfor %}</tbody></table>{% endif %}
{% endfor %}
<details><summary>附录：最终 SQL 与口径</summary><pre>{{ sql }}</pre></details>
</main></body></html>""")

html = template.render(
    title="订单销售分析（2026-11）",
    subtitle="数据源 sales.orders · 统计区间 2026-11-01 至 2026-11-30 · 生成于 2026-12-07",
    kpis=[
        {"label": "GMV（元）", "value": "2,401.51"},
        {"label": "订单数", "value": "10"},
        {"label": "客单价（元）", "value": "240.15"},
    ],
    chart_b64=chart_b64,
    sections=[
        {"heading": "趋势与构成", "chart": True, "text": "11 月 GMV 集中在月初与月中两笔大额订单。"},
        {"heading": "明细", "table": {"columns": list(metrics.columns), "rows": metrics.round(2).to_dict("records")}},
    ],
    sql="SELECT status, COUNT(*) AS orders, SUM(amount) AS gmv\nFROM sales.orders\nWHERE created_at >= '2026-11-01' AND created_at < '2026-12-01'\nGROUP BY status;",
)
(report_dir / "report-orders-202611.html").write_text(html, encoding="utf-8")
```

## PDF 导出

沙箱镜像已装 WeasyPrint 与 Noto CJK 字体：

```python
from weasyprint import HTML

HTML(string=html).write_pdf("/workspace/report/report-orders-202611.pdf")
```

PDF 与 HTML 共用同一份 HTML 字符串，避免两套内容不一致；WeasyPrint 不执行脚本，样式需写在 `<style>` 内。

## 交付清单

1. 文件命名：`report-<主题>-<yyyymm>.html|pdf`、`dashboard-<主题>.html`、`metrics-<主题>.csv`。
2. `present_file` 展示 HTML/PDF/CSV；交互看板走 `create_upload_url` + `curl` + `present_url`。
3. 交付前自检：
   - 标题日期区间与 SQL 的 WHERE 条件一致；
   - KPI 数字与明细表可对上；
   - HTML 中无外链（`grep -o 'https\?://[^"]*'` 只应出现在用户明确要求的外部链接）；
   - 图片为 `data:image/png;base64,` 内嵌；
   - 文件大小合理（单份报告通常 < 2MB，交互看板 3-5MB）。
