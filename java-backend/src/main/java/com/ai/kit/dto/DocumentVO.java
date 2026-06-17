package com.ai.kit.dto;

import lombok.Data;
import java.time.LocalDateTime;

/**
 * 文档列表回显 DTO
 */
@Data
public class DocumentVO {
    private Long id;
    private String fileName;
    private Integer status;       // 0:解析中, 1:完成, 2:失败
    private LocalDateTime createTime;
}
