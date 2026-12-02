---
name: pr-closeout
description: "收口本仓库全部未合并 PR 与 open issues：逐个 PR 做 code review（评审按 pr-review 技能执行），缺陷在 worktree 修复推送、CI 全绿后按 strict 门禁轮转合并，随后 triage 并逐个处理 open issues（复核真实性→修复→Closes #N 提 PR）。当用户说「把 PR 合了」「处理 issue」「收口 PR/issue」「批量 CR」或要求批量消化 PR 与 issue 时使用；只评审单个 PR、不修不合，走 pr-review。"
---

# PR 收口流水线：CR → 修复 → 合并 → 处理 issue

四段式推进，每段产物对用户可见（合并了什么、修了什么、issue 状态表）。全程在 worktree 工作，不污染主工作区 master。

## 0. 盘点

```bash
gh pr list --state open --json number,title,headRefName,updatedAt,isDraft
gh issue list --state open --json number,title,labels,updatedAt
gh pr checks <N>          # CI 现状
gh pr view <N> --json mergeStateStatus,reviewDecision,additions,changedFiles,commits
```

多个 PR 时按「最小改动、先易后难」排序合并——strict 分支保护下每次合并 master 都使其余 PR 变 BEHIND，只能逐轮「update-branch → 等 CI → 合并」。

## 1. CR：每个未合并 PR

按 `pr-review` 技能逐个评审（读 diff → 实证 → 分级），本节不重复评审手法。CI 红的先按 `pr-review/references/ci-attribution.md` 归因：归为 flake 的在本流程里直接 `gh run rerun --failed` 重跑一次，归为 PR 引入的按下节修复。

### 修复
- worktree 修复：`git worktree add .tmp/<名称> -b <PR分支名> origin/<PR分支名>`（本地建同名分支跟踪远端）。
- commit 消息 conventional + 尾行 `Chat-Session: $CLAUDE_CODE_SESSION_ID`；push 直接推 PR head 分支（token 与作者同账号）。
- **修复必须实证**：手段见 `pr-review/references/verification-playbook.md`，一次性容器跑完即删。
- 注意红线：已合并的 V 迁移文件禁止修改（checksum 拒启）；未合并 PR 内的 V 文件可以直接改。

## 2. 合并：strict 门禁轮转

细节与坑见 [references/strict-merge-dance.md](references/strict-merge-dance.md)。要点：

- 等 `mergeStateStatus == CLEAN` 才合；`skipping` 状态 job = 目录过滤设计内视为通过；`UNSTABLE` 且仅剩非必需 job pending 是暂态，等它收尾。
- 必需检查九项：三个单测 + 四个 agent-framework E2E（核心/多副本/沙箱/协议多副本 P 组）+ `E2E 平台（kind + 控制台全功能）` + Chart 校验。LF 组（沙箱生命周期）观察期内非必需。
- **每次 merge 前复核**：`git fetch origin master && git merge-base --is-ancestor origin/master <head> || gh pr update-branch <N>`——并行会话会中途往 master 落 PR，别信几分钟前的 CLEAN。
- 合并用 `gh pr merge <N> --merge`（仓库口径是 merge commit）；合并后 `git worktree remove` 与删分支（worktree 里先 `cd` 出去再删，见「worktree remove 后 shell cwd 悬空」坑）。

## 3. 处理 open issues

1. **Triage**：按 P0-P3（标题前缀）× 模块（backend/agent-framework/frontend/skills-syncd）分组排序；同模块相邻优先级的可合并一个分支修。
2. **复核真实性**：review 产物类 issue（标题带代码符号级证据的）先复现再修——复现不出的标记 `question` 评论说明，不盲目改代码。
3. **修复**：单个 issue 独立分支独立 PR（复杂多模块 issue 除外），正文带 `Closes #N` 自动关链；有端到端开发流水线需求时优先复用 `.zcode/workflows/issue-dev-pipeline.dwf.ts`（认领→评审→开发→部署验证→PR 全自动）。
4. **PR 引入的新缺陷**（CR 发现的）优先修在对应 PR 内，不开新 issue。

## 4. 收尾报告

对用户输出一张状态表：PR（CR 结论 / 修了什么 / 合并状态）、issue（triage 结果 / 已修列表含 PR 链接 / 待办含理由）。CI 未收尾的明确说清「合并条件与预计等待」。
