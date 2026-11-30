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
