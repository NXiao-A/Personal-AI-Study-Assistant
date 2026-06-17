package com.ai.kit.service;

import com.ai.kit.dto.AnalysisResponseDTO;
import com.ai.kit.dto.ChatMessageDTO;
import com.ai.kit.dto.ChatResponseDTO;
import com.ai.kit.dto.DocumentVO;
import com.ai.kit.dto.ReportDTO;
import com.ai.kit.entity.*;
import com.ai.kit.mapper.*;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * ================================================================
 * StudyService — 核心业务类（Service 层）
 * ================================================================
 * 
 * 角色：整个系统的"总调度师"。
 * 它不自己干活，而是协调各个组件完成复杂业务流程：
 *   - 文件系统    : 保存 PDF 到本地磁盘
 *   - MySQL       : 文档/报告/题目/聊天记录 的 CRUD
 *   - Python AI   : 通过 AIServiceClient 调 AI 服务
 *   - Redis       : （预留）缓存
 * 
 * 完整上传流程（uploadAndAnalyze）：
 *   ① 存 PDF 到本地磁盘
 *   ② 在 MySQL t_document 表建记录 → 拿到 docId
 *   ③ 调 Python /ai/upload → PDF 提取文本 → 切片 → 向量化 → FAISS 入库 + 落盘
 *   ④ 调 Python /ai/study/analyze → 采样切片 → 大模型 → 返回 JSON
 *   ⑤ JSON 解析后存 MySQL：
 *       t_analysis_result : 摘要 + 知识点
 *       t_quiz            : 5 道选择题
 *   ⑥ 更新文档状态为"完成"
 *   ⑦ 返回 docId 给前端
 * 
 * 问答流程（askQuestion）：
 *   ① 从 MySQL t_chat_history 查该员工对该文档的最近聊天
 *   ② 调 Python /ai/study/ask → FAISS 检索 → 大模型回答
 *   ③ 用户问题 + AI 回答 → 写入 MySQL t_chat_history
 *   ④ 返回 AI 回答 + 引用来源
 */
@Service
@Slf4j
@RequiredArgsConstructor  // Lombok：自动生成构造器，注入所有 final 字段
public class StudyService {

    // ===== MyBatis-Plus Mapper（操作 MySQL）=====
    private final DocumentMapper documentMapper;         // t_document 表操作
    private final AnalysisResultMapper analysisResultMapper;  // t_analysis_result 表
    private final QuizMapper quizMapper;                 // t_quiz 表
    private final ChatHistoryMapper chatHistoryMapper;   // t_chat_history 表

    // ===== Python AI 客户端 =====
    private final AIServiceClient aiServiceClient;

    // ===== JSON 工具（序列化聊天历史发给 Python）=====
    private final ObjectMapper objectMapper;

    // ===== PDF 存储目录 =====
    // 从 application.yml 读取：file.upload-dir = C:\Users\86132\Desktop\项目测试
    @Value("${file.upload-dir}")
    private String uploadDir;

    // ================================================================
    //  方法1：上传 PDF 并全自动分析（核心流程 ★）
    // ================================================================
    /**
     * 用户上传一份 PDF，一条龙完成：存文件 → 建索引 → 出报告 → 入库。
     *
     * @Transactional 注解的作用：
     *   如果第 7 步存题目时数据库挂了，前面插入的文档记录和报告记录会自动回滚。
     *   保证数据一致性：要么全做完，要么全不做。
     *
     * @param libraryId 知识库编号（来自 X-Library-Id 请求头）
     * @param file      用户上传的 PDF 文件
     * @param modelType 大模型选择（deepseek 或 tongyi）
     * @param docType   文档类型（general 通用 / structured 合同法条）
     * @return          docId（文档主键，后续问答要用）
     * @throws IOException 文件读写异常
     */
    @Transactional
    public Long uploadAndAnalyze(String libraryId, MultipartFile file, String modelType, String docType) throws IOException {
        // ===== ① 文件本地持久化 =====
        // 原始文件名：机器学习入门.pdf
        String originalFilename = file.getOriginalFilename();
        // 后缀：.pdf
        String suffix = originalFilename.substring(originalFilename.lastIndexOf("."));
        // UUID 重命名防止冲突：a1b2c3d4-...pdf
        // 为什么用 UUID？多个用户上传同名的 "笔记.pdf" 会覆盖
        String newFilename = UUID.randomUUID().toString() + suffix;

        // 确保上传目录存在
        Path uploadPath = Paths.get(uploadDir);
        if (!Files.exists(uploadPath)) {
            Files.createDirectories(uploadPath);
        }

        // 写入磁盘：C:\...\项目测试\a1b2c3d4-...pdf
        Path targetPath = uploadPath.resolve(newFilename);
        file.transferTo(targetPath.toFile());

        // ===== ② MySQL 创建文档记录 =====
        Document document = new Document();
        document.setLibraryId(libraryId);        // 记录属于哪个知识库
        document.setFileName(originalFilename);  // 原始文件名（前端展示用）
        document.setFilePath(targetPath.toString());  // 磁盘绝对路径
        document.setStatus(0);                   // 0=解析中
        documentMapper.insert(document);         // INSERT INTO t_document ...
        Long docId = document.getId();           // 拿到自增主键，后续全靠这个 ID 定位

        // ===== ③ 调 Python 建 FAISS 索引 =====
        // 从刚才保存的文件读回字节流（因为 transferTo 之后原始 MultipartFile 流可能已被关闭）
        byte[] fileBytes = Files.readAllBytes(targetPath);
                boolean indexed = aiServiceClient.uploadDocument(fileBytes, originalFilename, docId, modelType, docType);
        if (!indexed) {
            // 失败 → 标记状态为 2（失败）
            document.setStatus(2);
            documentMapper.updateById(document);
            throw new RuntimeException("AI 服务索引失败");
        }

        // ===== ④ 调 Python 生成学习报告（摘要 + 知识点 + 5 道题）=====
        // 返回的 DTO 对应 Python 的 JSON：
        // { "summary": "...", "key_points": [...], "quizzes": [{...}, ...] }
        AnalysisResponseDTO analysisResponse = aiServiceClient.analyzeStudy(modelType, docId);

        // ===== ⑤ 存分析结果表（t_analysis_result）=====
        AnalysisResult analysisResult = new AnalysisResult();
        analysisResult.setDocId(docId);
        analysisResult.setSummary(analysisResponse.getSummary());      // 300字摘要
        analysisResult.setKeyPoints(analysisResponse.getKeyPoints());  // 知识点列表（JSON格式存MySQL）
        analysisResultMapper.insert(analysisResult);

        // ===== ⑥ 逐题存入习题表（t_quiz）=====
        for (AnalysisResponseDTO.QuizDTO q : analysisResponse.getQuizzes()) {
            Quiz quiz = new Quiz();
            quiz.setDocId(docId);
            quiz.setQuestion(q.getQuestion());      // 题干
            quiz.setOptions(q.getOptions());          // 四个选项 JSON
            quiz.setAnswer(q.getAnswer());            // A/B/C/D
            quiz.setAnalysis(q.getAnalysis());        // 解析
            quizMapper.insert(quiz);
        }

        // ===== ⑦ 更新文档状态为"完成" =====
        document.setStatus(1);  // 0=解析中 → 1=完成
        documentMapper.updateById(document);

        return docId;
    }

    // ================================================================
    //  方法2：RAG 智能问答（带多轮对话）
    // ================================================================
    /**
     * 基于已上传的文档进行 AI 问答，支持多轮对话记忆。
     *
     * 多轮记忆是怎么实现的？
     *   每次问答结束后，用户消息和 AI 回复都存入 t_chat_history。
     *   下次提问时，查出最近 10 条历史打包成 JSON 发给 Python。
     *   Python 把这些历史放进 Messages，大模型就有了"上下文记忆"。
     *
     * @param libraryId  知识库编号
     * @param employeeId 员工编号（隔离聊天记录）
     * @param docId      对哪份文档提问
     * @param question   用户的问题
     * @param modelType  大模型选择
     * @return           ChatResponseDTO（answer + sources）
     */
    @Transactional
    public ChatResponseDTO askQuestion(String libraryId, String employeeId, Long docId, String question, String modelType) {
        // ===== ① 查询多轮对话历史（同一员工 + 同一文档，最近 10 条）=====
        List<ChatHistory> histories = chatHistoryMapper.selectList(
                new LambdaQueryWrapper<ChatHistory>()
                        .eq(ChatHistory::getLibraryId, libraryId)
                        .eq(ChatHistory::getEmployeeId, employeeId)
                        .eq(ChatHistory::getDocId, docId)
                        .orderByDesc(ChatHistory::getCreateTime)
                        .last("limit 10")
        );

        // ===== ② 把历史记录转成 JSON 字符串 =====
        // 格式：[{"role":"user","content":"什么是监督学习"}, {"role":"assistant","content":"监督学习是..."}]
        String historyJson = null;
        try {
            List<Object> historyList = histories.stream()
                    .map(h -> new Object() {
                        public String role = h.getRole();      // "user" 或 "assistant"
                        public String content = h.getContent(); // 消息原文
                    })
                    .collect(Collectors.toList());
            historyJson = objectMapper.writeValueAsString(historyList);
        } catch (JsonProcessingException e) {
            log.error("历史记录序列化失败", e);
        }

        // ===== ③ 调 Python 问答接口 =====
        ChatResponseDTO aiResponse = aiServiceClient.askQuestion(question, historyJson, modelType, docId);

        // ===== ④ 把本轮对话存进 MySQL（下次提问就有历史了）=====
        // 存用户的问题
        ChatHistory userChat = new ChatHistory();
        userChat.setLibraryId(libraryId);
        userChat.setEmployeeId(employeeId);
        userChat.setDocId(docId);
        userChat.setRole("user");
        userChat.setContent(question);
        chatHistoryMapper.insert(userChat);

        // 存 AI 的回答
        ChatHistory assistantChat = new ChatHistory();
        assistantChat.setLibraryId(libraryId);
        assistantChat.setEmployeeId(employeeId);
        assistantChat.setDocId(docId);
        assistantChat.setRole("assistant");
        assistantChat.setContent(aiResponse.getAnswer());
        chatHistoryMapper.insert(assistantChat);

        return aiResponse;
    }

    // ================================================================
    //  方法2.1：RAG 智能问答（SSE 流式输出）★ 新增
    // ================================================================
    /**
     * 与 askQuestion 流程相同，但通过 SseEmitter 向前端推送 token。
     * 前端实现打字机效果，无需等待完整回答。
     *
     * 流程：
     *   ① 查多轮对话历史
     *   ② 构建 history JSON
     *   ③ 异步调用 Python SSE 端点
     *   ④ 每收到一个 token → SseEmitter.send()
     *   ⑤ 收到 done 事件 → 保存助理回答到 DB → emitter.complete()
     *
     * @param emitter  Spring 的 SSE 发射器（由 Controller 创建并传入）
     */
    public void askQuestionStream(String libraryId, String employeeId, Long docId, String question,
                                   String modelType, SseEmitter emitter) {
        StringBuilder fullAnswer = new StringBuilder();       // 累积完整回答（最后存库用）
        List<Map<String, Object>> sources = new ArrayList<>();  // 来源切片

        try {
            // ===== ① 查多轮对话历史 =====
            List<ChatHistory> histories = chatHistoryMapper.selectList(
                    new LambdaQueryWrapper<ChatHistory>()
                            .eq(ChatHistory::getLibraryId, libraryId)
                            .eq(ChatHistory::getEmployeeId, employeeId)
                            .eq(ChatHistory::getDocId, docId)
                            .orderByDesc(ChatHistory::getCreateTime)
                            .last("limit 10")
            );

            // ===== ② 构建 history JSON =====
            String historyJson = null;
            try {
                List<Object> historyList = histories.stream()
                        .map(h -> {
                            Map<String, String> m = new java.util.HashMap<>();
                            m.put("role", h.getRole());
                            m.put("content", h.getContent());
                            return m;
                        })
                        .collect(Collectors.toList());
                historyJson = objectMapper.writeValueAsString(historyList);
            } catch (JsonProcessingException e) {
                log.error("历史记录序列化失败", e);
            }

            // ===== ③ 异步调 Python SSE 端点 =====
            // send 事件是线程安全的，可以在这里直接推送
            aiServiceClient.streamAskQuestion(question, historyJson, modelType, docId, event -> {
                try {
                    String type = (String) event.get("type");
                    if ("token".equals(type)) {
                        // 每个 token 推给前端
                        String content = (String) event.get("content");
                        fullAnswer.append(content);  // 累积回答
                        emitter.send(SseEmitter.event()
                                .name("token")
                                .data(content));
                    } else if ("done".equals(type)) {
                        // 流结束，附带完整回答和来源
                        String doneAnswer = (String) event.get("answer");
                        if (doneAnswer != null && fullAnswer.length() == 0) {
                            fullAnswer.setLength(0);
                            fullAnswer.append(doneAnswer);
                        }
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> rawSources =
                                (List<Map<String, Object>>) event.get("sources");
                        if (rawSources != null) {
                            sources.addAll(rawSources);
                        }
                        // ★ 序列化为 JSON 字符串，否则 SseEmitter 会用 toString()
                        emitter.send(SseEmitter.event()
                                .name("sources")
                                .data(objectMapper.writeValueAsString(sources)));
                    }
                } catch (Exception e) {
                    log.error("SSE 推送失败", e);
                }
            });

            // ===== ④ 保存对话记录到 DB =====
            saveChatRecord(libraryId, employeeId, docId, "user", question);
            saveChatRecord(libraryId, employeeId, docId, "assistant", fullAnswer.toString());

            emitter.complete();

        } catch (Exception e) {
            log.error("流式问答失败", e);
            try {
                emitter.send(SseEmitter.event()
                        .name("error")
                        .data("问答失败: " + e.getMessage()));
            } catch (Exception ex) { /* ignore */ }
            emitter.completeWithError(e);
        }
    }

    /**
     * 保存单条聊天记录
     */
    private void saveChatRecord(String libraryId, String employeeId, Long docId, String role, String content) {
        if (content == null || content.isEmpty()) return;
        ChatHistory record = new ChatHistory();
        record.setLibraryId(libraryId);
        record.setEmployeeId(employeeId);
        record.setDocId(docId);
        record.setRole(role);
        record.setContent(content);
        chatHistoryMapper.insert(record);
    }

    // ================================================================
    //  方法3：查询聊天记录（回显具体对话内容）
    // ================================================================
    /**
     * 查某个会话在某份文档下的所有聊天记录，按时间升序排列。
     * 前端拿到后直接渲染成对话气泡。
     *
     * @param libraryId  知识库编号
     * @param employeeId 员工编号
     * @param docId      文档 ID
     * @return           聊天记录列表 [{role, content, createTime}, ...]
     */
    public List<ChatMessageDTO> getChatHistory(String libraryId, String employeeId, Long docId) {
        List<ChatHistory> records = chatHistoryMapper.findByLibraryEmployeeAndDoc(libraryId, employeeId, docId);

        // 联查 t_document 拿文件名和路径（每条记录共享同一份文档，只查一次即可）
        Document document = documentMapper.selectById(docId);
        String fileName = (document != null) ? document.getFileName() : null;
        String filePath = (document != null) ? document.getFilePath() : null;

        return records.stream().map(record -> {
            ChatMessageDTO dto = new ChatMessageDTO();
            dto.setId(record.getId());
            dto.setDocId(record.getDocId());
            dto.setFileName(fileName);
            dto.setFilePath(filePath);
            dto.setRole(record.getRole());
            dto.setContent(record.getContent());
            dto.setCreateTime(record.getCreateTime());
            return dto;
        }).collect(Collectors.toList());
    }

    // ================================================================
    //  方法4：查询学习报告（摘要 + 知识点 + 习题）
    // ================================================================
    /**
     * 根据 docId 查询已生成的学习报告。
     *
     * @param docId 文档 ID
     * @return      报告内容，如果还没生成则返回 null
     */
    public ReportDTO getReport(Long docId) {
        AnalysisResult analysis = analysisResultMapper.selectOne(
                new LambdaQueryWrapper<AnalysisResult>()
                        .eq(AnalysisResult::getDocId, docId)
        );
        if (analysis == null) {
            return null;
        }

        List<Quiz> quizList = quizMapper.selectList(
                new LambdaQueryWrapper<Quiz>()
                        .eq(Quiz::getDocId, docId)
        );

        ReportDTO report = new ReportDTO();
        report.setSummary(analysis.getSummary());
        report.setKeyPoints(analysis.getKeyPoints());

        List<ReportDTO.QuizDTO> quizDTOs = quizList.stream().map(q -> {
            ReportDTO.QuizDTO dto = new ReportDTO.QuizDTO();
            dto.setQuestion(q.getQuestion());
            dto.setOptions(q.getOptions());
            dto.setAnswer(q.getAnswer());
            dto.setAnalysis(q.getAnalysis());
            return dto;
        }).collect(Collectors.toList());
        report.setQuizzes(quizDTOs);

        return report;
    }

    // ================================================================
    //  方法5：查询用户文档列表
    // ================================================================
    /**
     * 查某个知识库下所有已完成解析的文档，按时间倒序。
     */
    public List<DocumentVO> getDocuments(String libraryId) {
        List<Document> docs = documentMapper.selectList(
                new LambdaQueryWrapper<Document>()
                        .eq(Document::getLibraryId, libraryId)
                        .eq(Document::getStatus, 1)           // 只查解析完成的
                        .orderByDesc(Document::getCreateTime)
        );
        return docs.stream().map(d -> {
            DocumentVO vo = new DocumentVO();
            vo.setId(d.getId());
            vo.setFileName(d.getFileName());
            vo.setStatus(d.getStatus());
            vo.setCreateTime(d.getCreateTime());
            return vo;
        }).collect(Collectors.toList());
    }

    // ================================================================
    //  方法6：跨文档 RAG 问答 ★ 新增
    // ================================================================
    /**
     * 不指定 doc_id，系统自动检索知识库内所有已建索引的文档。
     * 各文档各自走自己的检索引擎，结果合并排序后发给大模型。
     *
     * @param libraryId  知识库编号
     * @param employeeId 员工编号
     * @param question   用户问题
     * @param modelType  大模型选择
     */
    public ChatResponseDTO askAllDocuments(String libraryId, String employeeId, String question, String modelType) {
        // ① 查出该知识库下所有已完成的文档
        List<Document> docs = documentMapper.selectList(
                new LambdaQueryWrapper<Document>()
                        .eq(Document::getLibraryId, libraryId)
                        .eq(Document::getStatus, 1)
        );
        if (docs.isEmpty()) {
            ChatResponseDTO empty = new ChatResponseDTO();
            empty.setAnswer("该知识库下暂无已解析的文档，请先上传文档。");
            return empty;
        }

        // ② 收集所有 doc_id
        List<Long> docIds = docs.stream().map(Document::getId).collect(Collectors.toList());

        // ③ 调 Python 跨文档检索接口
        ChatResponseDTO aiResponse = aiServiceClient.askAllDocuments(question, docIds, modelType);

        // ④ 保存聊天记录（跨文档问答没有单一 doc_id，用 0 占位）
        saveChatRecord(libraryId, employeeId, 0L, "user", question);
        saveChatRecord(libraryId, employeeId, 0L, "assistant", aiResponse.getAnswer());

        return aiResponse;
    }

    // ================================================================
    //  方法7：发送检索反馈（👍/👎）★ 新增
    // ================================================================
    /**
     * 结构化文档模式下，用户对检索到的条款打分。
     * 反馈数据通过 Python 存入 feedback.json，影响后续排序权重。
     */
    public void sendFeedback(Long docId, int chunkIndex, boolean isPositive) {
        aiServiceClient.sendFeedback(docId, chunkIndex, isPositive);
    }
}
