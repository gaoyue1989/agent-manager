# CopilotKit + AG-UI 极简接入示例

本示例展示如何用**不到 30 行 React 代码**接入 `agent-framework` 的 AG-UI 协议，零手写 SSE 解析、零独立 Node Runtime，开箱获得流式文本输出、推理过程折叠、Markdown 渲染与原生工具调用展示。

## 前置条件

在目标 `agent-framework` 服务开启 AG-UI 开关：

```bash
AGENT_AGUI_ENABLED=true
```

## 快速启动

```bash
cd demo/copilotkit-agui-minimal
npm install

# 方式 A：连接本地 agent-framework（默认 http://127.0.0.1:8100）
npm run dev

# 方式 B：连接集群内已发布服务（经 ingress /agent/{short} 前缀）
VITE_AGENT_PROXY_TARGET=http://<PLATFORM_HOST>:<PORT>/agent/<short-name> npm run dev
```

浏览器打开 `http://localhost:5173` 即可对话。

## 核心接入代码（`src/App.tsx`，共 29 行）

```tsx
import { useMemo, useState } from "react";
import { CopilotChat, CopilotKitProvider, HttpAgent } from "@copilotkit/react-core/v2";
import "@copilotkit/react-core/v2/styles.css";

const AGENT_URL = import.meta.env.VITE_AGUI_URL || "/agui/runs";

export default function App() {
  const [threadId] = useState(() => `minimal-${Date.now().toString(36)}`);
  const agent = useMemo(
    () =>
      new HttpAgent({
        url: AGENT_URL,
        threadId,
        headers: { "X-User-Id": "demo-user" },
      }),
    [threadId]
  );

  return (
    <div style={{ height: "100vh" }}>
      <CopilotKitProvider agents__unsafe_dev_only={{ default: agent }}>
        <CopilotChat
          agentId="default"
          threadId={threadId}
          labels={{ chatInputPlaceholder: "输入问题，体验极简 AG-UI 对话..." }}
        />
      </CopilotKitProvider>
    </div>
  );
}
```

## 已自动获得的能力

- **流式文本与 Markdown**：自动消费 `RUN_STARTED` → `TEXT_MESSAGE_START/CONTENT/END` → `RUN_FINISHED`。
- **推理过程折叠**：自动消费 `REASONING_MESSAGE_START/CONTENT/END`，渲染可展开的思考区块。
- **工具调用展示**：自动消费 `TOOL_CALL_START/ARGS/END` 与 `TOOL_CALL_RESULT`。
- **生产提示**：开发联调使用 `agents__unsafe_dev_only`，生产直连场景按 CopilotKit v2 规范切换为 `selfManagedAgents`（接口完全一致）。

如需工具总结卡片、HITL 审批、附件/模型/技能透传、断联续传、MCP Apps 卡片、本地子 Agent 与远程 Agent 隔离展示，请查看同级目录 [`../copilotkit-agui-full/`](../copilotkit-agui-full/)。
