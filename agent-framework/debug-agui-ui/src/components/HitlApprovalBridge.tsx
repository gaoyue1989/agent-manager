import { useInterrupt } from "@copilotkit/react-core/v2";

export function HitlApprovalBridge() {
  useInterrupt({
    render: ({ interrupt, interrupts, resolve, cancel }) => {
      const list = interrupts && interrupts.length > 0 ? interrupts : interrupt ? [interrupt] : [];
      if (list.length === 0) return <></>;
      return (
        <div className="interrupt-box" data-testid="agui-interrupt-card">
          <div>
            <strong>HITL 审批请求 ({list.length})</strong>
          </div>
          {list.map((item) => {
            const meta = (item.metadata ?? {}) as Record<string, unknown>;
            const toolName = String(meta.toolName ?? item.reason ?? "tool");
            const confirmKey = typeof meta.confirmKey === "string" ? meta.confirmKey : undefined;
            const isRemote = Boolean(confirmKey && confirmKey !== "local") || item.id.startsWith("task:");
            return (
              <div key={item.id} style={{ marginTop: 6 }}>
                <div>
                  <code>{toolName}</code>
                  {isRemote && <span className="badge" style={{ marginLeft: 6 }}>远程子 Agent</span>}
                  {" — "}
                  {item.message ?? item.id}
                </div>
                {meta.toolInput != null && (
                  <pre className="event-payload">
                    {JSON.stringify(meta.toolInput, null, 2)}
                  </pre>
                )}
                <div className="interrupt-actions">
                  <button
                    className="btn"
                    onClick={() =>
                      resolve(
                        confirmKey ? { approved: true, confirmKey } : { approved: true },
                        item.id
                      )
                    }
                  >
                    批准
                  </button>
                  {!isRemote && (
                    <button
                      className="btn btn-ghost"
                      onClick={() => resolve({ approved: true, acceptRule: true }, item.id)}
                    >
                      批准并记住规则
                    </button>
                  )}
                  <button
                    className="btn btn-danger"
                    onClick={() => cancel(item.id)}
                  >
                    拒绝
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      );
    },
  });
  return null;
}
