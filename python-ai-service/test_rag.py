import os
import sys
from dotenv import load_dotenv

# 加载 .env 文件
load_dotenv()

# 将当前目录添加到路径
sys.path.append(os.path.dirname(os.path.abspath(__file__)))

try:
    from app.core.rag_engine import rag_engine
    print("成功导入 rag_engine")
    
    test_text = "这是一段测试文本。个人 AI 智能工具箱是一个非常棒的项目，使用了 Java 和 Python 开发。"
    print("正在尝试创建索引...")
    num_chunks = rag_engine.create_index(test_text)
    print(f"索引创建成功，切片数量: {num_chunks}")
    
    print("正在尝试检索...")
    results = rag_engine.query("项目用了什么语言开发？")
    for i, res in enumerate(results):
        print(f"检索结果 {i+1}: {res.page_content}")
        
    print("RAG 引擎测试通过！")
except Exception as e:
    print(f"RAG 引擎测试失败: {str(e)}")
    import traceback
    traceback.print_exc()
