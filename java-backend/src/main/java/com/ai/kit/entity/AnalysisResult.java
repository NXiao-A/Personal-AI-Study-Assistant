package com.ai.kit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;
import java.util.List;

@Data
@TableName(value = "t_analysis_result", autoResultMap = true)
public class AnalysisResult {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long docId;
    private String summary;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<String> keyPoints;
}
