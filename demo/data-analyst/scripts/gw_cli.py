#!/usr/bin/env python3
"""手工调用 data-gateway 工具（与模型走的同一条 MCP 链路）。

用法：
  python scripts/gw_cli.py                      # 列出工具
  python scripts/gw_cli.py list_datasources
  python scripts/gw_cli.py describe_schema '{"datasource":"sales","object":"sales.orders"}'
  python scripts/gw_cli.py run_sql '{"datasource":"sales","sql":"select count(*) from sales.orders"}'
  python scripts/gw_cli.py export_sql '{"datasource":"sales","sql":"select * from sales.orders","file_name":"orders.csv"}'

环境变量：GATEWAY_URL（默认 http://127.0.0.1:18090）、GATEWAY_AUTH_TOKEN（默认 devtoken）。
"""

from __future__ import annotations

import asyncio
import json
import os
import sys

from mcp import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client

BASE = os.environ.get("GATEWAY_URL", "http://127.0.0.1:18090")
TOKEN = os.environ.get("GATEWAY_AUTH_TOKEN", "devtoken")


async def main(tool: str, arguments: dict) -> int:
    headers = {"Authorization": f"Bearer {TOKEN}", "X-User-Id": os.environ.get("USER", "local")}
    async with create_mcp_http_client(headers=headers) as http:
        async with streamable_http_client(f"{BASE}/mcp", http_client=http) as (read, write):
            async with ClientSession(read, write) as session:
                await session.initialize()
                if tool in ("", "list-tools", "--list"):
                    for item in (await session.list_tools()).tools:
                        print(f'{item.name:20} {(item.description or "").splitlines()[0][:100]}')
                    return 0
                result = await session.call_tool(tool, arguments)
                text = result.content[0].text if result.content else ""
                try:
                    print(json.dumps(json.loads(text), ensure_ascii=False, indent=2))
                except json.JSONDecodeError:
                    print(text)
                return 1 if result.is_error else 0


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] in ("-h", "--help"):
        print(__doc__)
        raise SystemExit(0)
    name = sys.argv[1] if len(sys.argv) > 1 else "list-tools"
    try:
        payload = json.loads(sys.argv[2]) if len(sys.argv) > 2 else {}
    except json.JSONDecodeError as exc:
        raise SystemExit(f"参数必须是 JSON：{exc}") from exc
    raise SystemExit(asyncio.run(main(name, payload)))
