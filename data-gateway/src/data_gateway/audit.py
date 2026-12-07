from __future__ import annotations

import json
import logging
from datetime import UTC, datetime
from typing import Any

from .request_context import current_user_id

logger = logging.getLogger("data_gateway.audit")


def audit(tool: str, *, datasource: str = "", status: str = "ok", **fields: Any) -> None:
    payload = {
        "ts": datetime.now(UTC).isoformat(),
        "tool": tool,
        "datasource": datasource,
        "user": current_user_id.get(),
        "status": status,
        **fields,
    }
    logger.info(json.dumps(payload, ensure_ascii=False, default=str))
