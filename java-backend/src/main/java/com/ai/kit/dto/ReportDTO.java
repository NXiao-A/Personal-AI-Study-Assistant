package com.ai.kit.dto;

import lombok.Data;
import java.util.List;

/**
 * 学习报告查询结果 DTO
 * 前端调用 GET /api/study/report?doc_id=xx 时返回
 */
@Data
public class ReportDTO {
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
