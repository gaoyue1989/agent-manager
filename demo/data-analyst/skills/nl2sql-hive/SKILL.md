---
name: nl2sql-hive
displayName: Hive 数仓方言
description: 面向 HiveServer2 的只读取数写法：分区裁剪、日期与字符串处理、Lateral View 展开、窗口函数、Map/Reduce 侧优化与超时处理。目标是 Hive 数仓时加载本技能。
license: "MIT"
metadata:
  author: "agentmanager"
  version: "1.0.0"
---

# Hive 取数规范

## 网关约束

- 只允许 `SELECT` / `WITH` / `SHOW` / `DESCRIBE` / `EXPLAIN`；`MSCK REPAIR`、`INSERT OVERWRITE`、`ANALYZE` 等会被拒绝。
- 查询被包成 `SELECT * FROM (<你的SQL>) ... LIMIT n`，内层列名必须唯一，重名列要起别名。
- 表必须在配置的 `allowed_schemas` 内。
- 默认超时 `statement_timeout_seconds`（常为 120s）：超过会报超时，必须靠分区裁剪与预聚合控制扫描量。

## 分区是第一优先级

```sql
-- dt 为分区字段（字符串），必须显式过滤
SELECT COUNT(*) AS orders, SUM(amount) AS gmv
FROM dw.dwd_order_detail
WHERE dt BETWEEN '2026-11-01' AND '2026-11-30'
  AND status = 'paid';
```

- `DESCRIBE dw.table` 输出里 `# Partition Information` 之后的是分区字段。
- 分区格式要按真实值写：`dt='2026-11-01'`、`dt='20261101'`、`month='2026-11'` 都可能存在，先 `SHOW PARTITIONS` 或抽样确认。
- 不要对分区字段做函数包裹（`WHERE substr(dt,1,7)='2026-11'` 会全表扫描）。

## 日期处理

```sql
-- 字符串日期转日期
SELECT to_date(created_at) AS dt, COUNT(*) AS n
FROM dw.dwd_order_detail
WHERE dt BETWEEN '2026-11-01' AND '2026-11-30'
GROUP BY to_date(created_at);

-- 按月
SELECT substr(dt, 1, 7) AS ym, SUM(amount) AS gmv
FROM dw.dwd_order_detail
WHERE dt BETWEEN '2026-01-01' AND '2026-12-31'
GROUP BY substr(dt, 1, 7);
```

## 聚合与窗口函数

```sql
-- 每日 GMV 与环比
SELECT dt, gmv,
       lag(gmv) OVER (ORDER BY dt) AS prev_gmv,
       round(100 * (gmv - lag(gmv) OVER (ORDER BY dt)) / lag(gmv) OVER (ORDER BY dt), 2) AS dod_pct
FROM (
  SELECT dt, SUM(amount) AS gmv
  FROM dw.dwd_order_detail
  WHERE dt BETWEEN '2026-11-01' AND '2026-11-30'
  GROUP BY dt
) t;
```

```sql
-- 去重取最新一条
SELECT * FROM (
  SELECT t.*, row_number() OVER (PARTITION BY order_id ORDER BY update_time DESC) AS rn
  FROM dw.dwd_order_detail t
  WHERE dt BETWEEN '2026-11-01' AND '2026-11-30'
) x WHERE rn = 1;
```

## 复杂类型

```sql
-- 数组展开
SELECT order_id, item_id
FROM dw.dwd_order_detail
LATERAL VIEW explode(item_ids) t AS item_id
WHERE dt = '2026-11-01';

-- JSON 字符串取字段（Hive 3）
SELECT get_json_object(ext_json, '$.channel') AS channel, COUNT(*) AS n
FROM dw.dwd_order_detail
WHERE dt = '2026-11-01'
GROUP BY get_json_object(ext_json, '$.channel');

-- map 取值
SELECT ext_map['channel'] AS channel, COUNT(*) AS n
FROM dw.dwd_order_detail WHERE dt = '2026-11-01' GROUP BY ext_map['channel'];
```

## 性能与稳定性

1. **分区裁剪**：WHERE 里必须有分区字段且是常量比较；`BETWEEN` 优于 `IN` 长列表。
2. **先聚合再 join**：大表 join 前按业务键聚合，减少 shuffle 数据量。
3. **小表放右边**：Hive 会尝试 map join；必要时 `/*+ MAPJOIN(dim) */`。
4. **避免 COUNT(DISTINCT) 大基数**：先 `GROUP BY` 去重再 `COUNT`，或近似用 `approx_count_distinct`。
5. **控制输出列**：宽表导出会显著变慢，只选分析需要的列。
6. **超时处理**：缩小分区范围、按天分批导出、先算聚合指标；不要重复提交同一条超时 SQL。
7. **数据倾斜**：某分区/某 key 数据量过大时先 `GROUP BY key` 看分布，再决定拆分或加随机前缀。

## EXPLAIN 判读

`explain_sql` 返回执行计划文本。重点：

- `TableScan` 的分区过滤是否下推（`partition` 条件出现在扫描节点）。
- `Map Join` vs `Common Join`：大表 join 大表会走 reduce 侧 shuffle。
- `Filter Operator` 位置越靠前越好。
- 出现多个 `Reduce Output Operator` 说明 shuffle 较重。
