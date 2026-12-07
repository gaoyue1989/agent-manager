# data-analyst 沙箱镜像：在 OpenSandbox code-interpreter 基础上补齐分析/报告依赖。
# 构建：docker build -t 172.20.0.1:5001/oaf-data-analyst-sandbox:v1 sandbox-image
#
# 说明：
# - 保留基础镜像默认 ENTRYPOINT（code-interpreter 的 kernel/execd 入口），不覆盖；
# - 依赖装在 /opt/data-analyst venv 并通过 PATH 前置，沙箱内 `python3`/`pip` 直接使用；
# - 中文字体（文泉驿，体积远小于 Noto CJK）用于 matplotlib / WeasyPrint，缺失会显示方框。
ARG BASE=opensandbox/code-interpreter:v1.1.0
# 内网/离线构建传 --build-arg PIP_INDEX_URL=<镜像源>，APT_MIRROR=<ubuntu-ports 镜像>
ARG PIP_INDEX_URL=https://pypi.org/simple
ARG APT_MIRROR=
FROM ${BASE}

# 重新声明：FROM 之前的 ARG 默认值不会透传进构建阶段
ARG PIP_INDEX_URL=https://pypi.org/simple
ARG APT_MIRROR=

USER root
ENV DEBIAN_FRONTEND=noninteractive \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    MPLCONFIGDIR=/tmp/matplotlib

RUN if [ -n "${APT_MIRROR}" ]; then \
      sed -i "s|http://ports.ubuntu.com/ubuntu-ports|${APT_MIRROR}|g; \
              s|http://archive.ubuntu.com/ubuntu|${APT_MIRROR}|g; \
              s|http://security.ubuntu.com/ubuntu|${APT_MIRROR}|g" \
        /etc/apt/sources.list /etc/apt/sources.list.d/* 2>/dev/null || true; \
    fi \
 && apt-get -o Acquire::Retries=5 -o Acquire::http::Timeout=30 update \
 && apt-get -o Acquire::Retries=5 -o Acquire::http::Timeout=30 install -y --no-install-recommends \
      fonts-wqy-zenhei \
      fonts-wqy-microhei \
      libpango-1.0-0 \
      libpangoft2-1.0-0 \
      libcairo2 \
      libgdk-pixbuf-2.0-0 \
      shared-mime-info \
      python3-venv \
 && rm -rf /var/lib/apt/lists/*

RUN python3 -m venv /opt/data-analyst \
 && /opt/data-analyst/bin/pip install --no-cache-dir --index-url "${PIP_INDEX_URL}" \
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
