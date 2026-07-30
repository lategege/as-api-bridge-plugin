# AS API Bridge 1.2.1

## 基础配置

- **Upstream Base URL**：默认留空，需用户自行填写
- **API Key**：默认留空；可只靠 Android Studio 透传

## 核心配置：哪些模型需要“转换”

Settings → Tools → AS API Bridge → **需要转换的模型**

- 命中：`/v1/responses` 走 **上游 chat 流式**，再转成 **responses SSE** 回 Android Studio
- 未命中：**原样透传**（不改协议、不改 model 名）

示例：

```text
gemini*
# grok-4.5   # 不写则透传
# *          # 全部转换
```

## 其它

- Fallback API Key 可选；优先透传客户端 Authorization
- tools 空 enum 自动清洗
