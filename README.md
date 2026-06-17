# Personal AI Kit

一个面向学习场景的多模块 AI 项目，支持 PDF 上传、RAG 问答、学习报告生成、跨文档检索，以及通过网关做统一转发、限流和 IP 白名单控制。

## 项目结构

```text
personal_ai_kit/
|-- frontend/             静态前端页面
|-- gateway/              Spring Cloud Gateway，统一入口，默认 9090
|-- java-backend/         Spring Boot 业务后端，默认 8080
|-- python-ai-service/    FastAPI AI 服务，默认 8000
```

## 技术栈

- 前端：HTML + CSS + Vanilla JavaScript
- 网关：Spring Cloud Gateway
- 后端：Spring Boot 3 + MyBatis-Plus + MySQL + Redis
- AI 服务：FastAPI + LangChain + FAISS
- 大模型：DeepSeek / 通义千问

## 核心功能

- 上传 PDF 文档并建立向量索引
- 生成学习报告，包括摘要、知识点和习题
- 基于单文档进行 RAG 问答
- 支持 SSE 流式输出
- 支持跨文档联合检索
- 通过网关统一做转发、限流和 IP 白名单控制

## 运行环境

- JDK 17
- Maven 3.9+
- Python 3.11+
- MySQL 8.x
- Redis 6.x 或更高版本

## 配置说明

推送到 GitHub 前，请不要提交真实密钥、数据库密码或本机绝对路径。

- Python 示例配置：`python-ai-service/.env.example`
- Java 后端示例配置：`java-backend/src/main/resources/application.example.yml`
- Gateway 示例配置：`gateway/src/main/resources/application.example.yml`

建议本地这样处理：

1. 复制 `python-ai-service/.env.example` 为 `python-ai-service/.env`
2. 复制 `java-backend/src/main/resources/application.example.yml` 为 `java-backend/src/main/resources/application.yml`
3. 复制 `gateway/src/main/resources/application.example.yml` 为 `gateway/src/main/resources/application.yml`
4. 把示例里的占位符改成你自己的本地配置

## 数据库初始化

数据库名默认为 `ai_kit`。

首次启动前可执行：

- `java-backend/src/main/resources/init.sql`

如果你是从旧表结构升级，可参考：

- `java-backend/src/main/resources/migrate.sql`

## 启动顺序

### 1. 启动 Python AI 服务

进入 `python-ai-service` 目录：

```bash
pip install -r requirements.txt
python main.py
```

默认监听：`http://localhost:8000`

### 2. 启动 Java 后端

进入 `java-backend` 目录：

```bash
mvn spring-boot:run
```

默认监听：`http://localhost:8080`

### 3. 启动 Gateway

进入 `gateway` 目录：

```bash
mvn spring-boot:run
```

默认监听：`http://localhost:9090`

### 4. 打开前端

前端文件位于 `frontend/index.html`。

你可以：

- 直接用浏览器打开该文件
- 或使用任意静态服务器进行访问

前端默认调用网关地址：

```text
http://localhost:9090/api/study
```

## 接口说明

Python AI 服务主要接口包括：

- `GET /health`
- `POST /ai/upload`
- `POST /ai/study/analyze`
- `POST /ai/study/ask`
- `POST /ai/study/ask/stream`
- `POST /ai/study/ask-all`
- `POST /ai/study/feedback`
- `POST /ai/chat`

## 推送到 GitHub 前的建议

- 确认 `.env` 没有被提交
- 确认 `application.yml` 中没有真实密码和本机路径
- 不要提交 `target/`、`.idea/`、`.venv/`、`__pycache__/`
- 如果密钥曾经提交过，请先去服务平台重置密钥

## Git 推送示例

如果你还没有初始化仓库，可以在项目根目录执行：

```bash
git init
git add .
git commit -m "init project"
git branch -M main
git remote add origin <your-github-repo-url>
git push -u origin main
```

如果某些敏感文件已经被 Git 跟踪，即使写了 `.gitignore` 也不会自动移除。这时可以执行：

```bash
git rm --cached python-ai-service/.env
git rm --cached -r .idea
git rm --cached -r gateway/target
git rm --cached -r java-backend/target
git commit -m "remove local and sensitive files from git"
```

## 说明

这个仓库更适合作为简历项目展示版本，因此建议公开内容聚焦在：

- 架构设计
- RAG 能力
- 网关治理能力
- 学习助手业务闭环
