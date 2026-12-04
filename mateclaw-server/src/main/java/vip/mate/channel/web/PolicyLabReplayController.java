package vip.mate.channel.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.agent.AgentService;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.context.ConversationWindowManager;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.graph.guard.PolicyLabDiagnostics;
import vip.mate.agent.graph.guard.TaskFinalizationCoordinator;
import vip.mate.agent.graph.state.ActionExecutionLedger;
import vip.mate.agent.runtime.state.RunState;
import vip.mate.common.result.R;
import vip.mate.llm.probe.ModelContextWindowResolver;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.MessageEntity;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import static vip.mate.agent.graph.state.MateClawStateKeys.*;

/** Paired local experiment on the original persisted evidence. Does not start a chat or execute any tool. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/chat/policy-lab/diagnostics")
public class PolicyLabReplayController {
    private final ConversationService conversations;
    private final AgentService agents;
    private final ModelConfigService models;
    private final ModelProviderService providers;
    private final ModelContextWindowResolver windows;
    private final ConversationWindowManager defaultWindow;
    private final AgentGraphBuilder graph;
    private final ObjectMapper json;
    private final ChatStreamTracker streamTracker;
    private final Semaphore slot = new Semaphore(1);

    public record Receipt(String tool, JsonNode arguments, JsonNode result) {}
    public record Request(String caseId, String model, List<String> candidates, List<Receipt> receipts) {}
    public record Verdict(String decision, String reason) {}
    public record Report(String model, String provider, List<Verdict> results) {}

    @PostMapping("/{conversationId}/replay")
    public ResponseEntity<R<Report>> replay(@PathVariable String conversationId, @RequestBody Request request,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspace, Authentication auth,
            HttpServletRequest http) {
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (!ChatController.localPolicyLabAdmin(http, workspace, auth)
                || !conversationId.matches("policy-lab-[0-9a-f]{32}")
                || !conversations.isConversationOwner(conversationId, auth.getName())) {
            return response.body(R.fail(403, "无权回放该实验会话。"));
        }
        if (!slot.tryAcquire()) return response.body(R.fail(409, "已有实验核验回放正在运行。"));
        try {
            return response.body(R.ok(review(conversationId, request, auth)));
        } catch (IllegalArgumentException | JsonProcessingException failure) {
            String message = failure instanceof JsonProcessingException ? "原会话工具回执未保留可核对的完整 JSON。" : failure.getMessage();
            return response.body(R.fail(422, message));
        } finally {
            slot.release();
        }
    }

    private Report review(String conversationId, Request request, Authentication auth) throws JsonProcessingException {
        require(request != null && request.caseId() != null && request.caseId().matches("SY-10[123]")
                && request.candidates() != null && request.candidates().size() == 2
                && request.candidates().stream().allMatch(s -> "AVAILABLE".equals(PolicyLabDiagnostics.candidateStatus(s)))
                && !request.candidates().getFirst().equals(request.candidates().getLast()), "回放需要两份不同的实验候选业务 JSON。");
        var conversation = conversations.findByConversationId(conversationId);
        require(conversation != null && Long.valueOf(1).equals(conversation.getWorkspaceId()) && conversation.getAgentId() != null,
                "未找到工作区 1 的原实验会话。");
        var employee = agents.getAgent(conversation.getAgentId());
        require(ChatController.isPolicyLabEmployee(employee), "原会话不属于制度预审实验员。");
        var messages = conversations.listMessages(conversationId);
        var original = messages.stream().filter(message -> "user".equals(message.getRole())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到原实验首轮提问。"));
        MessageEntity answer = null;
        for (var message : messages.subList(messages.indexOf(original) + 1, messages.size())) {
            if ("user".equals(message.getRole())) break;
            if ("assistant".equals(message.getRole()) && message.getContent() != null && !message.getContent().isBlank()) {
                answer = message;
            }
        }
        require(answer != null, "原实验首轮没有可核对的已保存答复。");
        String objective = original.getContent();
        require(objective != null && objective.startsWith("请独立预审 " + request.caseId() + " 的报销申请。"),
                "原任务不属于指定实验样本。");
        String provider = answer.getRuntimeProvider();
        require(provider != null && !provider.isBlank() && Objects.equals(request.model(), answer.getRuntimeModel())
                && request.model() != null && !request.model().isBlank(), "无法确认原首答的模型和供应商。");
        var model = models.findEnabledModel(provider, request.model());
        require(model != null && providers.isProviderEnabledAndConfigured(provider),
                "原模型或供应商已停用或未配置，无法按原配置核验。");
        var events = receipts(request.caseId(), answer.getMetadata(), request.receipts(), json);
        var ledger = ActionExecutionLedger.fromEvents(events);
        // Replay has no persisted user message. It must not append diagnostic rounds
        // to an in-flight capture registered for the original message and conversation.
        var origin = ChatOrigin.web(conversationId, auth.getName(), 1L, employee.getWorkspaceBasePath(), null,
                (Long) auth.getDetails()).withAgent(employee.getId());
        var input = Map.<String,Object>of(USER_MESSAGE, objective, AGENT_ID, employee.getId().toString(),
                WORKSPACE_BASE_PATH, employee.getWorkspaceBasePath(), CONVERSATION_ID, conversationId,
                CHAT_ORIGIN, origin, PENDING_EVENTS, events, ACTION_EXECUTION_LEDGER, ledger);
        Integer configuredWindow = windows.resolveMaxInputTokens(providers.getProviderConfig(provider), model);
        int window = configuredWindow == null ? defaultWindow.getDefaultMaxInputTokens() : configuredWindow;
        require(window > 0, "未能解析原模型上下文窗口。");
        var chat = graph.buildRuntimeChatModel(model);
        // The model transport checks cancellation even for silent calls. Keep the replay
        // independent of the archived chat's cancellation state and SSE subscribers.
        String replayId = "policy-replay-" + UUID.randomUUID();
        var coordinator = new TaskFinalizationCoordinator(new NodeStreamingChatHelper(streamTracker), null);
        var batch = new TaskFinalizationCoordinator.PolicyLabReplayBatch();
        List<Verdict> results = new ArrayList<>();
        for (String draft : request.candidates()) {
            var result = coordinator.review(chat, replayId, objective, draft, ledger, "", window, 0,
                    employee.getMaxIterations() == null ? 0 : employee.getMaxIterations(), 0, true,
                    new RunState(input), batch).result();
            results.add(new Verdict(result.outcome().name(), result.reason()));
        }
        return new Report(model.getModelName(), provider, List.copyOf(results));
    }

    private static final Pattern MCP = Pattern.compile("mcp_[0-9]+_(get_review_facts|read_review_policy|search_review_polici(?:es)?)_[a-z0-9]+");

    static List<GraphEventPublisher.GraphEvent> receipts(String caseId, String metadata, List<Receipt> snapshots,
            ObjectMapper mapper) throws JsonProcessingException {
        require(metadata != null && snapshots != null && snapshots.size() >= 3 && snapshots.size() <= 16,
                "缺少原会话的三类工具回执或回执数量超限。");
        JsonNode calls = decoded(mapper.readTree(metadata), mapper).path("toolCalls");
        require(calls.isArray() && calls.size() == snapshots.size(), "持久化回执数量与原报告不一致。");
        // The parallel batch starts in a different order than it completes. Match the complete
        // semantic inputs/outputs one-to-one, then reconstruct the report's completion order.
        List<JsonNode> remaining = new ArrayList<>();
        calls.forEach(remaining::add);
        Set<String> kinds = new HashSet<>();
        Set<String> ids = new HashSet<>();
        List<GraphEventPublisher.GraphEvent> events = new ArrayList<>();
        for (Receipt snapshot : snapshots) {
            require(snapshot != null && snapshot.arguments() != null && caseId.equals(snapshot.arguments().path("caseId").asText())
                    && snapshot.result() != null && snapshot.result().isObject(), "存档工具回执与实验单据不匹配。");
            boolean found = false;
            for (var it = remaining.iterator(); it.hasNext();) {
                JsonNode call = it.next();
                String name = call.path("name").asText();
                JsonNode args = decoded(call.get("arguments"), mapper);
                String target = name;
                if ("tool_call".equals(name)) {
                    target = args.path("toolName").asText();
                    args = decoded(args.get("arguments"), mapper);
                }
                var match = MCP.matcher(target);
                if (!match.matches()) continue;
                String tool = match.group(1).startsWith("search_review_polici") ? "search_review_policies" : match.group(1);
                if (!tool.equals(snapshot.tool()) || !args.equals(snapshot.arguments())) continue;
                String raw = call.path("result").textValue();
                if (raw == null || raw.length() > 65536 || !call.path("success").asBoolean(false)
                        || !"completed".equals(call.path("status").asText())) continue;
                JsonNode result = mapper.readTree(raw);
                if (result != null && result.isArray() && result.size() == 1) result = decoded(result.get(0).get("text"), mapper);
                if (!snapshot.result().equals(result)) continue;
                String id = call.path("toolCallId").asText();
                require(!id.isBlank() && ids.add(id), "持久化回执的工具调用标识缺失或重复。");
                events.add(new GraphEventPublisher.GraphEvent(GraphEventPublisher.EVENT_TOOL_COMPLETE,
                        Map.of("toolCallId", id, "toolName", target, "result", raw, "success", true), events.size() + 1L));
                kinds.add(tool);
                it.remove();
                found = true;
                break;
            }
            require(found, "无法用原会话的成功调用、参数和完整返回值核实报告中的工具回执。");
        }
        require(kinds.size() == 3, "缺少单据、目录或制度原文回执。");
        return List.copyOf(events);
    }

    private static JsonNode decoded(JsonNode value, ObjectMapper mapper) throws JsonProcessingException {
        if (value != null && value.isTextual()) value = mapper.readTree(value.textValue());
        return value == null || value.isNull() ? mapper.createObjectNode() : value;
    }

    private static void require(boolean satisfied, String message) {
        if (!satisfied) throw new IllegalArgumentException(message);
    }
}
