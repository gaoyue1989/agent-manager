# CI 红的归因

CI 红的 PR 先归因再评审：失败可能是 PR 引入的缺陷，也可能与改动无关。三类失败的判断顺序不同。

1. **master 底红**：`gh run list --branch master --workflow <wf> --limit 5`。master 近期同 job 也红，说明是环境性的，评论里写明，等修复。
2. **flake**：失败点与 PR 改动没有交集（外部服务超时之类）。评论里写明「失败与改动无交集，建议重跑」。
3. **PR 引入**：失败点落在 PR 改动路径上。这本身就是阻断项，按下述手法定位后写进 P1。

评审时不替作者重跑：`gh run rerun` 会触发 CI 并产生通知。在 pr-closeout 的收口流程里，归为 flake 的可以直接重跑。

## 归因手法（实战提炼）

- `gh run view <run> --json jobs --jq '.jobs[] | select(.conclusion=="failure") | {name, steps: [.steps[] | select(.conclusion=="failure") | .name]}'` 先定位失败 step。带 `|| true` 兜底的 step 不会 fail job——ERROR 输出出现在某个 step 不代表失败在该 step，以 `--json jobs` 的结论为准。
- 同一组失败签名（同 digest、同断言）跨 rerun attempt 复现，就是确定性失败。不要再建议重跑，换归因方向：master 同时段同 job 是绿的 → PR 特有 → 从 PR 改动面里找与失败 step 的交点。
- `--log-failed` 常被 cleanup 噪音淹没。改用 `gh run view <run> --log --job <id>` 加 grep 失败断言与异常关键词。
- 测试报错被 `slice(-800)` 截断、只留堆栈尾时，从失败模式反推：多个实例报同一个错（如 Flyway「run repair」）说明是首错污染同库后的连锁失败，先定位首错。
- 失败测试与 PR 改动的交点：PR 新增迁移 → 查存量升级路径测试（FW3）；PR 新增端口或组件 → 查多实例、多进程并行的场景（e2e 多实例、本地冒烟配方）。
- 读测试代码里的契约注释。本仓库在测试里钉死硬契约，比如 `api-core.spec.ts` 的 FW3「升级路径契约钉：新增迁移必须幂等且同步扩展期望列表」。PR 违反注释钉死的契约即阻断缺陷。
- 修法对照项目先例：幂等迁移抄 `V14__session_message_trace_id.sql`（列用 `information_schema.COLUMNS` 守卫，索引用 `STATISTICS` 守卫），不发明新写法。
