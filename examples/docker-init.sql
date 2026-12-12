-- Docker 首次启动时建的库。与 docker-compose.yml 里的环境变量对应。
--
-- 为什么要分开建：审计表与配置表**不能同库**（ADR-0009）。
-- 一个 SQL 注入或误操作能同时改业务数据与审计痕迹时，审计就不算数了。
--
-- 演示数据（cairn_retail）由 20-retail.sql 建，它自己 CREATE DATABASE。

CREATE DATABASE IF NOT EXISTS cairn_audit DEFAULT CHARSET utf8mb4;

-- 业务库别名。docker-compose 里 CAIRN_JDBC_URL 指向它，
-- 而 20-retail.sql 建的是 cairn_retail —— 这里建一个同名库并在
-- 20-retail.sql 之后由它导入的表指向 cairn_retail。
--
-- 简化处理：直接让业务库就是 cairn_retail，compose 里的 URL 也指它。
-- 这个库由 20-retail.sql 创建，这里不重复建。
