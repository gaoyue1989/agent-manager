---
name: pr-review
description: "对单个 PR 做 code review，并把结论发到 PR 上（行级 review + 分级总结），含作者修复后的多轮复核。当用户说「CR 一下 PR #N」「review 这个 PR」「看看这个 PR 有没有问题」「已经改了，重新 review」，或贴出 PR 链接要求评审时使用——CI 全绿也要用，绿灯不代表改动路径被验证过。只评审、只评论，不修复、不合并（批量收口、修复、合并走 pr-closeout）。"
---

# 单 PR Code Review：读 diff → 实证 → 分级 → 发布 → 复核

底线：评论里的每条断言，发出去之前先实证；实测不了的写明是推断。评审者说错一次，后面说对的也会被当成耳旁风。

边界：只读、只评论。不修代码、不合并、不碰作者的分支；用户要修复时另起任务。

## 1. 定位

```bash
gh pr view <N> --json title,body,state,headRefOid,baseRefName,mergeStateStatus,files,commits
gh api repos/gaoyue1989/agent-manager/pulls/<N>/comments --jq '.[] | {path, line, at: .created_at, body: .body[0:300]}'
gh api repos/gaoyue1989/agent-manager/issues/<N>/comments --jq '.[] | {at: .created_at, body: .body[0:600]}'
gh pr checks <N>
git fetch origin -- refs/heads/<分支> refs/heads/master
git log --oneline origin/master..origin/<分支>
git rev-list --count origin/<分支>..origin/master
```

- 记下 head。之后所有行号都以它为准，发评论前再比一次：评审期间作者会继续 push。
- 读代码用 `git show origin/<分支>:<path>` 和 `git diff origin/master...origin/<分支>`。要挂行级评论的文件用 `git show … | cat -n` 读，行号直接可用。
- 作者的处理说明在 issue comments 里，复核轮取最后一条：`gh api repos/gaoyue1989/agent-manager/issues/<N>/comments --jq '.[-1].body'`。按 id 取单条的端点是 `issues/comments/<id>`，不是 `issues/<N>/comments/<id>`。
- `.tmp/` 下如果已有这个 PR 的开发 worktree，只读不改。先 `git -C .tmp/<名称> status --short`，有未提交改动就以 `origin/<分支>` 为准。
- CI 红先归因再评审，手法见 [references/ci-attribution.md](references/ci-attribution.md)。
- 查 CI 是否覆盖了改动路径。新功能带开关或新配置键时：

  ```bash
  grep -rn <开关或键名> .github/ e2e/ agent-framework/e2e/ scripts/
  ```

  零命中说明门禁全在旧行为下跑，这点要写进评论。作者的「本地真机验证通过」是一次性验证，不是回归门禁。

## 2. 读 diff

按这个顺序读，每一步带着问题：

1. PR 描述与新增的设计文档：作者想解决什么、声称验证了什么。把声称列成清单，后面逐条核对，不采信。
2. 迁移、配置类、装配入口（`@Bean` / `@ConditionalOn*` / `@DependsOn`）：版本号是否衔接、迁移是否幂等、条件装配是否真的隔离了默认模式。
3. 核心服务全文：事务与锁的边界、异常语义、线程与执行器、幂等、原子性。
4. 调用方 diff：有没有把模式判断（`isXxxMode()` 这类）散落到很多处。
5. 测试：被测的是真实实现，还是被全量覆写的替身；fake 是否与被测语句的文本耦合；清单类契约有没有同步。
6. 部署物（Helm、manifest、`backend/internal/k8s`）：校验逻辑与渲染逻辑是不是两处各写了一份。
7. 文档：复述了代码里的默认值、前缀、数量的地方，逐个回代码对。

对照清单：根 `AGENTS.md`「架构强约束」两条（控制面 / 业务面分层、每 Pod 无状态）、`backend/AGENTS.md`、`agent-framework/AGENTS.md`；迁移幂等纪律；单一真相源——同一算法、默认值、前缀出现两处就是问题；禁止注释；TDD；文档不复述代码。

## 3. 实证

每有一个疑点，先问「我能在本机证明它吗」。按断言类型在 [references/verification-playbook.md](references/verification-playbook.md) 里选手段，起容器前先看里面的资源护栏。

三类结论分开处理：

- 已实测：写进评论，附复现方式与关键输出。
- 推断：写进评论，写明依据和没实测的原因。
- 已排除：不写进评论。

疑似安全问题时先查既有同类怎么处理。存量同类键的处理方式一样，就不成立，别写成缺陷。

每坐实或排除一条，用一句话同步给用户。一轮 CR 要跑几十分钟，用户需要知道进展。

复现问题之后，用同一个实验跑一遍你打算建议的修法。对照实验能让作者直接照着改。

## 4. 写评论

分级：

| 级别 | 含义 |
| --- | --- |
| P1 | 生产布局、多副本、并发下确定会出错的缺陷，或违反 `AGENTS.md` 架构强约束 → 合并前修 |
| P2 | 真实缺陷但触发条件窄；测试与契约缺口；文档与代码不一致 → 本 PR 内修 |
| P3 | 冗余、死代码、测试卫生、可读性 → 合并成短条目 |
| 设计建议 | 不要求本 PR 做 |

首轮模板：

````markdown
## CR 结论

<能不能合、为什么。两三句。先说做到位的部分，再说为什么还不能合。>

### P1 — 建议合并前修复

#### P1-1 <一句话标题>（已实测）

`path:line`

<机制。证据：实测方式 + 关键输出。影响：什么场景下谁受影响。修法。>

### P2 — 建议本 PR 内修

#### P2-1 <标题>

…

### P3 — 可选 / 顺手

**P3-1 <标题>** `path:line`。一两句。

### 设计层面，不要求本 PR 做

…
````

行级评论一两句话，开头带对应编号（`**P1-1（已实测）**：…`），让读者能对回总结。同一个问题挂多条时，每条只说该行相关的那一点。

## 5. 发布

把总结和行级评论写进一个 spec 文件，用脚本发布：

```bash
node .agents/skills/pr-review/scripts/post-review.mjs <N> /tmp/<前缀>/review.md --dry-run
node .agents/skills/pr-review/scripts/post-review.mjs <N> /tmp/<前缀>/review.md
```

spec 是普通 Markdown，用注释行分段，不需要转义：

````markdown
<!-- review:body -->
## CR 结论

…

<!-- review:comment path="agent-framework/src/main/java/…/Foo.java" line="313" -->
**P1-1（已实测）**：…

<!-- review:comment path="charts/x/templates/deployment.yaml" line="2" -->
**P2-1**：…
````

脚本做的事与背后的约束：

- 取 PR 当前 head 并 fetch，按 `git diff -U3` 的 hunk 校验每条行级评论。GitHub 只接受落在 diff hunk 内的行（新增行或上下文行），挂到 PR 没改的存量行会整单 `422 Line could not be resolved`，review 不会创建。存量代码的问题写进 body，用 `path:line` 文本引用。
- head 变了行号会漂移。校验和发送用的是同一个 head，所以 spec 写完后不要再手工改行号，让脚本拦。
- 默认 `event=COMMENT`。gh 账号与 PR 作者相同时不能 `REQUEST_CHANGES`。
- JSON 经 stdin 交给 `gh api`，发布后回读 review 的评论数并打印链接。
- review 发出去就撤不回。已提交的 review 不能删除（API 只能删 pending 的），正文可以改；行级评论可以删，走 GraphQL 的 `deletePullRequestReviewComment`，REST 的 `DELETE pulls/<N>/comments/<id>` 实测返回 404。所以把 spec 当最终稿写，发布前先 `--dry-run`。

是否直接发：用户说「在 PR 评论」「重新 review」时直接发。用户只说「帮我看看」时，先把结论给用户，问一句再发。PR 评论是发出去就有人看、也撤不回的对外动作。

## 6. 复核轮

「已经解决，重新 review」时：

1. 比对 head。`--first-parent` 只列 PR 分支自己的提交，把合并 master 带进来的排除掉，否则列表里混着一堆无关的 master 提交：

   ```bash
   git log --oneline --first-parent <上轮head>..origin/<分支>
   git diff --stat <上轮head>..<修复提交>
   ```

   增量 diff 取上轮 head 到修复提交之间，不要取到分支顶端——顶端若是合并 master 的提交，diff 里会混入 master 的变化。读作者的处理说明，把声称的修复列成清单。
2. 只读增量 diff，但把每处修复放回完整文件里看：行号和上下文都变了。
3. 逐条核对，并重新实测声称的行为。读代码只能说明「改了」，不能说明「改对了」。已经进了 CI 的测试以 CI 结果为准，本地只实测测试覆盖不到的行为：挂载布局、锁语义、并发时序这类。
4. 每处修复追问一句：它动了哪些不变量——原子性、属性保留（mtime、权限）、时序、挂载布局、运行用户、锁语义。这些不变量在生产布局下还成立吗？从 Spring 托管组件换成自管组件的，对比默认行为的差异。上一次评审里唯一的 P1 回归就出在这里：为了隔离读方把临时目录挪到另一个卷，原子 rename 没了。
5. 新增的测试：方法名声称的行为有没有被断言；有没有往宿主机固定路径写东西。文档里新写的默认值、前缀逐个回代码对。被删除或改名的符号 `git grep` 一遍看残留。
6. master 是否前进：`mergeStateStatus` 为 `BEHIND` 是 strict 门禁的正常状态。`git merge-tree --write-tree origin/master origin/<分支>` 做一次不落盘的试合并。提醒作者 `update-branch` 后等 CI，不替作者合。

复核轮模板：

````markdown
## 第 <N> 轮复核（基于 `<sha>`）

<一句话结论。>

### 上轮问题逐项状态

| 编号 | 问题 | 状态 | 说明 |
| --- | --- | --- | --- |
| P1-1 | … | 已解决 | … |
| P1-2 | … | 已解决，带一个新问题 | 见 N-2 |

### N-1（P1，阻断）<标题>（已实测）

…

### 合并流程

<BEHIND / 冲突情况。>
````

状态取值：已解决 / 已解决，带一个新问题 / 部分 / 修法引入回归 / 未做。新问题用 `N-x` 编号，与上轮的编号区分。

## 7. 收尾

- 实验产物全清：`docker ps -a | grep <前缀>`、`rm -rf /tmp/<前缀>`，`git status` 确认主工作区没动。
- 给用户的汇报：结论先行，P1 列表，其余分级列出，然后是说明（只评论未改代码、事件类型、清理情况）。范围外的发现——比如存量代码里的同类问题——单独一段，标明是否实测，交用户裁决。
