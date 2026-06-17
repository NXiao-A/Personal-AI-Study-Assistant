package com.ai.kit.service;

import com.ai.kit.dto.AnalysisResponseDTO;
import com.ai.kit.dto.ChatResponseDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * ================================================================
 * AIServiceClient — Python AI 服务的 HTTP 客户端
 * ================================================================
 * 
 * 角色：Java 和 Python 之间的"翻译官"。
 * 用 Spring 自带的 RestTemplate 发送 HTTP 请求到 Python FastAPI 服务。
 * 
 * 三个方法分别对应 Python 的三个接口：
 *   uploadDocument  →  POST /ai/upload         （PDF 索引）
 *   analyzeStudy    →  POST /ai/study/analyze  （生成报告+出题）
 *   askQuestion     →  POST /ai/study/ask      （RAG 问答）
 *   sendFeedback    →  POST /ai/study/feedback （检索反馈）
 * 
 * 为什么选 RestTemplate 而不是 Feign/Hutool？
 *   - 零额外依赖，Spring 自带
 *   - 跨语言调用，不需要对方也是 Java
 *   - 简单够用
 */
@Service
@Slf4j
public class AIServiceClient {

    // ===== Python 服务地址 =====
    // 从 application.yml 的 ai-service.url 读取，默认 http://localhost:8000
    @Value("${ai-service.url}")
    private String aiServiceUrl;

    // ===== HTTP 客户端 =====
    // RestTemplate 相当于浏览器，能发 GET/POST 请求
    private final RestTemplate restTemplate = new RestTemplate();

    // ===== JSON 解析器 =====
    // 用于解析 SSE 流中的 JSON 事件
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ================================================================
    //  方法1：上传 PDF 给 Python 建 FAISS 索引
    // ================================================================
    /**
     * 把 PDF 文件字节流传给 Python，Python 会：
     *   1. 提取 PDF 文本
     *   2. 语义切分：LLM 在话题切换处插入 [SPLIT] → 按语义边界分割
     *   3. 窗口索引：3 个连续切片拼成一个窗口 → 嵌入向量
     *   4. 存入 FAISS 并 save_local 写磁盘
     *
     * @param fileBytes        PDF 文件的完整字节数组
     * @param originalFilename 原始文件名（如 "机器学习入门.pdf"）
     * @param docId            Java 分配的文档 ID
     * @param modelType        语义切分用哪个模型
     * @return                 true=索引创建成功，false=失败
     */
    public boolean uploadDocument(byte[] fileBytes, String originalFilename, Long docId, String modelType, String docType) {
        String url = aiServiceUrl + "/ai/upload";

        // ---- 1. 设置请求头 ----
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);  // 文件上传用 multipart/form-data

        // ---- 2. 构造请求体 ----
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        // 把字节数组包装成文件资源
        ByteArrayResource resource = new ByteArrayResource(fileBytes) {
            @Override
            public String getFilename() {
                return originalFilename;  // 告诉 Python 文件名是什么
            }
        };
        body.add("file", resource);
        body.add("doc_id", String.valueOf(docId));
        body.add("model_type", modelType);  // 传给 Python 用于语义切分
        body.add("doc_type", docType);      // 文档类型：general 或 structured

        HttpEntity<MultiValueMap<String, Object>> requestEntity = new HttpEntity<>(body, headers);

        // ---- 3. 发送请求 ----
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(url, requestEntity, String.class);
            log.info("Python 侧上传响应: {}", response.getBody());
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            log.error("调用 Python 上传接口失败", e);
            return false;
        }
    }

    // ================================================================
    //  方法2：调 Python 生成学习报告（摘要 + 知识点 + 5 道题）
    // ================================================================
    /**
     * 告诉 Python：请分析 docId 对应的文档，生成摘要和习题。
     * Python 会采样全文切片 → 调大模型 → 返回 JSON。
     * 
     * @param modelType 大模型选择（deepseek 或 tongyi）
     * @param docId     要分析的文档 ID
     * @return          解析后的 AnalysisResponseDTO（含 summary、keyPoints、quizzes）
     */
    public AnalysisResponseDTO analyzeStudy(String modelType, Long docId) {
        String url = aiServiceUrl + "/ai/study/analyze";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);  // 普通表单

        // 表单参数
        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("model_type", modelType);
        body.add("doc_id", String.valueOf(docId));

        HttpEntity<MultiValueMap<String, String>> requestEntity = new HttpEntity<>(body, headers);

        try {
            // postForObject 会自动把 JSON 反序列化成 AnalysisResponseDTO
            return restTemplate.postForObject(url, requestEntity, AnalysisResponseDTO.class);
        } catch (Exception e) {
            log.error("调用 Python 分析接口失败", e);
            throw new RuntimeException("AI 分析服务暂时不可用");
        }
    }

    // ================================================================
    //  方法3：调 Python 做 RAG 智能问答
    // ================================================================
    /**
     * 把用户问题发给 Python，Python 会：
     *   1. 把问题送进 FAISS 做语义检索（找到文档里最相关的切片）
     *   2. 把切片 + 历史对话 + 系统 Prompt 发给大模型
     *   3. 返回 AI 回答 + 引用来源
     *
     * @param question    用户的问题
     * @param historyJson 多轮对话历史（JSON 字符串），null 表示第一轮
     * @param modelType   大模型选择
     * @param docId       查询哪份文档的 FAISS 索引
     * @return            ChatResponseDTO（含 answer 和 sources）
     */
    public ChatResponseDTO askQuestion(String question, String historyJson, String modelType, Long docId) {
        String url = aiServiceUrl + "/ai/study/ask";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("question", question);
        body.add("model_type", modelType);
        body.add("doc_id", String.valueOf(docId));
        if (historyJson != null) {
            body.add("history_json", historyJson);  // 多轮对话记忆
        }

        HttpEntity<MultiValueMap<String, String>> requestEntity = new HttpEntity<>(body, headers);

        try {
            return restTemplate.postForObject(url, requestEntity, ChatResponseDTO.class);
        } catch (Exception e) {
            log.error("调用 Python 问答接口失败", e);
            throw new RuntimeException("AI 问答服务暂时不可用");
        }
    }

    // ================================================================
    //  方法3.1：调 Python 做 RAG 智能问答（SSE 流式）★ 新增
    // ================================================================
    /**
     * 连接 Python /ai/study/ask/stream 的 SSE 端点，
     * 每收到一个 SSE 事件就回调 onEvent。
     *
     * SSE 事件格式：
     *   data: {"type":"token", "content":"每"}
     *   data: {"type":"done", "answer":"完整回答", "sources":[...]}
     *   data: [DONE]
     *
     * @param question    用户问题
     * @param historyJson 多轮对话历史（JSON 字符串），null 表示第一轮
     * @param modelType   大模型选择
     * @param docId       文档 ID
     * @param onEvent     回调：每收到一条 SSE data 就调用，传解析后的 Map
     */
    public void streamAskQuestion(String question, String historyJson, String modelType,
                                   Long docId, Consumer<Map<String, Object>> onEvent) {
        String url = aiServiceUrl + "/ai/study/ask/stream";
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("Accept", "text/event-stream");  // 告诉 Python 我们要 SSE
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(120_000);  // 2 分钟读超时（LLM 可能很慢）

            // ---- 写入表单参数 ----
            StringBuilder postData = new StringBuilder();
            postData.append("doc_id=").append(URLEncoder.encode(String.valueOf(docId), "UTF-8"));
            postData.append("&question=").append(URLEncoder.encode(question, "UTF-8"));
            postData.append("&model_type=").append(URLEncoder.encode(modelType, "UTF-8"));
            if (historyJson != null) {
                postData.append("&history_json=").append(URLEncoder.encode(historyJson, "UTF-8"));
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(postData.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            // ---- 逐行读取 SSE 流 ----
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    // SSE 格式：每一行是 "data: xxxx"
                    if (line.startsWith("data: ")) {
                        String data = line.substring(6);  // 去掉 "data: " 前缀
                        if ("[DONE]".equals(data)) {
                            break;  // 流结束标记
                        }
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> event = objectMapper.readValue(data, Map.class);
                            onEvent.accept(event);
                        } catch (Exception e) {
                            log.warn("SSE 事件解析失败: {}", data, e);
                        }
                    }
                }
            }
            conn.disconnect();
        } catch (Exception e) {
            log.error("流式调用 Python AI 服务失败", e);
            throw new RuntimeException("AI 流式问答服务暂时不可用: " + e.getMessage());
        }
    }

    // ================================================================
    //  方法3.2：调 Python 做跨文档 RAG 问答 ★ 新增
    // ================================================================
    /**
     * 不传 doc_id，传 doc_ids 列表，Python 会：
     *   1. 遍历每个 doc_id → 各自用对应的检索引擎检索（general 语义向量 / structured 关键词融合）
     *   2. 所有结果合并，按分数全局排序，取 top 5
     *   3. 拼成 context 发给大模型
     *
     * @param question  用户问题
     * @param docIds    文档 ID 列表
     * @param modelType 大模型选择
     */
    public ChatResponseDTO askAllDocuments(String question, List<Long> docIds, String modelType) {
        String url = aiServiceUrl + "/ai/study/ask-all";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        String docIdsStr = docIds.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));

        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("question", question);
        body.add("model_type", modelType);
        body.add("doc_ids", docIdsStr);

        HttpEntity<MultiValueMap<String, String>> requestEntity = new HttpEntity<>(body, headers);

        try {
            return restTemplate.postForObject(url, requestEntity, ChatResponseDTO.class);
        } catch (Exception e) {
            log.error("调用 Python 跨文档问答接口失败", e);
            throw new RuntimeException("AI 跨文档问答服务暂时不可用");
        }
    }

    // ================================================================
    //  方法4：发送检索反馈（👍/👎）★ 新增
    // ================================================================
    /**
     * 用户对检索到的条款打分，反馈数据存入 feedback.json，
     * 影响后续关键词检索的排序权重。
     *
     * @param docId      文档 ID
     * @param chunkIndex 切片索引
     * @param isPositive true=👍, false=👎
     */
    public void sendFeedback(Long docId, int chunkIndex, boolean isPositive) {
        String url = aiServiceUrl + "/ai/study/feedback";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("doc_id", String.valueOf(docId));
        body.add("chunk_index", String.valueOf(chunkIndex));
        body.add("is_positive", String.valueOf(isPositive));

        HttpEntity<MultiValueMap<String, String>> requestEntity = new HttpEntity<>(body, headers);

        try {
            restTemplate.postForEntity(url, requestEntity, String.class);
        } catch (Exception e) {
            log.error("发送反馈失败", e);
        }
    }
}
