package com.ai.kit.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import java.util.List;

/**
 * 对应 Python /ai/study/ask 接口返回的 JSON。
 *
 * sources 字段兼容两种格式：
 *   旧：["文本1", "文本2"]                         (List<String>)
 *   新：[{"content":"...", "chunk_index":0}, ...]   (List<Object>)
 */
@Data
public class ChatResponseDTO {
    private String answer;
    private List<Object> sources;
}
