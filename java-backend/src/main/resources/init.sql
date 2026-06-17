-- 创建数据库
CREATE DATABASE IF NOT EXISTS `ai_kit` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

USE `ai_kit`;

-- 1. 文档表
CREATE TABLE IF NOT EXISTS `t_document` (
  `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
  `library_id` VARCHAR(64) NOT NULL COMMENT '知识库编号',
  `file_name` VARCHAR(255) NOT NULL COMMENT '原始文件名',
  `file_path` VARCHAR(500) NOT NULL COMMENT '服务器存储路径',
  `status` TINYINT DEFAULT 0 COMMENT '0:解析中, 1:解析完成, 2:失败',
  `create_time` DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX `idx_library` (`library_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2. 分析结果表
CREATE TABLE IF NOT EXISTS `t_analysis_result` (
  `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
  `doc_id` BIGINT NOT NULL COMMENT '关联文档ID',
  `summary` TEXT COMMENT '摘要内容',
  `key_points` JSON COMMENT '知识点列表',
  FOREIGN KEY (`doc_id`) REFERENCES `t_document`(`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3. 习题表
CREATE TABLE IF NOT EXISTS `t_quiz` (
  `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
  `doc_id` BIGINT NOT NULL,
  `question` TEXT NOT NULL COMMENT '题干',
  `options` JSON NOT NULL COMMENT '选项',
  `answer` CHAR(1) NOT NULL COMMENT '正确选项',
  `analysis` TEXT COMMENT '解析',
  FOREIGN KEY (`doc_id`) REFERENCES `t_document`(`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 4. 聊天记录表
CREATE TABLE IF NOT EXISTS `t_chat_history` (
  `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
  `library_id` VARCHAR(64) NOT NULL COMMENT '知识库编号',
  `employee_id` VARCHAR(64) NOT NULL COMMENT '员工编号',
  `doc_id` BIGINT COMMENT '关联文档ID',
  `role` VARCHAR(20) NOT NULL COMMENT 'user 或 assistant',
  `content` TEXT NOT NULL COMMENT '内容',
  `create_time` DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX `idx_library_employee` (`library_id`, `employee_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
