export interface SubagentTraceItem {
  id: string;
  ts: string;
  name: string;
  payload: unknown;
}

export interface RemoteAgentTraceItem {
  id: string;
  ts: string;
  source: string;
  eventType: string;
  payload: unknown;
}

interface Props {
  subagentTraces: SubagentTraceItem[];
  remoteTraces: RemoteAgentTraceItem[];
}

export function SubagentAndRemotePanel({ subagentTraces, remoteTraces }: Props) {
  const groupedRemote = remoteTraces.reduce<Record<string, RemoteAgentTraceItem[]>>((acc, item) => {
    if (!acc[item.source]) acc[item.source] = [];
    acc[item.source].push(item);
    return acc;
  }, {});

  const remoteSources = Object.keys(groupedRemote);

  return (
    <div className="multi-agent-panel" data-testid="multi-agent-panel">
      <div className="section-title">本地子 Agent 轨迹 ({subagentTraces.length})</div>
      {subagentTraces.length === 0 ? (
        <div className="muted-empty">暂无本地子 Agent 事件（CUSTOM:subagent.* / subagent_exposed）。</div>
      ) : (
        subagentTraces.map((item) => (
          <div key={item.id} className="event-row">
            <div className="event-head">
              <span className="event-type">{item.name}</span>
              <span>{item.ts}</span>
            </div>
            <div className="event-payload">{JSON.stringify(item.payload)}</div>
          </div>
        ))
      )}

      <div className="section-title" style={{ marginTop: 14 }}>
        远程 Agent 调用隔离视图 ({remoteSources.length} 个远程源)
      </div>
      {remoteSources.length === 0 ? (
        <div className="muted-empty">暂无远程 Agent 转发事件（CUSTOM:remote_agent_event）。</div>
      ) : (
        remoteSources.map((source) => (
          <details key={source} open className="remote-group">
            <summary className="remote-group-head">
              <span>{source}</span>
              <span className="badge">{groupedRemote[source].length} 条事件</span>
            </summary>
            {groupedRemote[source].map((ev) => (
              <div key={ev.id} className="event-row">
                <div className="event-head">
                  <span className="event-type">{ev.eventType}</span>
                  <span>{ev.ts}</span>
                </div>
                <div className="event-payload">{JSON.stringify(ev.payload)}</div>
              </div>
            ))}
          </details>
        ))
      )}
    </div>
  );
}
