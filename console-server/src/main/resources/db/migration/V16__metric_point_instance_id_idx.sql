-- Wave D1 (P1-20): 为 HA 备副本 SSE 游标尾随查询 (MAX(id) GROUP BY instance_id)
-- 补充 (instance_id, id) 复合索引，消除每 2.5s 针对 metric_point 的全索引扫描。
-- 兼容 MySQL 8.0 与 H2 MODE=MySQL。
CREATE INDEX idx_metric_point_instance_id ON metric_point (instance_id, id);
