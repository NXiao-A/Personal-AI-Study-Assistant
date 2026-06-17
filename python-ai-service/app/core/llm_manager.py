"""
=================================================================
llm_manager.py — 大模型工厂
=================================================================
负责创建和切换不同的大模型实例（DeepSeek / 通义千问）。
调用方只需要传一个字符串 "deepseek" 或 "tongyi"，不用关心底层 API 细节。

两种模型都兼容 OpenAI 的调用格式（ChatOpenAI 类），只是：
  - base_url 不一样（deepseek 的服务器 vs 阿里的服务器）
  - api_key 不一样（各自的密钥）
  - model 名字不一样（deepseek-chat vs qwen-plus）
"""

import os
from langchain_openai import ChatOpenAI    # LangChain 封装的 OpenAI 兼容客户端
from dotenv import load_dotenv

# 加载项目根目录 .env 文件里的环境变量（API_KEY 等）
# .env 文件内容示例：
#   DEEPSEEK_API_KEY=sk-xxxxxxxx
#   TONGYI_API_KEY=sk-xxxxxxxx
load_dotenv()


class LLMManager:
    """
    大模型工厂。

    为什么用工厂模式？
      - 业务代码只需要调 llm_manager.get_llm("deepseek")
      - 将来换模型、加模型只改这一个文件
      - 不想让 analyze_content 里写死 API 地址和 Key
    """

    @staticmethod
    def get_llm(model_type: str = "deepseek", temperature: float = 0.7, streaming: bool = False):
        """
        根据模型名称返回对应的 LLM 实例。

        参数：
          model_type  : "deepseek" 或 "tongyi"
          temperature : 0~1，控制创造性。
                        0 = 严谨但枯燥（适合出题/解析）
                        1 = 创意但可能跑偏（适合闲聊）
          streaming   : True=流式输出（SSE 打字机效果），False=一次性返回

        返回：
          ChatOpenAI 实例，可以 .invoke(prompt) 或 .astream(messages) 调用
        """
        if model_type == "deepseek":
            # DeepSeek（深度求索）
            # 优点：便宜，中文效果好，支持超长上下文
            return ChatOpenAI(
                model='deepseek-chat',                            # 模型名
                openai_api_key=os.getenv("DEEPSEEK_API_KEY"),     # 从 .env 读 Key
                openai_api_base='https://api.deepseek.com/v1',    # DeepSeek 服务器
                temperature=temperature,
                streaming=streaming                               # ★ 流式开关
            )

        elif model_type == "tongyi":
            # 阿里通义千问
            # 优点：阿里云生态，Embedding 也用阿里的，同源契合好
            return ChatOpenAI(
                model='qwen-plus',                                           # Plus 版，平衡性能和价格
                openai_api_key=os.getenv("TONGYI_API_KEY"),                  # 从 .env 读 Key
                openai_api_base='https://dashscope.aliyuncs.com/compatible-mode/v1',  # 阿里兼容接口
                temperature=temperature,
                streaming=streaming                                          # ★ 流式开关
            )

        else:
            raise ValueError(f"暂不支持的模型类型: {model_type}")


# ===== 全局单例 =====
llm_manager = LLMManager()
