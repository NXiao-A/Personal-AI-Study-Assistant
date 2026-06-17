package com.ai.kit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("t_document")
public class Document {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String libraryId;
    private String fileName;
    private String filePath;
    private Integer status; // 0:解析中, 1:解析完成, 2:失败
    private LocalDateTime createTime;
}
