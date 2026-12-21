<div align="center">
  <img src="frontend/public/a-sage-icon.png" width="88" height="88" alt="A-sage 标志">
  <h1>A-sage</h1>
  <p><em>The Loyal Minister of a Tyrant</em></p>
  <p>陪你回看今天的选择，一起想清楚明天怎么过。<br>A-sage 是一个能记住你的习惯、陪你反思和安排日常的 AI 伙伴。</p>
  <p>
    <a href="#可以做什么">功能</a> ·
    <a href="#快速启动">快速启动</a> ·
    <a href="#agent-如何协作">架构</a> ·
    <a href="#开发验证">开发验证</a>
  </p>
</div>

---

A-sage 最初是一个学习助手。后来，我发现自己更常想找它聊的，是那些日程表上看不出来的事。

比如，中午原本打算读书，最后却去散了步。到了晚上，反而一口气读完了那一章。日历上只留下了「推迟」，可真正值得记住的，或许是你什么时候意识到自己需要休息，又是怎么决定晚上再试一次的。

我希望 A-sage 像一个熟悉你的老朋友。隔几天再聊，它还记得你在为什么事犹豫。你想听建议时，它能帮你理清轻重缓急。你只想说说时，也可以先聊聊，不急着排出一张时间表。

## 可以做什么

| | |
| :--- | :--- |
| **回看一天的选择** | 在「今日回顾」里记录精力、实际耗时和计划外的变化。遇到值得多聊的取舍，幕僚长可以在对话里接着问，你也可以跳过。 |
| **决定今天先做什么** | 幕僚长结合待办、日历、授权笔记和近期目标，提醒你哪些事快到期了，哪些可以再等等。你可以随时纠正今天的优先级。 |
| **把想做的事放进日历** | 从阶段目标拆到月度、每周和具体任务，给它们留出时间。先和幕僚长讨论今天和明天的安排，确认后再写入日历。 |
| **让安排更合自己的节奏** | 在「规划记忆」里查看复盘建议和依据，写下自己的偏好，或让幕僚长忽略不适用的判断。 |
| **直接问，也可以系统学** | 可以先带着一个问题来。需要系统学习时，Agent 会给出路径、前置知识和学习顺序。采用路径后，可以逐个节点学习，通过复述或自认掌握继续推进。 |
| **把学习整理成笔记** | 选中笔记中的一段就能带着原文继续学。对话里可以生成笔记草稿和思维导图，确认后存入笔记本，并把采用的概念关系加入知识图谱。 |
| **把资料发给 Agent** | 在个人资料库里用文件夹整理 PDF、Word、PPT、TXT 和图片，也可以在对话里直接上传、粘贴或选择已有文件。单个文件最大 25 MB。 |
| **管理个人画像** | Agent 可以从对话和你授权的笔记里归纳偏好、兴趣、行为倾向和近期状态，并在相关的讲解或追问里使用。你可以在侧栏的「个人画像」里查看和管理。 |

### 试着这样问

> 我最近总把最想做的事留到晚上。能陪我看看这几天的笔记，找找我当时是怎么想的吗？

> 今天精力一般，手头三件事都挺急。先聊聊哪件可以放一放，别急着改日历。

> 这周我想给面试准备留出五个小时。考虑到周三要出门，怎么安排比较从容？

> 我想系统学上下文工程。先帮我看看需要补哪些前置知识。

## 快速启动

需要 **Docker** 和 **Docker Compose**。以下命令在仓库根目录执行。

### 1. 下载代码并配置

~~~bash
git clone https://github.com/yyyyy-h/notes-agent.git
cd notes-agent
cp .env.docker.example .env.docker
~~~

PowerShell 中可用 `Copy-Item .env.docker.example .env.docker` 复制配置。编辑 `.env.docker`，将 `ACCOUNT_KEY_ENCRYPTION_KEY` 设置为 **64 位随机十六进制字符**。有 OpenSSL 时可用 `openssl rand -hex 32` 生成。这个值用于保护用户保存的模型密钥，备份和迁移时要一起保存。

### 2. 启动服务并创建账号

~~~bash
docker compose --env-file .env.docker up -d --build
docker compose --env-file .env.docker ps
~~~

服务启动后，替换示例用户名和密码，再运行下列命令。密码至少 8 位。

~~~bash
docker compose --env-file .env.docker exec backend java -jar /app/app.jar \
  --spring.profiles.active=create-user \
  --server.port=0 \
  --create-user.username=demo \
  --create-user.password='<你的密码>'
~~~

PowerShell 中可以去掉行尾的反斜杠，把创建账号命令合成一行。

### 3. 登录并配置个人模型密钥

打开 [localhost:8080](http://localhost:8080)，登录后点击左下角的账号，进入 **用户中心**，保存并启用自己的 DeepSeek API Key。

建议始终使用同一浏览器访问此地址。网页登录使用有效期固定为 7 天的 HttpOnly Cookie。Docker 重建后保留 PostgreSQL 的 dbdata 卷即可恢复有效会话。切换到新版后需要重新登录一次。

> 对话、讲解、规划、复述判定、笔记草稿、自动记忆提取和索引摘要都使用当前账号的密钥。缺少密钥时会提示配置，笔记的浏览和编辑仍可使用。

<details>
<summary>日常管理和部署配置</summary>

~~~bash
docker compose --env-file .env.docker ps
docker compose --env-file .env.docker logs -f backend
docker compose --env-file .env.docker logs -f agent
docker compose --env-file .env.docker down
~~~

`down` 会停止服务并保留数据库卷。默认应用端口为 `8080`，Python Agent 在 Compose 内网运行。公网部署时应更换模板中的数据库默认密码，通过 HTTPS 提供应用，并将数据库端口留在内网。

聊天、笔记、资料库和个人画像分别位于 `/chat`、`/notes`、`/library` 和 `/profile`。图谱、复盘和术语库位于 `/graph`、`/review` 和 `/terms`。具体对话或笔记可通过 `/chat/<ID>`、`/notes/<ID>` 直接打开，权限按账号校验。

Compose 会初始化教学数据库角色。单独启动 Java 和 Python 服务时，需要先运行教学数据库初始化脚本，并为两个服务配置相同的 `TEACHING_SCENE_TOKEN`。

</details>

<details>
<summary>可选功能 · 向量检索、画像证据图与网页搜索</summary>

**向量检索。** 配置嵌入服务后，相关笔记可以作为讲解参考，引用可以打开原文。共享向量化默认关闭。部署者设置 `SHARED_EMBEDDING_ENABLED=true` 并配置 `EMBEDDING_API_KEY` 后才会产生共享嵌入调用。

**画像证据图。** 在 `.env.docker` 设置至少 8 位的 `PROFILE_GRAPH_PASSWORD`，再用下面的命令加入 Neo4j 服务。

~~~bash
docker compose --env-file .env.docker -f docker-compose.yml -f docker-compose.graphiti.yml up -d --build
~~~

Graphiti 将已生效的画像信息与证据来源关联，Neo4j 使用独立持久卷。关闭共享向量化时会暂停新证据入图，已有关系仍可读取，笔记也可继续按关键词或日期查询。

**网页搜索。** 可以让节点 Agent 先查官方资料再解释，回复会附上网页来源。网页搜索使用当前用户的 DeepSeek Key，可设置 `WEB_SEARCH_ENABLED=false` 关闭。当前网页搜索、笔记检索和正式答疑的前置查询共享每轮一次查询额度。[DeepSeek 搜索计费说明](https://api-docs.deepseek.com/guides/search/#billing)

</details>

## Agent 如何协作

~~~mermaid
flowchart LR
    UI["React · 个人工作台"] --> API["Spring Boot · API 与权限"]
    API --> Chief["幕僚长 · 简报、日程与复盘"]
    Chief --> PG
    API --> Workflow["FastAPI · 教学流程"]
    Workflow --> Node["节点 Agent · 讲解与答疑"]
    Node -->|需要学习规划| Plan["规划 Agent · 路径与前置知识"]
    API --> PG[("PostgreSQL + pgvector")]
    Workflow --> PG
    API -.-> Graph["Graphiti · 画像证据"]
    Graph --> Neo[("Neo4j")]
    Graph -.->|授权线索| Node
~~~

- **幕僚长**负责日常决策与时间安排。它将个人画像、获准使用的笔记与独立的规划记忆结合起来，在复盘时区分原定安排、执行反馈和你补充的实际经过。
- **节点 Agent**承接自然对话、正式讲解和学习追问，共用教学原则，并根据当前任务、学习进度和用户记忆调整讲法。
- **规划 Agent**在用户主动开启规划或节点 Agent 提出规划请求时介入，为每个节点给出学习理由、前置关系和后续用途。
- **教学流程**保存已采用的路径，管理节点推进、复述和掌握证据。Java 校验并原子提交正式首讲，教学状态存入 PostgreSQL 中独立的 `teaching_workflow` schema。
- **对话 Harness**用同一个请求 ID 记录模型、提示词版本、耗时和工具执行结果。长对话按 Token 预算压缩，必要时可以回到原话。对话界面也可展开查看处理阶段。

<details>
<summary>一个概念怎样讲出不同重点</summary>

用 CAS 实现原子计数器时，讲解可以从「旧值已被别人改过，为什么要重读后再试」切入。学无锁队列时，重点会转向「指针更新成功后，其他线程看到的是哪个状态」。规划 Agent 交代知识会用在哪里，节点 Agent 再结合追问解释具体机制。

</details>

## 开发验证

| 目录 | 内容 |
| :--- | :--- |
| [`frontend/`](frontend/) | React、TypeScript 与对话界面 |
| [`backend/`](backend/) | Java 21、Spring Boot 与数据库迁移 |
| [`agent-service/`](agent-service/) | Python 3.12、教学 Agent 与评测 |
| [`contracts/`](contracts/) | Java 与 Python 共享的 JSON Schema 和测试样例 |

<details>
<summary>前端开发、测试与教学评测</summary>

先用 Compose 启动服务，再打开前端开发环境。

~~~bash
cd frontend
npm ci
npm run dev
~~~

开发页面默认在 [localhost:5173](http://localhost:5173)，`/api` 转发到本机 `8080`。在仓库根目录运行验证脚本。

~~~bash
bash scripts/verify.sh
bash scripts/verify-agent.sh
bash scripts/verify-frontend.sh
~~~

流程评测检查何时直接回答、复用任务或重新规划。质量评测比较节点直接回答与使用人工参考任务时的表现，需要配置模型密钥。

~~~bash
docker compose --env-file .env.docker exec -T agent python -m app.dialogue_eval
docker compose --env-file .env.docker run --rm --no-deps -T agent python -m app.dialogue_quality_eval
~~~

首版质量基线使用了 5 条合成案例。[教学质量基线](docs/evals/dialogue-quality-v1-baseline.json)

</details>

[教学 Agent 与持久层架构](docs/09-教学Agent与持久层架构.md) ·
[Agent Harness 架构](docs/10-Agent-Harness架构.md)
