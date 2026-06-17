"""
=================================================================
main.py — Python AI 服务的启动入口
=================================================================
整个服务使用 FastAPI 框架，监听 8000 端口。
Java 后端通过 HTTP 调用这里的接口，这里再调用大模型 API。

启动命令：python main.py

接口总览：
  GET  /health            — 健康检查（确认服务活着）
  POST /ai/upload         — 接收 PDF 文件，提取文本，建立 FAISS 向量索引
  POST /ai/study/analyze  — 基于已建索引的文档，让大模型生成摘要+知识点+5道题
  POST /ai/study/ask      — 基于已建索引的文档，RAG 问答（带多轮对话历史）
  POST /ai/study/feedback — 记录检索结果 👍/👎 反馈
  POST /ai/chat           — 纯粹口语，不基于任何文档
"""

import os
import sys

# 把当前目录加到 Python 搜索路径里，保证 from app.xxx 能找到模块
sys.path.append(os.path.dirname(os.path.abspath(__file__)))

from fastapi import FastAPI, UploadFile, File, Form, HTTPException
from fastapi.responses import StreamingResponse    # ★ SSE 流式响应
from app.core.llm_manager import llm_manager        # 大模型工厂（切换 DeepSeek / 通义）
from app.core.pdf_processor import pdf_processor    # PDF 文本提取工具
from app.core.rag_engine import rag_engine          # RAG 核心引擎（切片/向量化/检索）
from app.features.study_assistant import study_assistant  # 学习助手业务逻辑
from app.prompts.templates import RAG_QA_PROMPT     # ★ RAG 问答 Prompt（流式接口用）
import json
import uvicorn

# ===== 创建 FastAPI 实例 =====
# 相当于 Spring Boot 里的 @SpringBootApplication
app = FastAPI(title="Personal AI Kit - Python Service")


# ===== 接口 0：健康检查 =====
@app.get("/health")
async def health_check():
    """
    供 Java 后端或运维检测 Python 服务是否正常启动。
    返回 {"status": "healthy"} 即表示服务可用。
    """
    return {"status": "healthy"}


# ===== 接口 1：PDF 上传 + 建向量索引 =====
@app.post("/ai/upload")
async def upload_document(
    file: UploadFile = File(...),            # 前端传来的 PDF 文件（二进制流）
    doc_id: str = Form(...),                 # Java 分配好的文档 ID，用于给索引命名
    model_type: str = Form("tongyi"),        # 语义切分用哪个模型
    doc_type: str = Form("general")          # 文档类型：general（通用）或 structured（合同/法条）
):
    """
    完整流程：
    ① 校验文件是否为 PDF 格式
    ② 读取文件字节流
    ③ 调用 pdf_processor 提取出纯文本
    ④ 调用 rag_engine.create_index()：
        - 通用文档：语义切分 → 窗口拼接 → 向量化 → FAISS 落盘
        - 结构化文档：段落切分 → 不入窗口 → 每个条款作为检索单元 → FAISS 落盘
    ⑤ 返回切了多少片（切片越多说明文档越长）
    """
    # ① 格式校验
    if not file.filename.endswith('.pdf'):
        raise HTTPException(status_code=400, detail="只支持 PDF 文件")

    # ②③ 读文件 & 提取文本
    content = await file.read()                # 读字节流
    text = pdf_processor.extract_text(content) # PDF → 纯文本

    # 如果 PDF 是图片扫描版或空文件，提取不到文字
    if not text.strip():
        raise HTTPException(status_code=400, detail="无法从 PDF 中提取文字内容")

    # ④ 语义切分 + 窗口索引 + 向量化 + 落盘
    result = rag_engine.create_index(text, doc_id, model_type, doc_type)

    return {
        "message": "PDF 索引创建成功",
        "切片数量": result["chunks"],
        "窗口数量": result["windows"],
        "文档类型": doc_type
    }


# ===== 接口 2：生成学习报告（摘要 + 知识点 + 5 道题）=====
@app.post("/ai/study/analyze")
async def analyze_study(
    doc_id: str = Form(...),                 # 要分析哪份文档
    model_type: str = Form("deepseek")       # deepseek 或 tongyi
):
    """
    流程：
    ① 从 FAISS 索引中均匀采样 8 个代表全文的切片（首/中/尾全覆盖）
    ② 把 8 个切片拼成一段上下文，附上出题 Prompt
    ③ 调用大模型，输出 JSON：summary + key_points + quizzes
    ④ 这个 JSON 由 Java 解析后存入 MySQL
    """
    result = await study_assistant.analyze_content(doc_id, model_type)
    return result


# ===== 接口 3：基于文档的 RAG 智能问答 =====
@app.post("/ai/study/ask")
async def ask_study(
    doc_id: str = Form(...),                 # 对哪份文档提问
    question: str = Form(...),               # 用户的问题
    history_json: str = Form(None),          # 多轮对话历史（JSON 字符串，可选）
    model_type: str = Form("deepseek")       # 大模型选择
):
    """
    流程：
    ① 把用户问题送进 FAISS 向量库做"语义检索"，找到文档里最相关的 2~3 个切片
    ② 把检索到的切片 + 多轮对话历史 + 系统 Prompt 拼成消息
    ③ 发给大模型，得到回答 + 引用来源
    """
    # 解析多轮对话历史（如果有的话）
    history = None
    if history_json:
        try:
            history = json.loads(history_json)
        except:
            pass  # 解析失败就当没有历史

    result = await study_assistant.ask_question(question, history, model_type, doc_id)
    return result


# ===== 接口 4：基于文档的 RAG 智能问答（SSE 流式输出）★ 新增 =====
@app.post("/ai/study/ask/stream")
async def ask_study_stream(
    doc_id: str = Form(...),                 # 对哪份文档提问
    question: str = Form(...),               # 用户的问题
    history_json: str = Form(None),          # 多轮对话历史（JSON 字符串，可选）
    model_type: str = Form("deepseek")       # 大模型选择
):
    """
    和 /ai/study/ask 逻辑完全一样，只是返回方式不同：
      - /ai/study/ask    → 一次性返回完整 JSON（answer + sources）
      - /ai/study/ask/stream → SSE 流式推送 token，前端打字机效果

    SSE 事件格式：
      data: {"type":"token", "content":"每"}
      data: {"type":"token", "content":"个"}
      data: {"type":"token", "content":"字"}
      data: {"type":"done", "sources":[...]}
      data: [DONE]
    """
    # ① 解析多轮对话历史
    history = None
    if history_json:
        try:
            history = json.loads(history_json)
        except:
            pass

    # ② FAISS 语义检索 → 找到最相关的切片拼成上下文
    docs = rag_engine.query(question, doc_id)
    context = "\n---\n".join([doc.page_content for doc in docs])

    # ③ 收集来源信息（供最终 done 事件返回）
    sources_detail = []
    for doc in docs:
        source_info = {"content": doc.page_content}
        if "chunk_index" in doc.metadata:
            source_info["chunk_index"] = doc.metadata["chunk_index"]
        if "window_start" in doc.metadata:
            source_info["window_start"] = doc.metadata["window_start"]
            source_info["window_end"] = doc.metadata["window_end"]
        sources_detail.append(source_info)

    # ④ 组装消息（系统 Prompt + 历史 + 用户问题）
    messages = []
    system_content = RAG_QA_PROMPT.format(context=context, question=question)
    messages.append({"role": "system", "content": system_content})
    if history:
        messages.extend(history)
    messages.append({"role": "user", "content": question})

    # ⑤ 获取 LLM 实例（设置 streaming=True 启用流式调用）
    llm = llm_manager.get_llm(model_type, streaming=True)

    async def generate():
        """异步生成器：逐 token 产出 SSE 事件"""
        try:
            full_answer = ""  # 收集完整回答，最后一条 done 事件里返回（Java 侧需要存库）
            async for chunk in llm.astream(messages):
                if chunk.content:
                    full_answer += chunk.content
                    # SSE 格式：data: {"type":"token","content":"xxxxx"}\n\n
                    # 注意：content 中的 \n 需要转义，否则会破坏 SSE 格式
                    safe_content = chunk.content.replace('\n', '\\n')
                    yield f"data: {json.dumps({'type': 'token', 'content': safe_content})}\n\n"
            # ⑥ 流结束，发送 done 事件（附带完整回答 + 来源切片）
            yield f"data: {json.dumps({'type': 'done', 'answer': full_answer, 'sources': sources_detail}, ensure_ascii=False)}\n\n"
            yield "data: [DONE]\n\n"
        except Exception as e:
            yield f"data: {json.dumps({'type': 'error', 'message': str(e)})}\n\n"

    return StreamingResponse(
        generate(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no"  # 禁用 Nginx 缓冲（如果有反向代理）
        }
    )


# ===== 接口 5：检索结果反馈（👍/👎）=====
@app.post("/ai/study/feedback")
async def study_feedback(
    doc_id: str = Form(...),
    chunk_index: int = Form(...),
    is_positive: bool = Form(...)    # True=👍, False=👎
):
    """
    用户对检索结果打分。
    结构化文档（合同/法条）模式下，前端展示检索到的条款，
    用户点击 👍 或 👎，反馈记录到 feedback.json，
    下次检索时影响该条款的排序权重。
    """
    rag_engine.record_feedback(doc_id, chunk_index, is_positive)
    return {"message": "反馈已记录", "doc_id": doc_id, "chunk_index": chunk_index}


# ===== 接口 3.1：跨文档 RAG 问答 ★ 新增 =====
@app.post("/ai/study/ask-all")
async def ask_all_documents(
    question: str = Form(...),
    doc_ids: str = Form(...),              # 逗号分隔的文档 ID 列表 "1,2,3"
    model_type: str = Form("deepseek")
):
    """
    不绑定单一文档，同时检索多个文档。
    每个文档走自己的检索引擎（general 语义向量 / structured 关键词融合），
    结果合并后全局排序取 top 5，标来源发给大模型。

    返回格式与 /ai/study/ask 一致：{ "answer": "...", "sources": [...] }
    """
    # 解析 doc_ids
    ids = [d.strip() for d in doc_ids.split(",") if d.strip()]
    if not ids:
        raise HTTPException(status_code=400, detail="doc_ids 不能为空")

    result = await study_assistant.ask_cross_doc(question, ids, model_type)
    return result


# ===== 接口 4：纯粹的口语（不基于任何文档）=====
@app.post("/ai/chat")
async def chat(
    message: str = Form(...),
    model_type: str = Form("deepseek")
):
    """
    简单对话，不走 RAG，不查向量库。
    相当于直接和 ChatGPT 聊天。
    """
    llm = llm_manager.get_llm(model_type)
    response = llm.invoke(message)
    return {"response": response.content}


# ===== 启动入口 =====
if __name__ == "__main__":
    # host="0.0.0.0" 允许外部网络访问（Java 在本地另一进程调用）
    # port=8000         Java 的 application.yml 里 ai-service.url 对应 http://localhost:8000
    uvicorn.run(app, host="0.0.0.0", port=8000)
