package com.skylight.agent;

import java.util.List;
import java.util.Map;

/**
 * 对话入口的出入参。
 *
 * <p>出参刻意用 {@code Map<String,Object>} 而不是强类型 record：运行时的响应
 * 已经由 {@code chat_entry.py} 定了形状（status / command / echo / reply /
 * candidates / tool_calls），后端只做「透传 + 补一层」，再加一层 record 只会
 * 让字段漂移时两边对不上。
 */
public final class AgentChatDtos {

    private AgentChatDtos() {
    }

    /**
     * @param text     用户原话，前端只负责原样送出
     * @param windowId 用户在 {@code need_choice} 里选中的天窗；为空表示还没选
     */
    public record ChatRequest(String text, Integer windowId) {
    }

    /**
     * 工具执行结果，形状与 {@code demo_chat_host.py} 一致：
     * {@code [{"name":"list_windows","result":[...]}]}
     */
    public record ToolResult(String name, List<Map<String, Object>> result) {
    }
}
