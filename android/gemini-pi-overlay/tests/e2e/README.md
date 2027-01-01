# Gemini Pi Overlay E2E ADB 测试套件

适用于 `android/gemini-pi-overlay`（`v0.3.0+`）及 `gemini-workspace` 后端 `/web/api/calls`、`/web/api/bindings` 契约的端到端测试脚本。无任何硬编码域名、密钥或个人路径，已通过 `gitleaks` 校验。

## 目录结构

- `pyproject.toml`：pytest markers（`device` / `api` / `interactive`）
- `conftest.py`：ADB 自动重连与后端 HTTP 客户端 fixtures
- `helpers/geometry.py`：`bounds` 解析、重叠检测、动作栏空槽与 `STREAMING_CANVAS` 留白计算
- `helpers/ui_dump.py`：Gemini Robin `resource-id` 选择器、XML 解析、单轮隔离过滤
- `helpers/adb.py`：`adb -s <serial>` 薄封装
- `helpers/api.py`：`/web/api/calls` 与 `/web/api/bindings` 标准库客户端
- `test_geometry_and_parser.py`：离线单测（无需真机或后端）
- `test_e2e_adb.py`：真机 ADB 与后端 E2E 测试（`TC-01` ~ `TC-09`、`EC-02`）
- `run_e2e.sh`：一键运行脚本

## 快速开始

```bash
# 1. 离线验证几何与 DOM 解析逻辑
./run_e2e.sh offline

# 2. 仅校验后端接口契约（默认 http://127.0.0.1:7676）
PI_OVERLAY_BEARER_TOKEN="<your-token>" ./run_e2e.sh api

# 3. 真机 ADB 回归测试（含自动 adb connect）
PI_OVERLAY_ADB_SERIAL="172.22.2.3:33363" \
PI_OVERLAY_SERVER_URL="http://127.0.0.1:7676" \
PI_OVERLAY_BEARER_TOKEN="<your-token>" \
./run_e2e.sh device
```

## 环境变量说明

| 变量名 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `PI_OVERLAY_ADB_SERIAL` | 真机无线/USB ADB 序列号 | 空（未设置则跳过 `device` 用例） |
| `PI_OVERLAY_PACKAGE` | Overlay APK 包名 | `com.geminiworkspace.geminitrace` |
| `PI_OVERLAY_SERVER_URL` | `gemini-workspace` 服务地址 | `http://127.0.0.1:7676` |
| `PI_OVERLAY_BEARER_TOKEN` | 只读 Bearer Token（切勿提交到 git） | 空 |

## 备注

- `TC-08`（手动拖拽后点 `⌖` 吸回）因不同机型手势起始位置差异，建议在确认本地 Pill 坐标后直接调用 `adb.swipe` 扩展到 `test_e2e_adb.py`。
- `TC-04` 标记为 `interactive`，需在 Gemini App 中触发一轮带工具调用的流式回答后执行。
