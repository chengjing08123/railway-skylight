package com.skylight.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.skylight.dto.TaskDto;
import com.skylight.dto.WindowDto;
import com.skylight.service.ConflictService;

/**
 * 对话入口的宿主实现：一句话 → 一次带参调用 → 落到已有的判定链路。
 *
 * <p>它扮演《架构-对话入口》第五节里的「宿主」：模型只能申请数据
 * （{@code tool_call}），取数由这里执行，最多两轮；拿到 {@code command} 之后
 * 再调一次运行时跑 {@code PRE_REVIEW}，把 plans / verdict / conflicts 一起回给前端。
 *
 * <p>三条硬约束：
 * <ol>
 *   <li>工具名白名单 + 最多两轮，超过判 error；</li>
 *   <li>windowId 必须真实存在，运行时给的 id 不作数；</li>
 *   <li>任何异常都降级成「手动选天窗」，不把 5xx 甩给页面。</li>
 * </ol>
 *
 * <p>日志只打 sessionId / status / 耗时，不打 text、不打 payload（护栏 6）。
 */
@Service
public class AgentChatService {

    private static final Logger log = LoggerFactory.getLogger(AgentChatService.class);

    private static final Set<String> TOOLS = Set.of("list_windows", "get_window_tasks", "get_clause");
    private static final Set<String> STATUSES =
            Set.of("tool_call", "ok", "need_choice", "not_found", "error");
    private static final String DEFAULT_TASK_MODE = "PRE_REVIEW";
    private static final int MAX_CANDIDATES = 40;

    private final ConflictService conflictService;
    private final AgentRuntimeClient runtime;

    public AgentChatService(ConflictService conflictService,
                            @Value("${agent.runtime.url:http://127.0.0.1:9000/invocations}") String runtimeUrl,
                            @Value("${agent.runtime.timeout-ms:30000}") int timeoutMs) {
        this.conflictService = conflictService;
        this.runtime = new HttpAgentRuntimeClient(runtimeUrl, timeoutMs);
    }

    // ------------------------------------------------------------------ 入口

    public Map<String, Object> chat(AgentChatDtos.ChatRequest req) {
        String sessionId = UUID.randomUUID().toString().substring(0, 8);
        long t0 = System.currentTimeMillis();
        String text = req == null || req.text() == null ? "" : req.text().trim();
        if (text.isEmpty()) {
            return terminal("error", "没有收到问题内容。");
        }
        try {
            Map<String, Object> out = req.windowId() != null
                    ? fromWindowId(text, req.windowId())
                    : twoRounds(text);
            log.info("chat session={} status={} cost={}ms",
                    sessionId, out.get("status"), System.currentTimeMillis() - t0);
            return out;
        } catch (Exception e) {
            log.warn("chat session={} degraded={} cost={}ms",
                    sessionId, e.getClass().getSimpleName(), System.currentTimeMillis() - t0);
            Map<String, Object> fb = terminal("error", "对话入口暂不可用，已退回手动选择天窗。");
            fb.put("degraded", true);
            return fb;
        }
    }

    /** 用户在 need_choice 里挑了天窗：跳过第 1 轮，直接执行命令。 */
    private Map<String, Object> fromWindowId(String text, int windowId) throws Exception {
        WindowDto w = windowById(windowId);
        if (w == null) {
            return terminal("not_found", "没有这个天窗：" + windowId + "。");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("command", Map.of("windowId", windowId, "taskMode", DEFAULT_TASK_MODE));
        out.put("echo", echo(w, taskCount(windowId)));
        return executeCommand(out);
    }

    /** 标准两轮：要数据 → 宿主查库 → 定窗 → 跑 PRE_REVIEW。 */
    private Map<String, Object> twoRounds(String text) throws Exception {
        Map<String, Object> r1 = runtime.invoke(Map.of("mode", "CHAT", "text", text, "round", 1));
        String s1 = norm(r1.get("status"));
        if (!STATUSES.contains(s1)) {
            return fallback("运行时返回了未知状态");
        }
        if (!"tool_call".equals(s1)) {
            return withMeta(r1, 1);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> call : toolCalls(r1)) {
            String name = String.valueOf(call.get("name"));
            if (!TOOLS.contains(name)) {
                return fallback("未授权工具：" + name);
            }
            results.add(Map.of("name", name, "result", execTool(name, asMap(call.get("args")))));
        }

        Map<String, Object> r2 = runtime.invoke(Map.of(
                "mode", "CHAT", "text", text, "round", 2, "tool_results", results));
        String s2 = norm(r2.get("status"));
        if (!STATUSES.contains(s2)) {
            return fallback("运行时返回了未知状态");
        }
        if ("tool_call".equals(s2)) {
            return fallback("超过工具轮次上限");
        }
        Map<String, Object> out = withMeta(r2, 2);
        return "ok".equals(s2) ? executeCommand(out) : out;
    }

    /** command 已定：查作业 → 调 PRE_REVIEW → 把判定结果并回对话响应。 */
    private Map<String, Object> executeCommand(Map<String, Object> chatOk) throws Exception {
        Map<String, Object> cmd = asMap(chatOk.get("command"));
        int wid = intOf(cmd.get("windowId"));
        String taskMode = cmd.get("taskMode") == null
                ? DEFAULT_TASK_MODE : String.valueOf(cmd.get("taskMode"));

        WindowDto w = windowById(wid);
        if (w == null) {
            return terminal("not_found", "命令里的天窗不存在：" + wid + "。");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskMode", taskMode);
        payload.put("window", Map.of("windowStart", w.start(), "windowEnd", w.end()));
        payload.put("tasks", runtimeTasks(wid));

        Map<String, Object> res = runtime.invoke(payload);

        Map<String, Object> out = new LinkedHashMap<>(chatOk);
        out.put("status", "ok");
        out.put("command", Map.of("windowId", wid, "taskMode", taskMode));
        out.put("window", windowMap(w, taskCount(wid)));
        out.put("plans", res.getOrDefault("plans", List.of()));
        out.put("verdict", res.getOrDefault("verdict", Map.of()));
        out.put("conflicts", res.getOrDefault("conflicts", List.of()));
        if (res.get("checks") != null) {
            out.put("checks", res.get("checks"));
        }
        out.put("reply", replyOf(res, chatOk, w));
        return out;
    }

    // ------------------------------------------------------------------ 工具

    private List<Map<String, Object>> execTool(String name, Map<String, Object> args) {
        return switch (name) {
            case "list_windows" -> listWindows(args);
            case "get_window_tasks" -> tasksOfWindow(intOf(args.get("windowId")));
            // get_clause：条文库在运行时镜像里（clauses.json），宿主不持有
            default -> List.of();
        };
    }

    private List<Map<String, Object>> listWindows(Map<String, Object> args) {
        String date = args.get("date") == null ? "" : String.valueOf(args.get("date"));
        Integer month = args.get("month") == null ? null : intOf(args.get("month"));
        Integer day = args.get("day") == null ? null : intOf(args.get("day"));

        Map<Long, Integer> counts = taskCountsByWindow();
        List<WindowDto> hits = new ArrayList<>();
        for (WindowDto w : conflictService.getWindows()) {
            if (matches(w.date(), date, month, day)) {
                hits.add(w);
            }
        }
        // 按开始时间排序：运行时的时段匹配是「start 前缀相等」，
        // 候选被截断时先到的必须是最早的几个，否则 07:30 这种会被挤掉。
        hits.sort(Comparator
                .comparing(WindowDto::date, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(WindowDto::start, Comparator.nullsFirst(Comparator.naturalOrder())));

        List<Map<String, Object>> out = new ArrayList<>();
        for (WindowDto w : hits) {
            if (out.size() >= MAX_CANDIDATES) {
                break;
            }
            out.add(windowMap(w, counts.getOrDefault(w.id(), 0)));
        }
        log.info("tool=list_windows date={} month={} day={} matched={} returned={}",
                date, month, day, hits.size(), out.size());
        return out;
    }

    private List<Map<String, Object>> tasksOfWindow(int windowId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskDto t : conflictService.getTasks()) {
            if (t.windowId() != windowId) {
                continue;
            }
            out.add(taskMap(t));
        }
        return out;
    }

    // ------------------------------------------------------------------ 组装

    private Map<String, Object> windowMap(WindowDto w, int count) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("windowId", w.id());
        m.put("date", w.date());
        m.put("start", w.start());
        m.put("end", w.end());
        m.put("taskCount", count);
        m.put("line", w.line());
        m.put("station", w.station());
        return m;
    }

    private Map<String, Object> taskMap(TaskDto t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", "DB-" + t.id());
        m.put("serialNo", t.serial());
        m.put("team", t.team());
        m.put("unitCodes", t.unit() == null || t.unit().isBlank() ? List.of() : List.of(t.unit()));
        m.put("start", t.start());
        m.put("end", t.end());
        m.put("workArea", t.item());
        return m;
    }

    /** 运行时要的作业形状：taskId / serialNo / team / unitCodes / start / end。 */
    private List<Map<String, Object>> runtimeTasks(long windowId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskDto t : conflictService.getTasks()) {
            if (t.windowId() == windowId) {
                out.add(taskMap(t));
            }
        }
        return out;
    }

    private Map<Long, Integer> taskCountsByWindow() {
        Map<Long, Integer> counts = new HashMap<>();
        for (TaskDto t : conflictService.getTasks()) {
            counts.merge(t.windowId(), 1, Integer::sum);
        }
        return counts;
    }

    private int taskCount(long windowId) {
        return taskCountsByWindow().getOrDefault(windowId, 0);
    }

    private WindowDto windowById(long id) {
        for (WindowDto w : conflictService.getWindows()) {
            if (w.id() == id) {
                return w;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 判据

    private static boolean matches(String wDate, String date, Integer month, Integer day) {
        if (wDate == null || wDate.isBlank()) {
            return false;
        }
        if (date != null && !date.isBlank()) {
            return wDate.equals(date);
        }
        if (month == null || day == null) {
            return true;          // 没给日期：给最近几个，交给运行时选
        }
        String[] parts = wDate.split("-");
        if (parts.length != 3) {
            return false;
        }
        try {
            return Integer.parseInt(parts[1]) == month && Integer.parseInt(parts[2]) == day;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String echo(WindowDto w, int count) {
        String tail = count > 0 ? "，" + count + " 条作业" : "";
        return (w.date() + " " + w.start() + "—" + w.end() + tail).trim();
    }

    private static String replyOf(Map<String, Object> res, Map<String, Object> chatOk, WindowDto w) {
        Map<String, Object> verdict = asMap(res.get("verdict"));
        Object reason = verdict.get("reason");
        if (reason != null && !String.valueOf(reason).isBlank()) {
            return String.valueOf(reason);
        }
        Object reply = chatOk.get("reply");
        if (reply != null && !String.valueOf(reply).isBlank()) {
            return String.valueOf(reply);
        }
        return "已按编制预审跑完 " + w.date() + " " + w.start() + "—" + w.end() + "。";
    }

    // ------------------------------------------------------------------ 小工具

    private static Map<String, Object> withMeta(Map<String, Object> resp, int round) {
        Map<String, Object> out = new LinkedHashMap<>(resp);
        out.putIfAbsent("mode", "CHAT");
        out.put("round", round);
        return out;
    }

    private static Map<String, Object> terminal(String status, String reply) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("reply", reply);
        return m;
    }

    private Map<String, Object> fallback(String reply) {
        Map<String, Object> m = terminal("error", reply);
        m.put("degraded", true);
        return m;
    }

    private static String norm(Object status) {
        if (status == null) {
            return "";
        }
        return String.valueOf(status).trim().toLowerCase().replace('-', '_');
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolCalls(Map<String, Object> resp) {
        Object raw = resp.get("tool_calls");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object one : list) {
            if (one instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static int intOf(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (Exception e) {
            return -1;
        }
    }
}
