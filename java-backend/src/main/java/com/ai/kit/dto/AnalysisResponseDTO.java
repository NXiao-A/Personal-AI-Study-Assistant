package com.ai.kit.dto;

import lombok.Data;
import java.util.List;

/**
 * 对应 Python /ai/study/analyze 接口返回的 JSON
 */
@Data
public class AnalysisResponseDTO {
    private String summary;
    private List<String> keyPoints;
    private List<QuizDTO> quizzes;

    @Data
    public static class QuizDTO {
        private String question;
        private List<String> options;
        private String answer;
        private String analysis;
    }
}
