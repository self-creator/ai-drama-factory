-- demo 档的隔离命名空间。
-- 与 public 下的真实数据零重叠：所有 demo 表都建在 demo schema 里，
-- 想彻底重置只需 DROP SCHEMA demo CASCADE。
CREATE SCHEMA IF NOT EXISTS demo;
