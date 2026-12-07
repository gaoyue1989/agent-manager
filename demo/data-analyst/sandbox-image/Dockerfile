# data-analyst 沙箱镜像：在 OpenSandbox code-interpreter 基础上补齐分析/报告依赖。
# 构建：docker build -t 172.20.0.1:5001/oaf-data-analyst-sandbox:v1 sandbox-image
#
# 说明：
# - 保留基础镜像默认 ENTRYPOINT（code-interpreter 的 kernel/execd 入口），不覆盖；
# - 依赖装在 /opt/data-analyst venv 并通过 PATH 前置，沙箱内 `python3`/`pip` 直接使用；
# - 中文字体用于 matplotlib / WeasyPrint 出图与 PDF，缺失会显示方框。
ARG BASE=opensandbox/code-interpreter:v1.1.0
FROM ${BASE}

USER root
ENV DEBIAN_FRONTEND=noninteractive \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    MPLCONFIGDIR=/tmp/matplotlib

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      fonts-noto-cjk \
      libpango-1.0-0 \
      libpangoft2-1.0-0 \
      libcairo2 \
      libgdk-pixbuf-2.0-0 \
      shared-mime-info \
      python3-venv \
 && rm -rf /var/lib/apt/lists/*

RUN python3 -m venv /opt/data-analyst \
 && /opt/data-analyst/bin/pip install --no-cache-dir \
      pandas==2.2.3 \
      pyarrow==17.0.0 \
      duckdb==1.1.3 \
      matplotlib==3.9.2 \
      plotly==5.24.1 \
      jinja2==3.1.4 \
      weasyprint==62.3 \
      openpyxl==3.1.5 \
      tabulate==0.9.0

ENV PATH=/opt/data-analyst/bin:${PATH}
WORKDIR /workspace
