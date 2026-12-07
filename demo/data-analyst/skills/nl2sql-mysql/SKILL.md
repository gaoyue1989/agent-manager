---
name: nl2sql-mysql
displayName: MySQL 取数方言
description: 面向 MySQL 8.0 的只读取数写法：库表定位、日期函数、聚合与窗口函数、EXPLAIN 分析与网关强制 LIMIT 的写法约束。目标是 MySQL 数据源时加载本技能。
license: "MIT"
metadata:
  author: "agentmanager"
  version: "1.0.0"
---

# MySQL 取数规范

## 网关约束

- 只允许 `SELECT` / `WITH` / `SHOW` / `DESCRIBE` / `EXPLAIN`；多语句、DML/DDL、`FOR UPDATE`、`INTO OUTFILE` 一律拒绝。
- 网关会把查询包成 `SELECT * FROM (<你的SQL>) AS _oaf_gateway_limit LIMIT n`：
  - **派生表要求列名唯一**：`SELECT a.id, b.id FROM ...` 会报 duplicate column；必须起别名（`a.id AS order_id, b.id AS item_id`）。
  - 内层不要写 `ORDER BY ... LIMIT` 再指望外层保留顺序，需要稳定顺序时把 `ORDER BY` 写在内层并用别名区分列。
- 表必须在 `allowed_schemas` 白名单内；跨库查询只能用白名单内的库。
- 不写 `LIMIT` 也可以，网关会加；但分析明细时建议自己加，减少扫描。

## 定位对象

```sql
-- 列出当前库的表
SELECT table_name, table_comment, table_rows
FROM information_schema.tables
WHERE table_schema = 'sales'
ORDER BY table_name;
```

优先用网关的 `describe_schema`，不要手写 information_schema（慢且字段多）。

## 日期与时间

```sql
-- 按天聚合（created_at 为 datetime）
SELECT DATE(created_at) AS dt, COUNT(*) AS orders, SUM(amount) AS gmv
FROM sales.orders
WHERE created_at >= '2026-11-01' AND created_at < '2026-12-01'
GROUP BY DATE(created_at)
ORDER BY dt;

-- 按月
SELECT DATE_FORMAT(created_at, '%Y-%m') AS ym, SUM(amount) AS gmv
FROM sales.orders
WHERE created_at >= '2026-01-01' AND created_at < '2027-01-01'
GROUP BY ym ORDER BY ym;
```

- 用左闭右开区间（`>= 起`、`< 止`），避免 `BETWEEN` 在 datetime 上漏掉当天末尾。
- 时间列有索引时不要包函数：`WHERE created_at >= ?` 可走索引，`WHERE DATE(created_at) = ?` 不走。
- 时区：MySQL `DATETIME` 无时区，先确认写入时区；需要转换用 `CONVERT_TZ(created_at, '+00:00', '+08:00')`。

## 聚合与占比

```sql
SELECT status,
       COUNT(*) AS orders,
       ROUND(SUM(amount), 2) AS gmv,
       ROUND(100 * COUNT(*) / SUM(COUNT(*)) OVER (), 2) AS order_pct
FROM sales.orders
WHERE created_at >= '2026-11-01' AND created_at < '2026-12-01'
GROUP BY status
ORDER BY orders DESC;
```

- 占比用窗口函数一次算出，避免再发一条查询。
- 金额 `DECIMAL` 求和后 `ROUND`，不要用 `FLOAT` 比较。

## 窗口函数

```sql
-- 每个客户最近一笔订单
SELECT * FROM (
  SELECT o.*, ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY created_at DESC) AS rn
  FROM sales.orders o
) t WHERE rn = 1;
```

## 漏斗与留存（示例）

```sql
-- 复购：下单 >= 2 次的客户数
SELECT COUNT(*) AS repeat_customers FROM (
  SELECT customer_id FROM sales.orders
  WHERE status = 'paid' AND created_at >= '2026-11-01' AND created_at < '2026-12-01'
  GROUP BY customer_id HAVING COUNT(*) >= 2
) t;
```

## EXPLAIN 判读

`explain_sql` 返回 JSON（MySQL 8）。重点看：

- `access_type`：`ALL` 全表扫描；`index` 全索引扫描；`range`/`ref`/`eq_ref` 较好。
- `rows_examined_per_scan` 与 `filtered`：估算扫描行数与过滤率。
- `using_filesort` / `using_temporary_table`：排序或临时表，数据量大时变慢。
- `key` 为空说明没走索引：检查过滤列是否有索引、是否被函数包裹、类型是否隐式转换（字符串列传数字）。

## 性能习惯

1. 先聚合后明细：能 `GROUP BY` 出指标就不要拉明细。
2. 只选需要的列，禁止 `SELECT *` 进导出（宽表会拖慢序列化）。
3. 大表按时间列过滤，避免全表扫描。
4. 多表 join 前确认关联键唯一性（`SELECT COUNT(*), COUNT(DISTINCT id)`）。
5. 导出上限由 `max_export_rows` 控制，超限请先聚合或分批按时间切片。
