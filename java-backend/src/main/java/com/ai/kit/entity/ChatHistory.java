package com.ai.kit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("t_chat_history")
public class ChatHistory {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String libraryId;
    private String employeeId;
    private Long docId;
    private String role; // user, assistant
    private String content;
    private LocalDateTime createTime;
}
