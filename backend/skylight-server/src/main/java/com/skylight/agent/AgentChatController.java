package com.skylight.agent;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对话入口 REST 接口。
 *
 * <p>前端只发一句话：{@code {"text":"核查 9 月 23 号 07:30 那个天窗"}}，
 * 或者在 {@code need_choice} 之后带上选中的 {@code windowId}。
 * 返回体的 {@code status} 决定前端走哪条分支（不出 HTTP 4xx/5xx）。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentChatController {

    private final AgentChatService chatService;

    public AgentChatController(AgentChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping(value = "/chat",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> chat(@RequestBody(required = false) AgentChatDtos.ChatRequest req) {
        return chatService.chat(req);
    }
}
