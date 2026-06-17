package com.ai.kit.controller;

import com.ai.kit.dto.ChatMessageDTO;
import com.ai.kit.dto.ChatResponseDTO;
import com.ai.kit.dto.DocumentVO;
import com.ai.kit.dto.ReportDTO;
import com.ai.kit.dto.Result;
import com.ai.kit.service.StudyService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * ================================================================
 * StudyController — HTTP 接口层（Spring MVC 控制器）
 * ================================================================
 * 
 * 角色：前端（Streamlit / Apifox / 浏览器）的入口，接收 HTTP 请求并交给 Service 处理。
 * 类比餐厅：Controller = 前台接待，Service = 后厨。
 * 
 * 对外暴露的接口：
 *   POST /api/study/upload  — 上传 PDF + 全自动分析（建索引 → 出报告 → 存 MySQL）
 *   POST /api/study/ask     — RAG 智能问答（单文档，支持多轮对话）
 *   POST /api/study/ask-all — 跨文档 RAG 问答（同时检索知识库所有文档）★ 新增
 */
@RestController                       // = @Controller + @ResponseBody，每个方法返回值自动转 JSON
@RequestMapping("/api/study")          // 所有接口统一前缀 /api/study
@RequiredArgsConstructor              // Lombok：自动生成带参构造器，注入 final 字段
public class StudyController {

    // ===== 依赖注入 =====
    // 前台接待员不需要知道后厨怎么做菜，只需要知道找谁下单
    private final StudyService studyService;

    // ================================================================
    //  接口1：上传 PDF + 全自动分析
    // ================================================================
    /**
     * 用户上传一份 PDF，系统全自动完成：
     *   1. 保存 PDF 到本地磁盘（C:\...\项目测试\）
     *   2. 调 Python AI 服务：
     *      - /ai/upload：提取文本 → 切片 → 向量化 → 入库 FAISS → 持久化落盘
     *      - /ai/study/analyze：采样 8 个切片 → 发大模型 → 返回 JSON（摘要+知识点+5 道题）
     *   3. 把摘要、知识点、题目存入 MySQL（t_analysis_result 表 + t_quiz 表）
     *   4. 返回 docId（后续问答需要用这个 ID 定位文档）
     *
     * 完整调用链：
     *   前端 → Java Controller → Java Service → RestTemplate HTTP → Python FastAPI → 大模型 API
     *              ↗       我的数据库：文档/报告/题目/聊天记录 存入 MySQL            ↗ FAISS 索引：存入 C:\...\project_test\rag\
     *
     * @param libraryId   X-Library-Id 请求头，知识库编号
     * @param file        用户上传的 PDF 文件
     * @param modelType   大模型选择：deepseek 或 tongyi（默认 deepseek）
     * @param docType     文档类型：general 通用 / structured 合同/法条
     * @return            Result.success(docId) — docId 是生成的文档主键
     */
    @PostMapping("/upload")
    public Result<Long> upload(
            @RequestHeader("X-Library-Id") String libraryId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "model_type", defaultValue = "deepseek") String modelType,
            @RequestParam(value = "doc_type", defaultValue = "general") String docType) {
        try {
            Long docId = studyService.uploadAndAnalyze(libraryId, file, modelType, docType);
            return Result.success(docId);
        } catch (Exception e) {
            return Result.error("上传并分析失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口2：基于文档的 RAG 智能问答
    // ================================================================
    /**
     * 用户针对已上传的文档提问，系统：
     *   1. 从 MySQL 查出该员工在该文档下的最近 10 条聊天记录（多轮对话历史）
     *   2. 把问题 + 历史 + docId 发给 Python /ai/study/ask
     *   3. Python 把问题送进 FAISS 语义检索 → 找到最相关的切片 → 调大模型 → 返回回答
     *   4. 把用户问题和 AI 回答存入 MySQL t_chat_history 表（下次提问时有上下文）
     *
     * @param libraryId  知识库编号
     * @param employeeId 员工编号（隔离聊天记录）
     * @param docId      文档 ID（查询哪份文档的 FAISS 索引）
     * @param question   用户的文本问题
     * @param modelType  大模型选择
     * @return           Result.success({ answer: "...", sources: [...] })
     */
    @PostMapping("/ask")
    public Result<ChatResponseDTO> ask(
            @RequestHeader("X-Library-Id") String libraryId,
            @RequestHeader("X-Employee-Id") String employeeId,
            @RequestParam("doc_id") Long docId,
            @RequestParam("question") String question,
            @RequestParam(value = "model_type", defaultValue = "deepseek") String modelType) {
        try {
            ChatResponseDTO response = studyService.askQuestion(libraryId, employeeId, docId, question, modelType);
            return Result.success(response);
        } catch (Exception e) {
            return Result.error("问答失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口2.1：基于文档的 RAG 智能问答（SSE 流式）★ 新增
    // ================================================================
    /**
     * 和 /ask 功能相同，但通过 SSE 流式返回，前端实现打字机效果。
     *
     * SSE 事件类型：
     *   event: token    → data: "每个字"
     *   event: sources  → data: [{content:"...", chunk_index:N}, ...]
     *   event: error    → data: "错误信息"
     *
     * 前端用 EventSource 或 fetch + ReadableStream 消费这个端点
     */
    @PostMapping("/ask/stream")
    public SseEmitter askStream(
            @RequestHeader("X-Library-Id") String libraryId,
            @RequestHeader("X-Employee-Id") String employeeId,
            @RequestParam("doc_id") Long docId,
            @RequestParam("question") String question,
            @RequestParam(value = "model_type", defaultValue = "deepseek") String modelType) {

        // 60 秒超时（LLM 可能比较慢）
        SseEmitter emitter = new SseEmitter(120_000L);

        // 在独立线程里执行流式调用，避免阻塞 Tomcat 线程
        new Thread(() -> studyService.askQuestionStream(libraryId, employeeId, docId, question, modelType, emitter),
                   "sse-stream-" + employeeId).start();

        return emitter;
    }

    // ================================================================
    //  接口3：查询聊天记录回显
    // ================================================================

    @GetMapping("/chat-history")
    public Result<List<ChatMessageDTO>> chatHistory(
            @RequestHeader("X-Library-Id") String libraryId,
            @RequestHeader("X-Employee-Id") String employeeId,
            @RequestParam("doc_id") Long docId) {
        try {
            List<ChatMessageDTO> messages = studyService.getChatHistory(libraryId, employeeId, docId);
            return Result.success(messages);
        } catch (Exception e) {
            return Result.error("查询聊天记录失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口4：查询学习报告（摘要 + 知识点 + 习题）
    // ================================================================
    @GetMapping("/report")
    public Result<ReportDTO> report(
            @RequestParam("doc_id") Long docId) {
        try {
            ReportDTO report = studyService.getReport(docId);
            if (report == null) {
                return Result.error("该文档尚未生成报告");
            }
            return Result.success(report);
        } catch (Exception e) {
            return Result.error("查询报告失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口5：查询知识库文档列表
    // ================================================================
    @GetMapping("/documents")
    public Result<List<DocumentVO>> documents(
            @RequestHeader("X-Library-Id") String libraryId) {
        try {
            List<DocumentVO> docs = studyService.getDocuments(libraryId);
            return Result.success(docs);
        } catch (Exception e) {
            return Result.error("查询文档列表失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口2.2：跨文档 RAG 问答 ★ 新增
    // ================================================================
    /**
     * 不指定 doc_id，系统自动检索知识库内所有已建索引的文档，
     * 各文档各自走自己的检索引擎（general 语义向量 / structured 关键词融合），
     * 最终合并全局排序，取 top 结果发给大模型。
     *
     * @param libraryId  知识库编号
     * @param employeeId 员工编号
     * @param question   用户问题
     * @param modelType  大模型选择
     */
    @PostMapping("/ask-all")
    public Result<ChatResponseDTO> askAll(
            @RequestHeader("X-Library-Id") String libraryId,
            @RequestHeader("X-Employee-Id") String employeeId,
            @RequestParam("question") String question,
            @RequestParam(value = "model_type", defaultValue = "deepseek") String modelType) {
        try {
            ChatResponseDTO response = studyService.askAllDocuments(libraryId, employeeId, question, modelType);
            return Result.success(response);
        } catch (Exception e) {
            return Result.error("跨文档问答失败: " + e.getMessage());
        }
    }

    // ================================================================
    //  接口4：检索结果反馈（👍/👎）★ 新增
    // ================================================================
    /**
     * 结构化文档模式下，用户对检索到的条款打 👍 或 👎。
     * 反馈数据传给 Python 存入 feedback.json，影响后续检索排序。
     */
    @PostMapping("/feedback")
    public Result<Void> feedback(
            @RequestParam("doc_id") Long docId,
            @RequestParam("chunk_index") int chunkIndex,
            @RequestParam("is_positive") boolean isPositive) {
        studyService.sendFeedback(docId, chunkIndex, isPositive);
        return Result.success(null);
    }
}
