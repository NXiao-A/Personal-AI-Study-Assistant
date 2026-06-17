package com.ai.kit.dto;

import lombok.Data;
import java.time.LocalDateTime;

/**
 * 聊天记录回显 DTO
 * 前端拿到后按时间顺序展示对话
 */
@Data
public class ChatMessageDTO {
    private Long id;
    private Long docId;
    private String fileName;   // 关联查询 t_document 表
    private String filePath;   // 关联查询 t_document 表
    private String role;       // "user" 或 "assistant"
    private String content;    // 消息内容
    private LocalDateTime createTime;
}
