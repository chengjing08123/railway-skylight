# 前端

单文件前端（`index.html`，内含 CSS/JS），四个页面（hash 路由）：智能问询 `#chat`、冲突清单 `#list`、时长甘特 `#gantt`、人工确认 `#confirm`。

## 文件

- `index.html` —— 前端源码（单文件）
- `nginx.skylight.conf` —— nginx 站点配置

## 部署（配合便携版 nginx）

1. 把 `index.html` 放到 nginx 的 `html/skylight/` 目录；
2. 把 `nginx.skylight.conf` 放到 nginx 的 `conf/` 目录；
3. 启动：`nginx.exe -c conf/nginx.skylight.conf`；
4. 访问 `http://localhost:8088/`。

> nginx 配置监听 8088，`/api/` 反代到后端 `127.0.0.1:8080`；后端不可达时，前端自动回退到内置演示数据（右上角数据源圆点变橙色）。

## 数据接口（来自后端 8080）

| 接口 | 用途 |
|---|---|
| `/api/conflicts` | 冲突列表（默认页面）|
| `/api/tasks` | 作业任务（甘特）|
| `/api/windows` | 天窗（甘特）|
| `/api/agent/chat` | 自然语言定位天窗并生成编制预审结果 |

## 对话入口

- 默认入口为 `#chat`，也可以用 `#list`、`#gantt`、`#confirm` 直达原有页面。
- 真实请求使用 `POST /api/agent/chat`，请求体为 `{ "text": "..." }`。
- 候选天窗选择会追加 `windowId` 后重新请求。
- 可用 `?chatApi=/path` 覆盖接口。
- 可用 `?chatApi=mock` 或 `?chatMock=1` 强制显示内置演示结果。
- 后端接口暂未就绪时会展示演示结果和原因，不影响其余页面。
