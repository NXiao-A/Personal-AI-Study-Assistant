package com.ai.kit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;
import java.util.List;

@Data
@TableName(value = "t_quiz", autoResultMap = true)
public class Quiz {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long docId;
    private String question;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<String> options;

    private String answer;
    private String analysis;
}
