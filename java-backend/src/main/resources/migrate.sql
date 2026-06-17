-- ================================================================
-- 数据库迁移脚本：session_id → library_id / employee_id
-- 在 MySQL 中直接执行即可（数据不会丢）
-- ================================================================

USE `ai_kit`;

-- 1. t_document 表：session_id → library_id
ALTER TABLE `t_document` 
    CHANGE COLUMN `session_id` `library_id` VARCHAR(64) NOT NULL COMMENT '知识库编号';

-- 2. t_chat_history 表：session_id → library_id，新增 employee_id
ALTER TABLE `t_chat_history` 
    CHANGE COLUMN `session_id` `library_id` VARCHAR(64) NOT NULL COMMENT '知识库编号';

ALTER TABLE `t_chat_history` 
    ADD COLUMN `employee_id` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '员工编号' AFTER `library_id`;

-- 3. 索引调整：删旧的，建新的
ALTER TABLE `t_chat_history` 
    DROP INDEX `idx_session`;

ALTER TABLE `t_chat_history` 
    ADD INDEX `idx_library_employee` (`library_id`, `employee_id`);

ALTER TABLE `t_document` 
    ADD INDEX `idx_library` (`library_id`);
