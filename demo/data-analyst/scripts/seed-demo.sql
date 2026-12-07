-- 演示数据集：销售订单（MySQL 8）
-- 用法（需写权限账号）：
--   mysql -h oaf-mysql.agent-platform.svc.cluster.local -uroot -p < seed-demo.sql
-- 然后给只读账号授权：
--   GRANT SELECT ON sales.* TO 'readonly'@'%';
-- 网关配置中把数据源 database/allowed_schemas 指向 sales。

CREATE DATABASE IF NOT EXISTS sales DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE sales;

CREATE TABLE IF NOT EXISTS orders (
  id BIGINT PRIMARY KEY,
  customer VARCHAR(64) NOT NULL COMMENT '客户名',
  channel VARCHAR(16) NOT NULL COMMENT '渠道：online|store|partner',
  amount DECIMAL(12,2) NOT NULL COMMENT '成交金额（元）',
  status VARCHAR(16) NOT NULL COMMENT 'paid|refunded|cancelled',
  created_at DATETIME NOT NULL COMMENT '下单时间',
  KEY idx_orders_created_at (created_at),
  KEY idx_orders_status (status)
) ENGINE=InnoDB COMMENT='订单事实表';

CREATE TABLE IF NOT EXISTS order_items (
  id BIGINT PRIMARY KEY,
  order_id BIGINT NOT NULL,
  sku VARCHAR(32) NOT NULL,
  quantity INT NOT NULL,
  unit_price DECIMAL(12,2) NOT NULL,
  KEY idx_items_order_id (order_id)
) ENGINE=InnoDB COMMENT='订单明细表';

TRUNCATE TABLE order_items;
TRUNCATE TABLE orders;

INSERT INTO orders (id, customer, channel, amount, status, created_at) VALUES
 (1,'acme','online',120.50,'paid','2026-11-01 10:00:00'),
 (2,'globex','store',88.00,'paid','2026-11-02 11:20:00'),
 (3,'initech','online',0.00,'cancelled','2026-11-03 09:15:00'),
 (4,'acme','partner',990.99,'paid','2026-11-04 14:40:00'),
 (5,'umbrella','online',42.42,'refunded','2026-11-05 16:05:00'),
 (6,'globex','online',75.00,'paid','2026-11-06 08:30:00'),
 (7,'acme','store',310.00,'paid','2026-11-07 12:00:00'),
 (8,'hooli','partner',15.00,'paid','2026-11-08 13:45:00'),
 (9,'umbrella','online',260.10,'paid','2026-11-09 17:10:00'),
 (10,'initech','store',500.00,'refunded','2026-11-10 10:55:00'),
 (11,'hooli','online',180.00,'paid','2026-11-11 11:11:00'),
 (12,'acme','online',66.60,'paid','2026-11-12 19:00:00');

INSERT INTO order_items (id, order_id, sku, quantity, unit_price) VALUES
 (1,1,'SKU-A',2,60.25),(2,2,'SKU-B',1,88.00),(3,4,'SKU-C',3,330.33),
 (4,6,'SKU-A',1,75.00),(5,7,'SKU-B',2,155.00),(6,9,'SKU-C',1,260.10),
 (7,11,'SKU-A',3,60.00),(8,12,'SKU-B',1,66.60);
