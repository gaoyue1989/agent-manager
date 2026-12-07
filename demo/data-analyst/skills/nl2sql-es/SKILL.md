---
name: nl2sql-es
displayName: Elasticsearch SQL 方言
description: 用 Elasticsearch SQL 查询日志/文档索引：索引模式、字段类型与引号规则、时间过滤、聚合写法、能用与不能用的 SQL 能力，以及翻译成 DSL 自查。目标是 ES 数据源时加载本技能。
license: "MIT"
metadata:
  author: "agentmanager"
  version: "1.0.0"
---

# Elasticsearch SQL 规范

## 网关约束与能力边界

- ES 走 `_sql` API，**只支持 SELECT 类查询**，不支持 join、子查询嵌套过深、DDL/DML。
- 索引必须在 `allowed_indexes` 的 fnmatch 白名单内（如 `app-logs-*`）。
- 网关会给没有 `LIMIT` 的查询追加 `LIMIT n`；ES SQL 单页上限 1000 行，导出会自动翻页。
- 方言解析是尽力而为（SQLGlot 无 ES 方言）：**写法越标准越安全**，避免 MySQL/Hive 专有语法。

## 索引与字段

```sql
-- 看索引结构：用网关 describe_schema(datasource="logs", object="app-logs-*")
-- 字段名含点号时必须用双引号包住
SELECT "user.id" AS user_id, "http.status" AS status
FROM "app-logs-*"
LIMIT 10;
```

- 索引名/字段名大小写敏感，使用真实 mapping 中的名字。
- ES 的 `text` 字段不能直接聚合/排序；聚合要用 `.keyword` 子字段（如 `"service.keyword"`）。
- 先 `sample_rows` 看 `_source` 实际字段，再写 SQL。

## 时间过滤

```sql
-- @timestamp 为 date 类型
SELECT COUNT(*) AS n
FROM "app-logs-*"
WHERE "@timestamp" >= '2026-11-01T00:00:00Z'
  AND "@timestamp" <  '2026-12-01T00:00:00Z';
```

- 时间字符串用 ISO8601，带时区（`Z` 或 `+08:00`）。
- 字符串时间字段（未映射为 date）只能按字典序比较，先确认 mapping 类型。

## 聚合

```sql
-- 按服务统计错误数
SELECT "service.keyword" AS service, COUNT(*) AS errors
FROM "app-logs-*"
WHERE "@timestamp" >= '2026-11-01T00:00:00Z'
  AND "@timestamp" <  '2026-12-01T00:00:00Z'
  AND "http.status" >= 500
GROUP BY "service.keyword"
ORDER BY errors DESC
LIMIT 50;
```

```sql
-- 按小时趋势
SELECT DATE_TRUNC('hour', "@timestamp") AS ts, COUNT(*) AS n
FROM "app-logs-*"
WHERE "@timestamp" >= '2026-11-01T00:00:00Z'
GROUP BY DATE_TRUNC('hour', "@timestamp")
ORDER BY ts
LIMIT 1000;
```

- 支持 `COUNT`、`SUM`、`AVG`、`MIN`、`MAX`、`COUNT(DISTINCT ...)`（基数大时慢）。
- `GROUP BY` 必须与 SELECT 中的表达式一致。
- 文本字段精确分组用 `.keyword`；`text` 字段分组会报 fielddata 错误。

## 常用函数

- 字符串：`SUBSTRING(x, 1, 10)`、`CONCAT(a, b)`、`LOWER(x)`、`TRIM(x)`。
- 条件：`CASE WHEN ... THEN ... ELSE ... END`。
- 日期：`DATE_TRUNC('day'|'hour', ts)`、`YEAR(ts)`、`MONTH(ts)`、`DAY_OF_MONTH(ts)`（以当前 ES 版本支持为准，报错就退回 `DATE_TRUNC`）。
- 类型转换：`CAST(x AS BIGINT / DOUBLE / VARCHAR)`。

## 不支持的写法（会报错，改用替代方案）

| 不支持 | 替代 |
|--------|------|
| JOIN | 分别查询后在 pandas 中关联 |
| 窗口函数 | 取回聚合结果后 pandas 计算 |
| `HAVING` 复杂条件 | 外层 `SELECT ... FROM (...) WHERE ...` 或 pandas 过滤 |
| `LIKE '%x%'` 前导通配 | 用 `LIKE 'x%'` 或 `MATCH`/全文检索语义（视版本） |
| 子查询在 WHERE 中 | 先查询出集合再拼 `IN (...)` |

## 导出与分析

- 日志类数据量大，优先在 SQL 里聚合到分钟/小时粒度，再 `export_sql`。
- 需要原始日志样本时限制时间窗 + `max_rows`，不要全量拉取。
- 导出后在沙箱用 pandas 做二次聚合；保留 `download_url` 对应的 SQL 便于复核。

## 自查

1. `explain_sql` 会调用 `_sql/translate` 返回 DSL：检查是否有 `match_all` 全量扫描、时间范围是否进入 `range`。
2. 结果为空先检查索引名、时间窗、`.keyword` 字段是否存在。
