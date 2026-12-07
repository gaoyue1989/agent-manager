---
name: data-visualization
displayName: 数据可视化
description: 图表选型与实现：问题类型对应图表、配色与标注规范、中文字体渲染、matplotlib 静态图与 Plotly 自包含交互看板的可运行代码。需要画图或做看板时加载本技能。
license: "MIT"
metadata:
  author: "agentmanager"
  version: "1.0.0"
---

# 数据可视化规范

## 选型：问题 → 图表

| 要回答的问题 | 图表 | 注意 |
|--------------|------|------|
| 随时间怎么变 | 折线图（面积填充辅助） | 时间轴升序，间隔均匀 |
| 类别之间比大小 | 横向条形图（类别多时） | 按值排序，TopN 单列“其他” |
| 构成占比 | 堆叠条形图 / 饼图（≤5 类） | 类别多不用饼图 |
| 两个指标关系 | 散点图 | 样本多时加透明度 |
| 分布形态 | 直方图 / 箱线图 | 说明分箱数量 |
| 转化漏斗 | 漏斗图 / 阶段条形图 | 标注每一步转化率 |
| 地域分布 | 地图（有地理字段时） | 无底图库时用排序条形图替代 |

一图只回答一个问题；需要对比两个不同量纲的指标时用两张图，不要双 Y 轴。

## 视觉规范

- 配色：主色 `#2563eb`，辅助 `#0ea5e9`，强调 `#f59e0b`，负向 `#ef4444`；同一指标全篇同色。
- 去掉上/右边框与多余网格；网格只用横向虚线、透明度 0.3。
- 标题写“指标 + 时间范围 + 单位”，如“每日 GMV（元，2026-11）”。
- 数值标签：金额千分位、百分比 1 位小数；坐标轴单位放标题而不是每个刻度。
- 中文字体必须显式设置，否则沙箱出图为方框。

## 中文字体

```python
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

plt.rcParams["font.sans-serif"] = ["WenQuanYi Zen Hei", "WenQuanYi Micro Hei", "Noto Sans CJK SC", "PingFang SC", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False
```

## 静态图（报告用）

```python
import base64
from pathlib import Path

import pandas as pd
import matplotlib.pyplot as plt

metrics = pd.read_csv("/workspace/analysis/metrics.csv", parse_dates=["dt"])
out = Path("/workspace/report")
out.mkdir(parents=True, exist_ok=True)

fig, axes = plt.subplots(1, 2, figsize=(12, 4.5), dpi=150)

daily = metrics.groupby("dt", as_index=False).agg(gmv=("gmv", "sum"))
axes[0].plot(daily["dt"], daily["gmv"], marker="o", color="#2563eb")
axes[0].fill_between(daily["dt"], daily["gmv"], color="#2563eb", alpha=0.12)
axes[0].set_title("每日 GMV（元）")
axes[0].tick_params(axis="x", rotation=45)

by_status = metrics.groupby("status", as_index=False)["gmv"].sum().sort_values("gmv", ascending=False)
axes[1].bar(by_status["status"], by_status["gmv"], color="#0ea5e9")
axes[1].set_title("GMV 按状态（元）")

for ax in axes:
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.grid(axis="y", linestyle="--", alpha=0.35)

fig.tight_layout()
fig.savefig(out / "charts.png", bbox_inches="tight")
plt.close(fig)

b64 = base64.b64encode((out / "charts.png").read_bytes()).decode()
```

## 交互式看板（present_url 交付）

Plotly 必须内联 JS（沙箱无外网 CDN）：

```python
import plotly.express as px

fig = px.line(
    metrics.groupby("dt", as_index=False)["gmv"].sum(),
    x="dt",
    y="gmv",
    markers=True,
    title="每日 GMV（元）",
)
fig.update_layout(template="plotly_white", hovermode="x unified", font_family="Noto Sans CJK SC")
fig.write_html("/workspace/report/dashboard.html", include_plotlyjs=True, full_html=True)
```

多图看板用 `plotly.subplots.make_subplots` 组合后一次 `write_html`；单文件通常 3-5MB，低于网关 32MB 上限。

交付：

```bash
# 1) create_upload_url(file_name="dashboard-orders.html") 得到 upload_url
curl -sf --upload-file /workspace/report/dashboard.html "<upload_url>"
# 2) 用响应中的 download_url 调 present_url
```

## 图与数一致

1. 先算指标表（DataFrame → CSV），再基于同一份指标表画图，禁止图上另算一套。
2. 图表标注的 total 必须与指标表 `sum` 相等，交付前用代码断言：
   ```python
   assert abs(metrics["gmv"].sum() - daily["gmv"].sum()) < 0.01
   ```
3. 百分比之和四舍五入后允许 ±0.1 误差，超过要修公式。
