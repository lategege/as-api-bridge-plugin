# AS API Bridge

[中文](#中文文档) | [English](#english-documentation)

---

<a name="中文文档"></a>
# 中文文档

**AS API Bridge** 是一款专为 **Android Studio** 及 **IntelliJ IDEA** 系列 IDE 设计的本地 API 桥接代理插件。

它能够解决 Android Studio 新版 AI / LLM 功能在接入各种第三方 OpenAI 兼容 API、Gemini API、OneAPI、NewAPI、SiliconeFlow（硅基流动）等网关时遇到的**协议不兼容**、**流式断流**、**工具调用（Tool Calls）报错 HTTP 400** 以及**首帧 `null` 异常显示**等问题。

---

## 🌟 核心特性

1. **Responses API ↔ Chat Completions 实时 SSE 流式转换**
   - 自动接收 Android Studio 客户端发起的 `/v1/responses` 协议请求，转换为上游标准的 `/v1/chat/completions` SSE 流式传输。
   - 采用实时流式管道（Streaming Pipe）解压和转译 SSE 事件，大幅降低首字延迟（TTFT），提供极佳的打字机输出体验。
2. **灵活动态的模型匹配与转换规则**
   - 支持按通配符模式（如 `gemini*`、`claude-*`、`*` 等）自定义配置需要协议转换的模型。
   - **命中模型**：自动走协议转译逻辑。
   - **未命中模型**：保持纯净原样透传（直连上游网关），绝不修改模型名称或额外添加负载。
3. **JSON Schema 自动清洗与工具调用（Tool Calls）修复**
   - 解决 Gemini / OneAPI 等上游网关在遇到空的 `enum` 数组（例如 `enum: []`）或空 `required` 约束时直接抛出 `HTTP 400 Bad Request` 的兼容性痛点。
   - 自动将 Responses API 的 `function_call` / `function_call_output` 映射为 Chat Completions 标准的 `tool_calls` 和 `role: "tool"` 消息。
4. **鉴权透传与 Fallback API Key**
   - 优先原样透传客户端请求头中的 `Authorization: Bearer ...` 或 `x-api-key`。
   - 当客户端未携带 API Key 时，自动回退使用插件配置页中的 Fallback API Key。
5. **健壮的空值过滤（防止界面显示 `"null"`）**
   - 针对部分上游 LLM 网关在 SSE 流第一帧（如通知 `role: "assistant"`）发送 `content: null` 的行为进行判空过滤，彻底解决 Android Studio 界面输出 `null` 的问题。

---

## 🏗 请求架构与数据流向

```text
+-----------------------+              +------------------------+              +------------------------+
|                       |  /responses  |                        |  /chat/compl. |                        |
|  Android Studio / IDE | ------------>|   AS API Bridge Local  | ------------>|  Upstream LLM Gateway  |
|                       | <------------|     Server (127.0.0.1) | <------------| (OneAPI/Gemini/OpenAI) |
+-----------------------+  Responses   +------------------------+  Chat Stream +------------------------+
                              SSE                                     (SSE)
```

---

## ⚙️ 配置说明

在 IDE 中打开设置面板：`Settings / Preferences` -> `Tools` -> `AS API Bridge`

| 配置项 | 说明 | 示例 / 默认值 |
| :--- | :--- | :--- |
| **Listen Port** | 本地桥接代理监听端口 | `8088` |
| **Upstream Base URL** | 上游 API 网关基准地址（自动去除末尾 `/v1`） | `http://127.0.0.1:3000/v1` 或 `https://api.openai.com/v1` |
| **API Key (Fallback)** | 备用 API Key，当客户端未传 Header 时使用 | `sk-xxxxxxxxx`（可选） |
| **Need Protocol Conversion Models** | 需要进行 Responses → Chat 流式转换的模型规则模式（每行一个） | 见下方配置示例 |
| **Auto-start server on IDE launch** | IDE 启动时自动运行桥接服务 | `true` / `false` |

### 模型转换规则模式示例 (`Convert Model Patterns`)

```text
gemini*          # 匹配所有以 gemini 开头的模型（如 gemini-2.5-flash, gemini-1.5-pro）
claude-3-5*      # 匹配所有 claude-3-5 开头的模型
gpt-4o           # 精确匹配 gpt-4o 模型
*                # 通配符：将所有模型的请求全部进行协议转换
# grok-4.5       # 未在列表中列出或注释掉的模型，将原样纯透传
```

---

## 🚀 安装与使用指南

### 方法 1：从源码构建安装
1. 克隆本项目并使用 Gradle 打包：
   ```bash
   ./gradlew build
   ```
2. 打包完成后，在项目路径 `build/distributions/` 下会生成 `as-api-bridge-plugin-1.2.2.zip` 插件包。
3. 打开 Android Studio / IntelliJ IDEA，点击 `Settings` -> `Plugins` -> 齿轮图标 ⚙️ -> `Install Plugin from Disk...`，选择上述 ZIP 文件安装并重启 IDE。

### 方法 2：启动与停止控制
- **菜单栏操作**：点击 IDE 顶部菜单 `Tools` -> `AS API Bridge` -> 点击 `Start Bridge` / `Stop Bridge` / `Toggle Bridge`。
- **配置与修改**：在 `Tools` -> `AS API Bridge` 中完成上游地址与转换规则配置后，点击 **Apply** 即可生效。

---

## ❓ 常见问题排查 (Troubleshooting)

### Q1: Android Studio 界面输出打字输出了一个 `"null"` 字符串？
> **解答**：这通常是因为某些兼容网关在 SSE 流第一帧吐出了 `"delta": {"role": "assistant", "content": null}`。在 **1.2.2** 及更高版本中，插件已对 `JSONObject.NULL` 与 `"null"` 做了安全判定和清理，彻底修复了该现象。

### Q2: 出现 `HTTP 400 Bad Request`，提示 Tools / JSON Schema 语法错误？
> **解答**：部分 LLM（如 Gemini API）不支持 JSON Schema 中的 `enum: []` 空列表或空 `required` 约束。AS API Bridge 会自动递归清理这些非标结构，确保成功请求上游。

### Q3: 本地代码提示中某些模型响应极慢，首字延迟高？
> **解答**：请检查该模型是否配置在“需要协议转换的模型”列表中。配置后，上游会以 Chat Completions **真流式 (stream: true)** 传输，首字可实现毫秒级响应。

---

<br/>

---

<a name="english-documentation"></a>
# English Documentation

**AS API Bridge** is a lightweight local API bridge proxy plugin specifically designed for **Android Studio** and the **IntelliJ IDEA** ecosystem.

It bridges the protocol gap between Android Studio's modern AI/LLM features (which rely on OpenAI Responses API) and various upstream LLM providers (e.g., OpenAI, Gemini API, OneAPI, NewAPI, SiliconFlow). It solves issues such as **protocol incompatibilities**, **streaming disconnections**, **HTTP 400 errors caused by empty tool enums**, and **initial `"null"` text rendering**.

---

## 🌟 Key Features

1. **Real-time SSE Streaming Conversion (Responses API ↔ Chat Completions)**
   - Intercepts `/v1/responses` endpoint requests sent by Android Studio and translates them into upstream `/v1/chat/completions` requests with real-time SSE streaming (`stream: true`).
   - Uses a streaming pipe architecture to deserialize and reserialize SSE events line by line, ensuring minimal Time To First Token (TTFT) and smooth typewriter UI output.
2. **Flexible & Dynamic Model Matching Rules**
   - Supports wildcard patterns (e.g., `gemini*`, `claude-*`, `*`) to specify which models require protocol conversion.
   - **Matched Models**: Automatically routed through the protocol transformation logic.
   - **Unmatched Models**: Passed through to the upstream base URL cleanly without modifying model names or payload structures.
3. **Automatic JSON Schema Sanitization & Tool Call Translation**
   - Fixes upstream HTTP 400 Bad Request errors caused by empty `enum` arrays (`enum: []`) or empty `required` arrays in JSON Schema (common in Gemini API & OneAPI gateways).
   - Maps Responses API `function_call` / `function_call_output` elements seamlessly into standard Chat Completions `tool_calls` and `role: "tool"` messages.
4. **Header Passthrough & Fallback Authorization**
   - Prioritizes client-provided headers (`Authorization: Bearer ...` or `x-api-key`).
   - Falls back to the user-configured API Key in settings if no client authorization is detected.
5. **Robust Null Filtering (No Outputting `"null"` in UI)**
   - Safely sanitizes `content: null` frames frequently emitted by OpenAI-compatible gateways in the initial SSE frame, preventing Android Studio from outputting `"null"` text in the chat window.

---

## 🏗 Architecture & Request Flow

```text
+-----------------------+              +------------------------+              +------------------------+
|                       |  /responses  |                        |  /chat/compl. |                        |
|  Android Studio / IDE | ------------>|   AS API Bridge Local  | ------------>|  Upstream LLM Gateway  |
|                       | <------------|     Server (127.0.0.1) | <------------| (OneAPI/Gemini/OpenAI) |
+-----------------------+  Responses   +------------------------+  Chat Stream +------------------------+
                              SSE                                     (SSE)
```

---

## ⚙️ Configuration Guide

In Android Studio / IntelliJ IDEA, open: `Settings / Preferences` -> `Tools` -> `AS API Bridge`

| Option | Description | Example / Default |
| :--- | :--- | :--- |
| **Listen Port** | Local HTTP proxy server port | `8088` |
| **Upstream Base URL** | Upstream API Gateway base URL | `http://127.0.0.1:3000/v1` or `https://api.openai.com/v1` |
| **API Key (Fallback)** | Fallback API key used when client headers are omitted | `sk-xxxxxxxxx` (Optional) |
| **Need Protocol Conversion Models** | Model matching patterns that need Responses → Chat conversion (one per line) | See pattern examples below |
| **Auto-start server on IDE launch** | Automatically start the bridge when IDE launches | `true` / `false` |

### Convert Model Patterns Examples

```text
gemini*          # Matches any model starting with 'gemini' (e.g. gemini-2.5-flash, gemini-1.5-pro)
claude-3-5*      # Matches models starting with 'claude-3-5'
gpt-4o           # Exact match for 'gpt-4o'
*                # Wildcard: Apply protocol conversion to ALL incoming models
# grok-4.5       # Models omitted or commented out will be passed through without conversion
```

---

## 🚀 Installation & Usage

### Option 1: Build from Source
1. Clone the repository and build using Gradle:
   ```bash
   ./gradlew build
   ```
2. The built plugin archive will be generated at `build/distributions/as-api-bridge-plugin-1.2.2.zip`.
3. Open Android Studio / IntelliJ IDEA, go to `Settings` -> `Plugins` -> Gear Icon ⚙️ -> `Install Plugin from Disk...`, select the ZIP file, and restart your IDE.

### Option 2: Control & Operations
- **Tools Menu**: Go to `Tools` -> `AS API Bridge` in the main menu to `Start Bridge`, `Stop Bridge`, or `Toggle Bridge`.
- **Apply Settings**: Save configurations via `Settings` -> `Tools` -> `AS API Bridge` and click **Apply**.

---

## ❓ FAQ & Troubleshooting

### Q1: Why did Android Studio output a literal `"null"` string in the chat UI?
> **Answer**: Some API gateways emit `{"delta": {"role": "assistant", "content": null}}` in the very first SSE chunk. In version **1.2.2+**, `JSONObject.NULL` and `"null"` string tokens are filtered out during stream processing.

### Q2: Why am I getting HTTP 400 Bad Request regarding Tools or JSON Schema?
> **Answer**: Certain backends (such as Google Gemini API) reject JSON Schema containing empty `enum` arrays or empty `required` fields. AS API Bridge automatically sanitizes schema definitions before dispatching requests upstream.

### Q3: Why is Time-To-First-Token (TTFT) high?
> **Answer**: Verify whether the target model is included under **Need Protocol Conversion Models**. Enabling conversion ensures the upstream request uses real-time SSE streaming (`stream: true`).

---

## 📄 License

Distributed under the MIT License. See `LICENSE` for more information.
