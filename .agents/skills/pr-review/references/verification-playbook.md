# 实证手册

按断言类型查对应小节。实证的产物要能写进评论让别人复现：环境与版本、步骤、关键输出。

复现问题之后，用同一个实验跑一遍你打算建议的修法。对照实验比单点实验有说服力，作者可以直接照着改。

## 0. 资源护栏

- 起容器前 `free -m` 看 available，低于 3Gi 不起重负载；重负载串行。
- 一次性容器用独特前缀命名，`--rm` 或用完 `docker rm -f`。
- 不借用 `e2e-mysql` / `e2e-redis`（e2e 套件的库），不 exec 进业务 Pod 做实验。
- 实验产物放 `/tmp/<前缀>/`，脚本和数据放一起，结束时整个删掉。

## 1. MySQL 锁与事务

适用：评审带 `FOR UPDATE`、`INSERT IGNORE`、`ON DUPLICATE KEY UPDATE`、CAS 的 Store，或多副本同时写同一行的新表。mock `DataSource` 的单测没有锁语义，这类问题只有真库能暴露。

一次性实例（2026-12-02 实测，MySQL 8.0.46）：

```bash
docker run -d --name cr-<N>-mysql -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=t mysql:8.0
until docker exec cr-<N>-mysql mysql -uroot -proot -e 'SELECT 1' >/dev/null 2>&1; do sleep 2; done
```

就绪以真实查询为准。`mysqladmin ping` 在初始化阶段的临时实例上就会成功，紧接着建表会报 `1045`。

双会话交错执行：两个 `docker exec -i … mysql` 进程的 stdin 各接一个 fifo，按被测代码的语句顺序交错写入。输出先落文件再 `cat`——后台进程直接写 stdout 时结果会丢。

```bash
run() { docker exec -i "$C" mysql -uroot -proot -n t < "$D/$1.in" > "$D/$1.out" 2>&1; }
run a </dev/null &
run b </dev/null &
exec 3> "$D/a.in" 4> "$D/b.in"
echo "SET SESSION innodb_lock_wait_timeout=8; BEGIN; <upsert 语句>; SELECT '[A] upsert done';" >&3
sleep 1
echo "SET SESSION innodb_lock_wait_timeout=8; BEGIN; <upsert 语句>; SELECT '[B] upsert done';" >&4
sleep 1
echo "<加锁语句>; SELECT '[A] got lock';" >&3
sleep 1
echo "<加锁语句>; SELECT '[B] got lock';" >&4
sleep 4
echo "COMMIT;" >&3
echo "COMMIT;" >&4
exec 3>&- 4>&-
wait
cat "$D/a.out" "$D/b.out"
```

取证：`SHOW ENGINE INNODB STATUS\G` 的 `LATEST DETECTED DEADLOCK` 段，每个事务的 `lock mode S|X … locks rec but not gap` 与 `waiting`。

已知事实：

- `INSERT IGNORE` 命中重复主键时给会话留下 S 锁。两个会话都拿到 S 之后再各自 `FOR UPDATE` 或 `UPDATE` 申请 X，互相等待，一方 `ERROR 1213`。
- `INSERT … ON DUPLICATE KEY UPDATE col = col` 拿的是 X 锁，同一时序下后到者阻塞等待而不是死锁。本仓库的 upsert 惯例见 `SessionUserStore`、`ConfirmContextStore`。
- 看到「`INSERT IGNORE` 或普通 `INSERT` 之后紧跟 `FOR UPDATE` / `UPDATE`」时优先排查这个。

迁移文件的 SQL 幂等用三场景验证：fresh 应用、已应用库重放 no-op、部分形态补齐。

## 2. Helm chart

适用：PR 改了 `charts/**`，或声称「默认渲染不变」「校验会拦住」。CI 用的渲染命令在 `.github/workflows/charts-ci.yml`。

```bash
C=charts/oaf-agent
helm template x $C -f $C/ci-values.yaml --set <键>=<值> [--show-only templates/deployment.yaml]
```

- 多输入实测：声称支持的大小写、空格、缺键各跑一遍，对比退出码和渲染产物里关键片段的出现次数（`grep -c`）。
- 「默认渲染不变」：把 master 上的 chart 导出到临时目录，同一份 values 两边各渲染一次，`diff` 应为空。

  ```bash
  git archive origin/master charts/oaf-agent | tar -x -C /tmp/<前缀>/
  ```

- 校验逻辑与渲染逻辑分叉是常见缺陷：validate 里 `trim | lower`，模板里直接 `eq`。喂大写或带空格的值就能暴露。

## 3. 生产布局 vs 本地验证

适用：PR 涉及文件落盘、目录替换、挂载、权限、临时目录，而作者只在本地直跑 JAR 或单测里验证。`@TempDir` 和本地文件系统都是单一挂载点、可写、当前用户——K8s 下这三条都不成立。

K8s 布局差异，评审时逐条对照：

- 每个卷（emptyDir、PVC subPath）是独立挂载点。`rename(2)` 不能跨挂载点，返回 `EXDEV`，即使两个挂载点在同一个块设备上。`Files.move(…, ATOMIC_MOVE)` 抛 `AtomicMoveNotSupportedException: Invalid cross-device link`。
- `Files.getFileStore` 认不出 bind mount 边界（同一设备号），不能用来在运行期校验「同一文件系统」。
- JDK 21 实测：跨文件系统 `Files.move(dir, REPLACE_EXISTING)` 对非空目录抛 `DirectoryNotEmptyException`；`Files.copy` 不带 `COPY_ATTRIBUTES` 时落盘 mtime 是拷贝时刻，不是原值。
- 业务镜像以非 root 用户运行；`/config` 是只读挂载；业务 Pod 的 `/tmp` 可能不可写。

实测配方：用业务镜像加两个 bind mount，逐字复刻被测方法的回退链，每一步打印走了哪个分支，以及落盘的 mtime 与权限。

```bash
docker run --rm --entrypoint id <业务镜像>          # 查运行 uid，宿主目录先 chown 成它，否则 AccessDeniedException
docker run --rm -v $D/prog:/prog:ro -v $D/mnt/skills:/mnt/skills -v $D/mnt/workspace:/mnt/workspace \
  --entrypoint java <业务镜像> -cp /prog <实验类> /mnt/workspace/tmp/x /mnt/skills
```

实验类在宿主机 `javac`（class 版本与镜像里的 JRE 一致）。再跑一次两个路径在同一挂载点的布局作对照。

## 4. 并发与调度语义

- 本仓库 `spring.task.scheduling.pool.size` 是 2，`application.yml` 该项旁的注释约定：调度线程上的阻塞任务不得拖慢同调度器的 Bridge 轮询。评审给 `@Scheduled` 方法加慢 IO（全量下载、逐对象网络调用）的 PR 时对照这条。
- 从 Spring 托管组件换成自管组件时对比默认行为。实测（JDK 21）：原生 `ScheduledExecutorService.scheduleWithFixedDelay` 的任务抛出未捕获 `Throwable` 后被静默取消，100ms 周期的任务在第 2 次抛 `NoClassDefFoundError`，750ms 内只执行 2 次，没有任何输出；Spring `@Scheduled` 记录后继续。只 `catch (Exception)` 的任务在自管 executor 上有静默停摆的风险。
- 单文件 Java 实验最快：`java X.java`，JDK 21 直接跑源码。

## 5. 依赖与 SDK 的默认行为

- 默认值不靠记忆，读字节码：`javap -p -c -cp <jar> <类>`。例：MinIO 8.5.17 的 `S3Base.<clinit>` 里 `TimeUnit.MINUTES.toMillis(5)` 赋给 `DEFAULT_CONNECTION_TIMEOUT`，即默认超时 5 分钟。
- jar 在 `~/.m2/repository`。有 `-sources.jar` 就 `unzip -p` 读源码；没有就看字符串常量和分支。
- 字节码里确认不了的 SDK 行为，评论里写「未确认，建议补集成测试」，不下结论。

## 6. CI 覆盖面

- `grep -rn <开关或键名> .github/ e2e/ agent-framework/e2e/ scripts/`，零命中就是门禁都在旧行为下跑。
- `gh pr checks` 里的 `skipping` 是目录过滤的设计内行为，视为通过。必需检查见根 `AGENTS.md`「CI 与提交流程」。

## 7. 项目惯例与契约

- 写法有没有先例：`grep -rn "<关键字>" --include=*.java src/main`。upsert 写法、锚行锁的注释约定、`@Scheduled` 的取值方式、保留键定义都有既有口径。
- 测试里钉死的清单，新增东西时要同步：
  - 新增表：`DbTableNamesTest` 的防硬编码表名清单与前缀替换断言。
  - 新增迁移：`agent-framework/e2e/tests/api-core.spec.ts` 里 FW3 的版本期望列表，以及 `agent-framework/e2e/scripts/reset-data.mjs` 的表清单。
- 配置项旁的约束注释是评审新增用法的依据，直接引用行号。
- `backend/AGENTS.md`、`agent-framework/AGENTS.md` 里与改动相关的条目逐条核对。

## 8. 文档与代码一致性

- 文档复述了默认值、前缀、数量、类名的，逐个回代码对：`git grep -n '<文档里的值>' origin/<分支> -- <代码目录>`。
- 被删除或改名的符号 `git grep -n <符号名> origin/<分支>` 看残留。PR 描述不在仓库里，提醒作者更新即可。

## 9. 其它实证

- Helm 之外的服务端配置：nginx 配置改动必须 `docker run --rm -v <conf>:/etc/nginx/nginx.conf:ro nginx:latest nginx -t`。`;` 是 nginx 的语句终止符，location 正则里含分号必须整体双引号包裹，未加引号实证报 `directive "location" has no opening "{"`。
- 脚本类改动 `bash -n`。
- 时序竞态类，本地起环境复现后再下结论。

## 10. 合并风险

```bash
git merge-tree --write-tree origin/master origin/<分支>      # 不落盘的试合并，exit 0 即无冲突
comm -12 <(git diff --name-only $(git merge-base origin/master origin/<分支>)..origin/<分支> | sort) \
         <(git diff --name-only $(git merge-base origin/master origin/<分支>)..origin/master | sort)
```

第二条列出 PR 与 master 都改过的文件，重点看这些文件能否自动合并。
