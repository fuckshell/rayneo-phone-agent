# RayNeo + Phone AI Agent

[查看 12 张 Phone AI 实机截图](docs/screenshots/)：语音闹钟、桌面日历、历史消息问答，以及结合行程查询天气。

这是一个可公开的、可替换适配器式的示例项目：把雷鸟眼镜的结构化生活记录安全地导出为 JSONL，再归档为带来源信息的文档，并提供手机端语音、视觉、本地模型和日历适配器。

公开版只包含通用解析、同步、手机 Agent 核心和合成测试数据。微信注入、DLL/Frida 注入、私有偏移、反检测、解密、APK、运行日志、个人聊天/知识库和设备缓存均未包含。项目不会附带任何真实账号、设备序列号或 API 密钥。

## 目录

- `rayneo/`：Hive 2 帧读取、雷鸟记录抽取、去重归档和可替换发布器。采集器只读设备缓存，不修改手机数据。
- `phone-skills/`：手机 Agent 的本地连接、语音/视觉入口、模型客户端、天气/地点/日历等通用模块。
- [phone-assistant/](phone-assistant/) 提供 Android 聊天界面、手机相机和相册输入、桌宠和屏幕翻译。每段录音各自更新右侧气泡，允许识别结果延迟或乱序返回。
- `deploy/`：端口说明和脱敏的 Windows/FRP 配置模板；模板中的服务器地址、令牌和路径都必须由部署者填写。
- [wechat-agent/](wechat-agent/)：处理已取得的消息和本地文件，包含群提及判断、附件摘要、澄清证据校验及记忆任务恢复模块。这些模块不连接微信客户端。
- [wechat-agent/calendar/](wechat-agent/calendar/) 提供日程、按实际完成日期顺延的循环待办和飞书同步接口。测试使用模拟回执。

手机端由 `phone-assistant/src/` 中的 Android 组件采集输入，`phone-skills/phone_skills/audio_bridge.py` 接收请求。语音判定在 `audio_signal.py`，视频处理在 `gemini_video.py`，后台任务的持久化与通知在 `audio_jobs.py` 和 `image_jobs.py`。八组 JVM 测试可脱离手机运行。

网页仪表盘、微信/OpenClaw 私有日历管线、个人档案、聊天数据和运行日志不在公开仓库中。它们依赖个人 Feishu 授权和本机数据，不能通过复制公开代码复现。

## 使用边界

先复制示例配置，再显式设置自己的环境变量。采集器要求 `RAYNEO_SERIAL`，不会再使用任何默认设备序列号；没有这个变量时会直接失败。不要把导出的 JSONL、音频、截图、ICS 或模型文件提交到仓库。

可选服务的密钥只从环境变量读取：`GEMINI_API_KEY`、`GOOGLE_API_KEY`、`DEEPSEEK_API_KEY`、`AMAP_WEB_KEY` 和 `OPENCLAW_GATEWAY_TOKEN`。代码中没有这些密钥的值。没有配置云密钥时，可只使用本地 Ollama/离线模块。

手机适配器默认只连接回环地址或合成数据；ADB、云模型、日历刷新和设备控制都必须由使用者显式配置。雷鸟发布器默认写入本地 `rayneo-published/`，它没有 OpenClaw/微信依赖；私有部署可以在自己的环境中替换发布器。

## 本地验证

```bash
node --test rayneo/rayneo-agent-sync.test.js
node --test wechat-agent/tests/policy.test.js
python -B -m unittest discover -s wechat-agent/calendar -v
python -m compileall -q phone-skills/phone_skills
```

Android 的 JVM 验证方法见 [客户端说明](phone-assistant/README.md)。真机、模型服务与私有适配器的端到端测试不在公开版中。

## 免责声明

仅在自己拥有或获准使用的设备和数据上运行。请遵守设备厂商、服务提供商和所在地法律的条款；本仓库不提供任何第三方服务的绕过、注入或破解实现。
