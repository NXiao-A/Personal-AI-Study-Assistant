"""
=================================================================
rag_engine.py — RAG 检索增强生成的核心引擎
=================================================================
整个项目最重要的模块，核心设计：

  ★ 语义切分 — 让大模型按话题/主题边界切分文本，不再是死板的 600 字一刀切
  ★ 窗口索引 — 3 个连续切片拼接成一个"窗口"，以窗口为单位建向量
  ★ 窗口检索 — 问答时匹配最优窗口，返回 3 个连续切片给大模型（上下文天然连贯）

为什么用"窗口"而不是"单一切片"？
  单一切片（600 字）上下文太短，答案可能在相邻切片里。
  窗口 = 3 个连续切片 ≈ 1500~2500 字，语义连贯，回答质量更高。

完整流程：
┌─────────────────────────────────────────────────────────────┐
│  create_index("全文内容", "16", "tongyi")                    │
│    │                                                         │
│    ├─ ① 语义切分：LLM 在话题切换处插入 [SPLIT]               │
│    │   → ["切片1:引言", "切片2:第一章A段", "切片3:第一章B段"]│
│    │                                                         │
│    ├─ ② 窗口拼接：每个窗口 = 3 个连续切片                    │
│    │   → 窗口0 = "(切片0+切片1+切片2)"                       │
│    │   → 窗口1 = "(切片1+切片2+切片3)"                       │
│    │                                                         │
│    ├─ ③ 向量化：每个窗口转成 1536 维向量 → 存入 FAISS        │
│    └─ ④ save_local → 写入磁盘 rag/16/                        │
│              ├─ index.faiss       ← 窗口向量数据              │
│              ├─ index.pkl         ← 元数据                    │
│              ├─ full_text.txt     ← 原文备份                  │
│              └─ chunks.json       ← 切片列表                  │
│                                                               │
│  query("梯度下降是什么", "16")                                │
│    └─ FAISS 语义搜索 → 最优窗口（含 3 个连续切片）           │
└─────────────────────────────────────────────────────────────┘
"""

import os
import json
import re
from pathlib import Path
from langchain_community.vectorstores import FAISS
from langchain_community.embeddings import DashScopeEmbeddings
from langchain_core.documents import Document
from typing import List, Dict

# RAG 索引持久化目录
# 优先从环境变量 RAG_DIR 读取，未设置则使用项目下的 rag/ 目录
RAG_DIR = Path(os.getenv("RAG_DIR", str(Path(__file__).resolve().parent.parent.parent / "rag")))

# 窗口大小：检索时返回多少个连续切片（3 = 上下文最平衡）
WINDOW_SIZE = 3

# 语义切分时，每批发给 LLM 的文本长度上限（避免超 LLM 上下文窗口）
CHUNK_BATCH_SIZE = 3000


class RAGEngine:
    """
    RAG 引擎核心类。

    与传统 RAG 的区别：
    ┌──────────────────┬─────────────────────┬─────────────────────┐
    │                  │     固定字切分       │   语义切分+窗口     │
    ├──────────────────┼─────────────────────┼─────────────────────┤
    │ 切分方式         │ RecursiveCharacter  │ LLM 判断话题边界    │
    │                  │ chunk_size=600      │ 每个切片语义完整    │
    ├──────────────────┼─────────────────────┼─────────────────────┤
    │ 索引粒度         │ 单个切片嵌入        │ 窗口(3切片)嵌入     │
    ├──────────────────┼─────────────────────┼─────────────────────┤
    │ 检索返回         │ 1 个 600 字片段     │ 3 个连续切片 ~1800字│
    ├──────────────────┼─────────────────────┼─────────────────────┤
    │ 上下文连贯性     │ 可能断句            │ 天然连贯            │
    └──────────────────┴─────────────────────┴─────────────────────┘
    """

    def __init__(self):
        # ---- Embedding 模型：把文字变成向量 ----
        self.embeddings = DashScopeEmbeddings(
            dashscope_api_key=os.getenv("TONGYI_API_KEY"),
            model="text-embedding-v1"
        )

        # ---- 内存缓存 ----
        self._stores: Dict[str, FAISS] = {}

        # ---- 反馈内存缓存：{doc_id: {chunk_index: {"up": N, "down": M}}} ----
        self._feedback: Dict[str, Dict[int, Dict[str, int]]] = {}

    # ================================================================
    #  方法1：建立索引 — 上传 PDF 后调用 ★ 核心改造
    # ================================================================
    def create_index(self, text: str, doc_id: str, model_type: str = "tongyi",
                     doc_type: str = "general"):
        """
        为一份文档建立完整的 RAG 索引。

        新增 ★ 按 doc_type 分流切分策略：
          - "structured"（合同/法条）：按段落/空行切分，不调 LLM，条款即切片
          - "general"（通用文档）：LLM 语义切分 + 窗口索引（原有逻辑）

        参数：
          text       : PDF 提取的完整纯文本
          doc_id     : 文档唯一 ID
          model_type : 语义切分用哪个模型（默认 tongyi，仅 general 模式使用）
          doc_type   : "general"（通用）或 "structured"（合同/法条）

        返回：切片数量和窗口数量
        """
        # ① 清洗空白行
        clean_text = "\n".join([line.strip() for line in text.split("\n") if line.strip()])

        # ====== 结构化文档：段落切分 ======
        if doc_type == "structured":
            chunks = self._paragraph_chunk(clean_text)
            # 结构化不建窗口，每个条款直接作为检索单元存入 FAISS（备用）
            chunk_docs = [Document(page_content=c, metadata={"chunk_index": i})
                          for i, c in enumerate(chunks)]
            if not chunk_docs:
                return {"chunks": 0, "windows": 0, "doc_type": doc_type}

            vector_store = FAISS.from_documents(chunk_docs, self.embeddings)

            index_dir = RAG_DIR / str(doc_id)
            index_dir.mkdir(parents=True, exist_ok=True)
            vector_store.save_local(str(index_dir))

            # 保存切片列表和文档类型
            chunks_path = index_dir / "chunks.json"
            chunks_path.write_text(
                json.dumps({"doc_type": doc_type, "chunks": chunks}, ensure_ascii=False, indent=2),
                encoding="utf-8"
            )
            text_path = index_dir / "full_text.txt"
            text_path.write_text(clean_text, encoding="utf-8")

            self._stores[str(doc_id)] = vector_store
            return {"chunks": len(chunks), "windows": len(chunks), "doc_type": doc_type}

        # ====== 通用文档：语义切分 + 窗口索引（原有逻辑）======
        # ② 语义切分 ★
        chunks = self._semantic_chunk(clean_text, model_type)

        # ③ 窗口拼接：WINDOW_SIZE 个连续切片作为一个窗口
        window_docs = self._build_windows(chunks)

        if not window_docs:
            return {"chunks": 0, "windows": 0, "doc_type": doc_type}

        # ④ 向量化 + 存入 FAISS（每个窗口的拼接文本 → 一个向量）
        vector_store = FAISS.from_documents(window_docs, self.embeddings)

        # ⑤ 磁盘持久化
        index_dir = RAG_DIR / str(doc_id)
        index_dir.mkdir(parents=True, exist_ok=True)
        vector_store.save_local(str(index_dir))          # FAISS 索引文件

        # 保存切片列表（JSON），供 sample_chunks 等方法使用
        chunks_path = index_dir / "chunks.json"
        chunks_path.write_text(
            json.dumps({"doc_type": doc_type, "chunks": chunks}, ensure_ascii=False, indent=2),
            encoding="utf-8"
        )

        # 全文备份
        text_path = index_dir / "full_text.txt"
        text_path.write_text(clean_text, encoding="utf-8")

        # ⑥ 加入内存缓存
        self._stores[str(doc_id)] = vector_store

        return {"chunks": len(chunks), "windows": len(window_docs), "doc_type": doc_type}

    # ================================================================
    #  方法2：语义检索 + 关键词兜底 — 问答时调用
    # ================================================================
    def query(self, question: str, doc_id: str, k: int = 1) -> List[Document]:
        """
        混合检索：根据文档类型分流检索策略。

        - 结构化文档（合同/法条）→ 关键词匹配 + 密度排序 + 反馈加权
        - 通用文档 → FAISS 语义相似度 + 关键词兜底（原有逻辑）

        参数：
          question : 用户问题
          doc_id   : 文档 ID
          k        : 返回几个窗口（默认 1）

        返回：
          最优窗口的 Document 列表
        """
        doc_type = self._get_doc_type(str(doc_id))

        # ====== 结构化文档：关键词检索 ======
        if doc_type == "structured":
            return self._keyword_query(question, doc_id, top_k=3)

        # ====== 通用文档：原有混合检索逻辑 ======
        return self._semantic_hybrid_query(question, doc_id, k)

    # ================================================================
    #  方法：跨文档联合检索 ★ 各文档各取 top3，不跨引擎比较
    # ================================================================
    def cross_doc_query(self, question: str, doc_ids: List[str], per_doc_top: int = 3) -> List[Document]:
        """
        每个文档独立调用自己的检索引擎，各自取 top N，全部喂给 LLM。

        不对不同引擎的分数做跨引擎比较 —— general 的语义向量分数和
        structured 的关键词融合分数不在同一个计量体系内，强行比较无意义。

        策略：各自用最优策略在自己的文档内排序，各交 top N 给 LLM 自行判断。

        参数：
          question     : 用户问题
          doc_ids      : 文档 ID 列表
          per_doc_top  : 每个文档取几条（默认 3）

        返回：
          所有文档的结果拼接列表，每条的 metadata 含 "doc_id"
        """
        all_results = []
        for doc_id in doc_ids:
            # 各自走自己的检索引擎
            results = self.query(question, doc_id)
            if not results:
                continue

            # 每个文档只取前 per_doc_top 条（引擎内部已经排序好了）
            for doc in results[:per_doc_top]:
                doc.metadata["doc_id"] = doc_id
                doc.metadata["doc_name"] = self._get_doc_name(doc_id)
                all_results.append(doc)

        return all_results

    # ================================================================
    #  内部方法：列出所有已建索引的文档 ID ★ 新增
    # ================================================================
    def list_doc_ids(self) -> List[str]:
        """扫描 RAG_DIR 下所有含 FAISS 索引的子目录，返回 doc_id 列表"""
        if not RAG_DIR.exists():
            return []
        return sorted([
            d.name for d in RAG_DIR.iterdir()
            if d.is_dir() and (d / "index.faiss").exists()
        ])

    # ================================================================
    #  内部方法：拿文档名（从 full_text.txt 文件名推测，或直接用 doc_id）
    # ================================================================
    def _get_doc_name(self, doc_id: str) -> str:
        """尝试从 chunks.json 或 full_text.txt 拿文件名"""
        doc_dir = RAG_DIR / doc_id
        # chunks.json 里没有文件名，先返回 doc_id 占位
        # Java 侧传入 docIds 时会把文件名也带过来，但这里简化处理
        return f"文档#{doc_id}"

    # ================================================================
    #  方法：通用文档混合检索（原有逻辑）
    # ================================================================
    def _semantic_hybrid_query(self, question: str, doc_id: str, k: int = 1) -> List[Document]:
        store = self._get_store(str(doc_id))
        if not store:
            return []

        # ① 语义检索（带分数）
        semantic_with_scores = store.similarity_search_with_score(question, k=max(k, 3))
        semantic_results = []
        l2_scores = []
        for doc, l2_score in semantic_with_scores:
            semantic_results.append(doc)
            l2_scores.append(l2_score)
            print(f"[DEBUG] 语义检索 L2距离={l2_score:.2f}")

        # 判断向量相似度是否"还行"：看 top1 和 top2 的差距
        # 如果 top1 和 top2 距离差不多 → 向量分不出哪个更好 → 需要关键词
        if len(l2_scores) >= 2:
            top1, top2 = l2_scores[0], l2_scores[1]
            gap = top2 - top1
            gap_ratio = gap / top1 if top1 > 0 else 0
            # top2 比 top1 远 5% 以上 → 向量有把握，不用关键词
            need_keyword = gap_ratio < 0.05
            print(f"[DEBUG] top1={top1:.2f} top2={top2:.2f} 差距={gap:.2f} gap比率={gap_ratio:.4f} 需要兜底={need_keyword}")
        else:
            need_keyword = False

        # ② 只有语义信号弱时才跑关键词兜底
        if not need_keyword:
            print(f"[DEBUG] 向量相似度足够，只用语义结果")
            return semantic_results[:k]

        keywords = self._extract_keywords(question)
        print(f"[DEBUG] 问题: {question}")
        print(f"[DEBUG] 提取到关键词: {keywords}")

        if not keywords:
            print(f"[DEBUG] 无关键词，只用语义检索结果")
            return semantic_results

        all_windows = self.get_all_windows(doc_id)
        print(f"[DEBUG] 总窗口数: {len(all_windows)}")
        keyword_hits = []
        for w in all_windows:
            if any(kw in w.page_content for kw in keywords):
                keyword_hits.append(w)
                print(f"[DEBUG] 关键词命中窗口: {w.page_content[:80]}...")

        # ③ 合并去重：关键词命中全返回 + 语义结果兜底，保证不丢信息
        seen = set()
        merged = []
        # 先放所有关键词命中的窗口
        for doc in keyword_hits:
            fingerprint = doc.page_content[:50]
            if fingerprint not in seen:
                seen.add(fingerprint)
                merged.append(doc)
        # 再放语义结果（去重）
        for doc in semantic_results:
            fingerprint = doc.page_content[:50]
            if fingerprint not in seen:
                seen.add(fingerprint)
                merged.append(doc)

        print(f"[DEBUG] 关键词命中数: {len(keyword_hits)}, 语义结果数: {len(semantic_results)}, 合并后返回的窗口数量（窗口之间去重了）: {len(merged)}")
        return merged

    # ================================================================
    #  内部方法：提取关键词 — 简单分词，取出有意义的 2~4 字词组
    # ================================================================
    @staticmethod
    def _extract_keywords(question: str) -> List[str]:
        """
        用 LLM 从用户问题中提取检索关键词（名词、术语、短语）。
        LLM 能理解语义："智能客服对接的是什么大模型" → ["智能客服", "大模型"]
        "怎么防止超卖" → ["防止超卖"]

        如果 LLM 调用失败，回退到滑动窗口兜底。
        """
        try:
            from app.core.llm_manager import llm_manager
            from app.prompts.templates import KEYWORD_EXTRACT_PROMPT

            # 关键词提取用轻量模型，temperature=0 保证稳定
            llm = llm_manager.get_llm("deepseek", temperature=0)
            prompt = KEYWORD_EXTRACT_PROMPT.format(question=question)
            response = llm.invoke(prompt)
            raw = response.content.strip()
            print(f"[DEBUG] LLM关键词提取成功，原始输出: {raw}")

            # 按逗号或顿号拆分，去空白
            keywords = [w.strip() for w in raw.replace('，', ',').replace('、', ',').split(',')]
            keywords = [w for w in keywords if w and len(w) >= 2]
            if keywords:
                print(f"[DEBUG] LLM提取最终关键词: {keywords}")
                return keywords
        except Exception as e:
            print(f"[DEBUG] LLM关键词提取失败: {e}，回退到滑动窗口")

        # ==== 兜底：滑动窗口（中文无空格分词）====
        stop_words = {'是什么', '怎么', '为什么', '的', '吗', '呢', '了', '在', '是',
                      '用', '什么', '哪个', '哪些', '对接', '项目', '对', '或', '和'}
        seen = set()
        keywords = []
        for win_size in [4, 3, 2]:
            for i in range(len(question) - win_size + 1):
                w = question[i:i + win_size]
                if w in seen:
                    continue
                seen.add(w)
                if w not in stop_words and not w.isspace():
                    keywords.append(w)
        return keywords

    # ================================================================
    #  方法3：读取全文
    # ================================================================
    def get_full_text(self, doc_id: str) -> str:
        text_path = RAG_DIR / str(doc_id) / "full_text.txt"
        if not text_path.exists():
            return ""
        return text_path.read_text(encoding="utf-8")

    # ================================================================
    #  方法4：获取所有窗口 — 出题采样用
    # ================================================================
    def get_all_windows(self, doc_id: str) -> List[Document]:
        """
        获取该文档所有窗口 Document。
        每个 Document 的 page_content 是 3 个连续切片的拼接文本。
        """
        store = self._get_store(str(doc_id))
        if not store:
            return []
        return list(store.docstore._dict.values())

    # ================================================================
    #  方法5：均匀采样窗口 — 出题时用 ★
    # ================================================================
    def sample_chunks(self, doc_id: str, max_chunks: int = 20) -> List[str]:
        """
        从全文所有窗口中均匀采样，保证首/中/尾都有代表。
        每个采样单元是一个窗口（3 个连续切片拼接的文本）。

        采样逻辑：
          总窗口数 N，需要采 max_chunks 个 → 步长 = N / max_chunks
          每隔 step 个取一个窗口

        参数：
          doc_id     : 文档 ID
          max_chunks : 最多采样几个窗口（默认 20）

        返回：
          窗口拼接文本字符串列表
        """
        windows = self.get_all_windows(doc_id)
        if not windows:
            return []

        total = len(windows)
        if total <= max_chunks:
            return [w.page_content for w in windows]

        step = max(total // max_chunks, 1)
        sampled = []
        for i in range(0, total, step):
            sampled.append(windows[i].page_content)
            if len(sampled) >= max_chunks:
                break
        return sampled

    # ================================================================
    #  内部方法1：语义切分 — 调 LLM 在话题切换处插入 [SPLIT]
    # ================================================================
    def _semantic_chunk(self, text: str, model_type: str) -> List[str]:
        """
        让大模型读取全文，在话题/主题切换处插入 [SPLIT] 标记，
        然后按 [SPLIT] 分割得到语义完整的切片。

        为什么分批处理？
          长篇文档（50K+ 字）不能一次全喂给 LLM，
          需要按 ~3000 字一批分段调用，结果拼接后统一分割。

        流程：
          ① 把全文按段落拆开，分组打包成 ~3000 字一批
          ② 每批发给 LLM（带 SEMANTIC_CHUNK_PROMPT）
          ③ LLM 在话题切换处插入 [SPLIT]，返回带标记的文本
          ④ 所有批次的返回拼接起来
          ⑤ 按 [SPLIT] 分割得到语义切片
          ⑥ 过滤掉空切片和过短切片

        参数：
          text       : 清洗后的完整文本
          model_type : 用哪个模型做切分

        返回：
          语义切分后的切片列表，如 ["切片1内容", "切片2内容", ...]
        """
        from app.core.llm_manager import llm_manager
        from app.prompts.templates import SEMANTIC_CHUNK_PROMPT

        llm = llm_manager.get_llm(model_type, temperature=0)  # temperature=0：严谨切分

        # ① 按段落分割，再按字数分组打包
        paragraphs = text.split("\n")
        batches = self._pack_paragraphs(paragraphs, CHUNK_BATCH_SIZE)

        # ②③ 逐批发给 LLM，收集带 [SPLIT] 标记的文本
        marked_texts = []
        for i, batch_text in enumerate(batches):
            prompt = SEMANTIC_CHUNK_PROMPT.format(text_segment=batch_text)
            response = llm.invoke(prompt)
            marked_texts.append(response.content.strip())

        # ④ 拼接所有批次的结果
        merged_text = "\n".join(marked_texts)

        # ⑤ 按 [SPLIT] 分割
        raw_chunks = merged_text.split("[SPLIT]")

        # ⑥ 过滤：去掉空白和过短（<20 字）的片段
        chunks = []
        for chunk in raw_chunks:
            cleaned = chunk.strip()
            # 去掉多余的换行符和空白
            cleaned = re.sub(r'\n{3,}', '\n\n', cleaned)
            if len(cleaned) >= 20:
                chunks.append(cleaned)

        return chunks

    # ================================================================
    #  内部方法2：段落打包 — 把段落列表按字数分组
    # ================================================================
    def _pack_paragraphs(self, paragraphs: List[str], max_chars: int) -> List[str]:
        """
        把段落列表打包成若干批，每批不超过 max_chars 字。
        保证每批在段落边界处截断（不会在一段中间断开）。

        示例：
          paragraphs = ["段1(500字)", "段2(800字)", "段3(1500字)", "段4(1200字)"]
          max_chars = 3000

          结果：
            batch1 = "段1\n段2\n段3"     (500+800+1500=2800 ≤ 3000)
            batch2 = "段4"               (1200 ≤ 3000)
        """
        batches = []
        current_batch = []
        current_len = 0

        for para in paragraphs:
            para_len = len(para)
            # 如果加上当前段就超了，先把当前批次存起来
            if current_len + para_len > max_chars and current_batch:
                batches.append("\n".join(current_batch))
                current_batch = []
                current_len = 0

            current_batch.append(para)
            current_len += para_len

        # 最后一批
        if current_batch:
            batches.append("\n".join(current_batch))

        return batches

    # ================================================================
    #  内部方法3：窗口拼接 — WINDOW_SIZE 个连续切片拼成一个 Document
    # ================================================================
    def _build_windows(self, chunks: List[str]) -> List[Document]:
        """
        把切片列表转成滑动窗口，每个窗口是一个 Document。
        窗口内容 = WINDOW_SIZE 个连续切片拼接，元数据记录窗口范围。

        示例（WINDOW_SIZE=3，5 个切片）：
          切片: [A, B, C, D, E]
          窗口0: Document("A\n\nB\n\nC", metadata={start:0, end:2})
          窗口1: Document("B\n\nC\n\nD", metadata={start:1, end:3})
          窗口2: Document("C\n\nD\n\nE", metadata={start:2, end:4})

        如果切片数不足 WINDOW_SIZE，返回一个包含所有切片的窗口。

        参数：
          chunks : 语义切分后的切片列表

        返回：
          Document 列表，每个 Document 给 FAISS 做向量化和检索
        """
        if not chunks:
            return []

        # 切片太少的情况下，有多少用多少
        actual_window_size = min(WINDOW_SIZE, len(chunks))

        window_docs = []
        for i in range(len(chunks) - actual_window_size + 1):
            # 取连续 actual_window_size 个切片，用两个换行分隔
            window_text = "\n\n".join(chunks[i:i + actual_window_size])
            window_docs.append(Document(
                page_content=window_text,
                metadata={
                    "window_start": i,                      # 起始切片索引
                    "window_end": i + actual_window_size - 1  # 结束切片索引
                }
            ))

        return window_docs

    # ================================================================
    #  内部方法4：段落切分（结构化文档专用）★ 新增
    # ================================================================
    @staticmethod
    def _paragraph_chunk(text: str) -> List[str]:
        """
        按段落/条款边界切分，用于合同、法条等结构化文档。
        不调 LLM，速度快，条款即切片。

        切分规则（优先级从高到低）：
          ① 检测"第X条/章/节/款"模式，在每个编号处断开（适配中国法律文本）
          ② 按双换行（空行）拆
          ③ 如果拆出来的段落过长（> 800 字），按单换行再拆
          ④ 过滤过短片段（< 10 字，如单独的标号）

        参数：
          text : 清洗后的完整文本

        返回：
          切片列表，每个切片是一个条款/段落
        """
        # ① 检测法条编号模式，在"第X条"前断开
        # 匹配：第六十九条、第69条、第二章、第一节 等
        article_pattern = r'(?=(?:^|\n)\s*(?:第[一二三四五六七八九十百千\d]+[条章节款]))'
        if re.search(r'第[一二三四五六七八九十百千\d]+[条章节款]', text):
            segments = re.split(article_pattern, text)
            segments = [s.strip() for s in segments if s.strip()]
        else:
            segments = [text]

        chunks = []
        for seg in segments:
            # ② 按空行拆分
            raw_paragraphs = re.split(r'\n\s*\n', seg)
            for para in raw_paragraphs:
                para = para.strip()
                if not para:
                    continue

                # ③ 段落太长就按单换行拆
                if len(para) > 800:
                    lines = para.split('\n')
                    sub_chunks = []
                    current = ""
                    for line in lines:
                        line = line.strip()
                        if not line:
                            continue
                        if len(current) + len(line) > 600 and current:
                            sub_chunks.append(current)
                            current = line
                        else:
                            current = (current + "\n" + line).strip() if current else line
                    if current:
                        sub_chunks.append(current)
                    chunks.extend(sub_chunks)
                else:
                    chunks.append(para)

        # ④ 过滤过短片段
        return [c for c in chunks if len(c) >= 10]

    # ================================================================
    #  内部方法5：关键词检索（结构化文档专用）★ 新增
    # ================================================================
    def _keyword_query(self, question: str, doc_id: str, top_k: int = 3) -> List[Document]:
        """
        关键词 + 向量相似度加权融合检索。

        两条腿同时算分：
          - 关键词密度分（50%）：精确匹配，条款命中越多、越短，分越高
          - 向量相似度分（50%）：语义兜底，单关键词但语义高度相关的条款不被埋没
          - 反馈权重叠加

        为什么用融合而非切换？
          法律条文场景，用户可能用"人大代表的刑事豁免权"来问第七十四条，
          但条款里写的是"不受逮捕或者刑事审判"，关键词只命中"刑事"一个词。
          纯关键词密度排可能进不了 Top 3，向量相似度能把它抬上来。

        参数：
          question : 用户问题
          doc_id   : 文档 ID
          top_k    : 返回几条（默认 3）

        返回：
          命中条款的 Document 列表
        """
        chunks = self._get_chunks_list(doc_id)
        if not chunks:
            print(f"[DEBUG][融合检索] 无切片数据")
            return []

        # ① 关键词提取
        keywords = self._extract_keywords(question)
        print(f"[DEBUG][融合检索] 问题: {question}")
        print(f"[DEBUG][融合检索] 关键词: {keywords}")

        # ② FAISS 向量相似度检索（取 top 10 用于加权）
        vector_scores: Dict[int, float] = {}
        store = self._get_store(str(doc_id))
        if store:
            semantic_with_scores = store.similarity_search_with_score(question, k=min(len(chunks), 10))
            # 标准化：L2 距离越小越好 → 转换为 0~1 的相似度分
            l2_values = [s[1] for s in semantic_with_scores]
            max_l2 = max(l2_values) if l2_values else 1
            for doc, l2 in semantic_with_scores:
                chunk_idx = doc.metadata.get("chunk_index", -1)
                if chunk_idx >= 0:
                    # L2 距离越小分数越高（归一化到 0~1）
                    vector_scores[chunk_idx] = 1.0 - (l2 / (max_l2 * 1.5))

        # ③ 计算每条切片的综合得分
        self._load_feedback(doc_id)
        scored = []
        for idx, chunk_text in enumerate(chunks):
            # 关键词密度分（0~1 区间）
            hit_count = sum(1 for kw in keywords if kw in chunk_text)
            density = hit_count / max(len(chunk_text), 1)
            keyword_score = min(density * hit_count * 100, 1.0)

            # 向量相似度分（0~1 区间）
            vec_score = vector_scores.get(idx, 0.0)

            # ⑤ 反馈权重
            fb = self._feedback.get(doc_id, {}).get(idx, {"up": 0, "down": 0})
            fb_weight = (fb["up"] * 0.1) - (fb["down"] * 0.2)

            # 加权融合：关键词 50% + 向量 50%
            final_score = keyword_score * 0.5 + vec_score * 0.5 + fb_weight

            # 零相关条款直接跳过（既没命中关键词也没向量信号）
            if hit_count == 0 and vec_score == 0:
                continue

            scored.append((idx, chunk_text, final_score, hit_count, keyword_score, vec_score))
            print(f"[DEBUG][融合检索] 条款#{idx} kw命中{hit_count}/{len(keywords)}个 kw分={keyword_score:.3f} vec分={vec_score:.3f} fb=↑{fb['up']}↓{fb['down']} 总分={final_score:.3f} | {chunk_text[:60]}...")

        # ④ 按总分降序，取 Top-K
        scored.sort(key=lambda x: x[2], reverse=True)
        top = scored[:top_k]

        return [Document(
            page_content=text,
            metadata={"chunk_index": idx, "hit_count": hit_count, "score": final_score}
        ) for idx, text, final_score, hit_count, kw_score, vec_score in top]

    # ================================================================
    #  公开方法：记录用户反馈 ★ 新增
    # ================================================================
    def record_feedback(self, doc_id: str, chunk_index: int, is_positive: bool):
        """
        记录用户对检索结果的 👍/👎 反馈。

        参数：
          doc_id       : 文档 ID
          chunk_index  : 切片索引
          is_positive  : True=👍, False=👎
        """
        self._load_feedback(doc_id)
        if doc_id not in self._feedback:
            self._feedback[doc_id] = {}
        if chunk_index not in self._feedback[doc_id]:
            self._feedback[doc_id][chunk_index] = {"up": 0, "down": 0}

        if is_positive:
            self._feedback[doc_id][chunk_index]["up"] += 1
        else:
            self._feedback[doc_id][chunk_index]["down"] += 1

        self._save_feedback(doc_id)
        fb = self._feedback[doc_id][chunk_index]
        print(f"[DEBUG][反馈] 切片#{chunk_index} 👍{fb['up']} 👎{fb['down']}")

    # ================================================================
    #  内部方法：获取文档类型
    # ================================================================
    def _get_doc_type(self, doc_id: str) -> str:
        """从 chunks.json 读取文档类型，默认 general"""
        chunks_path = RAG_DIR / doc_id / "chunks.json"
        if not chunks_path.exists():
            return "general"
        try:
            data = json.loads(chunks_path.read_text(encoding="utf-8"))
            return data.get("doc_type", "general")
        except Exception:
            return "general"

    # ================================================================
    #  内部方法：获取切片列表
    # ================================================================
    def _get_chunks_list(self, doc_id: str) -> List[str]:
        """从 chunks.json 读取切片列表"""
        chunks_path = RAG_DIR / doc_id / "chunks.json"
        if not chunks_path.exists():
            return []
        try:
            data = json.loads(chunks_path.read_text(encoding="utf-8"))
            return data.get("chunks", [])
        except Exception:
            return []

    # ================================================================
    #  内部方法：加载反馈数据
    # ================================================================
    def _load_feedback(self, doc_id: str):
        if doc_id in self._feedback:
            return
        fb_path = RAG_DIR / doc_id / "feedback.json"
        if fb_path.exists():
            try:
                # JSON key 是字符串，需要转回 int
                raw = json.loads(fb_path.read_text(encoding="utf-8"))
                self._feedback[doc_id] = {int(k): v for k, v in raw.items()}
            except Exception:
                self._feedback[doc_id] = {}
        else:
            self._feedback[doc_id] = {}

    # ================================================================
    #  内部方法：保存反馈数据
    # ================================================================
    def _save_feedback(self, doc_id: str):
        fb_path = RAG_DIR / doc_id / "feedback.json"
        fb_path.write_text(
            json.dumps(self._feedback.get(doc_id, {}), ensure_ascii=False, indent=2),
            encoding="utf-8"
        )

    # ================================================================
    #  内部方法4：加载 FAISS 实例（带内存缓存）
    # ================================================================
    def _get_store(self, doc_id: str):
        """
        获取指定文档的 FAISS 向量库实例。
        优先级：内存缓存 → 磁盘加载 → None（不存在）
        """
        if doc_id in self._stores:
            return self._stores[doc_id]

        index_dir = RAG_DIR / doc_id
        if not index_dir.exists():
            return None

        store = FAISS.load_local(
            str(index_dir),
            self.embeddings,
            allow_dangerous_deserialization=True
        )
        self._stores[doc_id] = store
        return store


# ===== 全局单例 =====
rag_engine = RAGEngine()
