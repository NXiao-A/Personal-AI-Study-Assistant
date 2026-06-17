"""
=================================================================
study_assistant.py — 学习助手核心业务
=================================================================
负责两个核心功能：
  1. analyze_content — 出题（采样切片 → Prompt → 大模型 → JSON）
  2. ask_question     — 问答（语义检索 → Prompt → 大模型 → 回答+来源）
"""

from app.core.llm_manager import llm_manager        # 拿大模型实例
from app.core.rag_engine import rag_engine           # 拿 FAISS 索引（采样/检索）
from app.prompts.templates import STUDY_ASSISTANT_PROMPT  # 出题 Prompt 模板
import json


class StudyAssistant:
    """
    学习助手业务类。

    两个方法的区别：
      analyze_content : 离线生成（出题），用 sample_chunks 采样全文
      ask_question     : 在线问答，用 query 做语义检索
    """

    # ================================================================
    #  功能1：生成学习报告（摘要 + 知识点 + 5道题）★ 核心出题逻辑
    # ================================================================
    async def analyze_content(self, doc_id: str, model_type: str = "deepseek"):
        """
        根据 doc_id 指定的文档，生成学习报告。

        参数：
          doc_id     : 文档 ID（对应 MySQL t_document 表的主键）
          model_type : "deepseek" 或 "tongyi"

        流程（三步走）：
          ① 从 FAISS 中均匀采样 8 个切片（覆盖全文首/中/尾）
             → 为什么是 8 个？8×600=4800 字，在 LLM 上下文窗口内，又能覆盖足够广的篇幅
          ② 把 8 个切片用 "---" 拼接成一个 context 字符串
          ③ 填充进出题 Prompt 模板，发给大模型
             → 大模型返回 JSON：{"summary": "...", "key_points": [...], "quizzes": [...]}
          ④ 清洗 JSON（去掉 ```json ``` 包裹）后返回

        返回：
          解析后的 Python 字典，例如：
          {
            "summary": "本文主要介绍了...",
            "key_points": ["知识点1", "知识点2", ...],
            "quizzes": [
                {"question": "...", "options": [...], "answer": "A", "analysis": "..."},
                ...
            ]
          }
        """
        # ① 等距采样：从全文中取 8 个代表性切片
        sampled = rag_engine.sample_chunks(doc_id, 8)

        # 如果该 doc_id 的索引不存在（没上传过），返回错误
        if not sampled:
            return {"error": "文档索引不存在，请先上传 PDF"}

        # ② 拼接切片：用 "---" 分隔不同章节
        context = "\n---\n".join(sampled)

        # ③ 填 Prompt + 调大模型
        prompt = STUDY_ASSISTANT_PROMPT.format(context=context)
        llm = llm_manager.get_llm(model_type)
        response = llm.invoke(prompt)

        # ④ 解析大模型返回的 JSON
        try:
            content = response.content
            # 有些模型习惯用 ```json ... ``` 包裹 JSON 输出，需要去掉这个外壳
            if "```json" in content:
                content = content.split("```json")[1].split("```")[0].strip()
            return json.loads(content)
        except Exception as e:
            # 解析失败时返回原始内容，方便排查
            return {
                "error": "解析 AI 返回结果失败",
                "raw_content": response.content
            }

    # ================================================================
    #  功能2：基于文档的内容问答（RAG 模式）
    # ================================================================
    async def ask_question(
        self,
        question: str,
        history: list = None,
        model_type: str = "deepseek",
        doc_id: str = None
    ):
        """
        针对已上传的文档进行智能问答。

        和 analyze_content 的区别：
          - analyze_content 是"离线"的，提前采样好切片，一次性生成报告
          - ask_question 是"在线"的，每次提问都实时做语义检索

        参数：
          question   : 用户的问题
          history    : 多轮对话历史 [{"role":"user","content":"..."}, {"role":"assistant","content":"..."}]
          model_type : 模型选择
          doc_id     : 查询哪个文档的向量库

        流程：
          ① 把问题送进 FAISS 语义检索 → 找到文档里最相关的 2 个切片
          ② 组装消息：
             系统消息 = RAG 问答 Prompt + 检索到的切片
             历史消息 = 之前的对话（多轮记忆）
             用户消息 = 当前问题
          ③ 发给大模型
          ④ 返回：answer（AI 回答）+ sources（引用的原文片段）

        示例：
          ask_question("什么是梯度下降", None, "tongyi", "16")
          → {"answer": "梯度下降是...", "sources": ["切片15前100字...", "切片23前100字..."]}
        """
        # 延迟导入，避免循环依赖
        from app.prompts.templates import RAG_QA_PROMPT

        # ① 语义检索：在指定文档的向量库里找最相关的切片
        docs = rag_engine.query(question, doc_id)

        # 把检索到的切片拼成上下文字符串
        context = "\n---\n".join([doc.page_content for doc in docs])

        # ② 构造多轮对话消息列表
        messages = []

        # 系统消息（告诉 AI：你是基于这些参考资料来回答的）
        system_content = RAG_QA_PROMPT.format(context=context, question=question)
        messages.append({"role": "system", "content": system_content})

        # 附加历史对话（如果有的话），实现上下文记忆
        if history:
            messages.extend(history)

        # 用户当前问题
        messages.append({"role": "user", "content": question})

        # ③ 调大模型
        llm = llm_manager.get_llm(model_type)
        response = llm.invoke(messages)

        # ④ 返回
        sources_detail = []
        for doc in docs:
            source_info = {"content": doc.page_content}
            if "chunk_index" in doc.metadata:
                source_info["chunk_index"] = doc.metadata["chunk_index"]
            if "window_start" in doc.metadata:
                source_info["window_start"] = doc.metadata["window_start"]
                source_info["window_end"] = doc.metadata["window_end"]
            sources_detail.append(source_info)

        return {
            "answer": response.content,
            "sources": sources_detail
        }


    # ================================================================
    #  功能3：跨文档问答 ★ 各文档各取 top3，不跨引擎比分数
    # ================================================================
    async def ask_cross_doc(
        self,
        question: str,
        doc_ids: list,
        model_type: str = "deepseek"
    ):
        """
        不绑定单一文档，同时检索多个文档。

        不对不同引擎的分数做跨引擎比较 —— general 的语义向量分和
        structured 的关键词融合分不在同一个计量体系内，各引擎在自己的文档内
        排序后各自交出 top 3，全部喂给 LLM，让 LLM 自行判断相关性。

        参数：
          question   : 用户问题
          doc_ids    : 文档 ID 列表 ["1", "2", "3"]
          model_type : 模型选择

        流程：
          ① rag_engine.cross_doc_query → 每个 doc 走各自引擎，各取 top 3
          ② 拼接 context（标注来源文档名）
          ③ 发给大模型
        """
        from app.prompts.templates import RAG_QA_PROMPT

        # ① 跨文档联合检索（每个文档各取 top 3）
        docs = rag_engine.cross_doc_query(question, doc_ids, per_doc_top=3)
        if not docs:
            return {
                "answer": "未在知识库中找到相关信息。",
                "sources": []
            }

        # ② 拼接上下文（标注来源）
        context_parts = []
        for doc in docs:
            source_label = doc.metadata.get("doc_name", f"文档#{doc.metadata.get('doc_id','?')}")
            context_parts.append(f"[来源：{source_label}]\n{doc.page_content}")
        context = "\n---\n".join(context_parts)

        # ③ 构造消息 + 调大模型
        messages = []
        system_content = RAG_QA_PROMPT.format(context=context, question=question)
        messages.append({"role": "system", "content": system_content})
        messages.append({"role": "user", "content": question})

        llm = llm_manager.get_llm(model_type)
        response = llm.invoke(messages)

        # ④ 返回
        sources_detail = []
        for doc in docs:
            s = {
                "content": doc.page_content,
                "doc_id": doc.metadata.get("doc_id", ""),
                "doc_name": doc.metadata.get("doc_name", "")
            }
            if "chunk_index" in doc.metadata:
                s["chunk_index"] = doc.metadata["chunk_index"]
            sources_detail.append(s)

        return {
            "answer": response.content,
            "sources": sources_detail
        }


# ===== 全局单例 =====
study_assistant = StudyAssistant()
