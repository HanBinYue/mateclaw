package vip.mate.channel.web;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import vip.mate.agent.graph.guard.PolicyLabDiagnostics;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.agent.context.ConversationWindowManager;
import vip.mate.agent.model.AgentEntity;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.probe.ModelContextWindowResolver;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.AgentService;
import vip.mate.agent.runtime.ConversationTurnGate;
import vip.mate.approval.ApprovalWorkflowService;
import vip.mate.memory.identity.MemoryOwnerResolver;
import vip.mate.memory.event.ConversationCompletionPublisher;
import vip.mate.tool.document.preview.OfficePreviewService;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.core.service.ChatUploadLocationResolver;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Optional;

@ExtendWith(MockitoExtension.class)
class ChatControllerWorkerReadOnlyTest {
    @Test
    void replayUsesOneBlindAssessmentForBothCandidatesWithoutAccessingArchivedStream() throws Exception {
        var mapper = new ObjectMapper();
        var models = mock(ModelConfigService.class);
        var providers = mock(ModelProviderService.class);
        var windows = mock(ModelContextWindowResolver.class);
        var graph = mock(AgentGraphBuilder.class);
        var replay = new PolicyLabReplayController(conversationService, agentService, models, providers, windows,
                mock(ConversationWindowManager.class), graph, mapper, streamTracker);
        String conversation = "policy-lab-" + "e".repeat(32);
        var archive = new ConversationEntity();
        archive.setWorkspaceId(1L);
        archive.setAgentId(3L);
        when(conversationService.isConversationOwner(conversation, "tester")).thenReturn(true);
        when(conversationService.findByConversationId(conversation)).thenReturn(archive);
        var employee = new AgentEntity();
        employee.setId(3L);
        employee.setName("制度预审实验员");
        employee.setDescription("依据当前实验单据的只读事实与制度原文，独立预审差旅报销。");
        employee.setWorkspaceBasePath("demo-company-policy-review");
        employee.setAgentType("react");
        employee.setRuntimeType("native");
        employee.setWorkspaceId(1L);
        employee.setMaxIterations(14);
        when(agentService.getAgent(3L)).thenReturn(employee);

        var form = mapper.readTree("""
                {"caseId":"SY-101","form":{"employeeId":"E","tripId":"T","claimedAmountCny":25},
                "personnel":{"employeeId":"E","grade":"研究员","homeProvince":"甲省"},
                "trip":{"employeeId":"E","id":"T","status":"已批准","destination":"乙市","departureDate":"2028-01-01","returnDate":"2028-01-02"},
                "destination":{"city":"乙市","province":"乙省"}}
                """);
        var doc = mapper.createObjectNode().put("documentId", "P").put("version", "1").put("title", "补助")
                .put("validFrom", "2027-01-01").putNull("validThrough");
        String passage = "省外每人每天最高 13 元";
        var catalog = mapper.createObjectNode();
        catalog.putArray("documents").add(doc);
        String amountRule = "可申报金额须大于零，且不超过行程各日适用上限之和。";
        var policy = doc.deepCopy().put("content", "第一条　研究员省内每人每天最高 9 元，" + passage + "。\n第二条　" + amountRule);
        var args = mapper.createObjectNode().put("caseId", "SY-101");
        var snapshots = List.of(new PolicyLabReplayController.Receipt("get_review_facts", args, form),
                new PolicyLabReplayController.Receipt("search_review_policies", args, catalog),
                new PolicyLabReplayController.Receipt("read_review_policy", args.deepCopy().put("documentId", "P"), policy));
        var metadata = mapper.createObjectNode();
        var calls = metadata.putArray("toolCalls");
        for (var receipt : snapshots) {
            var entry = calls.addObject().put("toolCallId", receipt.tool()).put("success", true).put("status", "completed")
                    .put("name", "mcp_12_" + receipt.tool() + "_abcdef").put("result", receipt.result().toString());
            entry.put("arguments", receipt.arguments().toString());
        }
        var original = new MessageEntity();
        original.setRole("user");
        original.setContent("请独立预审 SY-101 的报销申请。请给出 limitCny、excessCny 和 citations。");
        var answer = new MessageEntity();
        answer.setRole("assistant");
        answer.setContent("已完成");
        answer.setMetadata(metadata.toString());
        answer.setRuntimeModel("saved-model");
        answer.setRuntimeProvider("saved-provider");
        when(conversationService.listMessages(conversation)).thenReturn(List.of(original, answer));

        var savedModel = new ModelConfigEntity();
        savedModel.setModelName("saved-model");
        var provider = new ModelProviderEntity();
        when(models.findEnabledModel("saved-provider", "saved-model")).thenReturn(savedModel);
        when(providers.isProviderEnabledAndConfigured("saved-provider")).thenReturn(true);
        when(providers.getProviderConfig("saved-provider")).thenReturn(provider);
        when(windows.resolveMaxInputTokens(provider, savedModel)).thenReturn(16000);
        ChatModel transport = mock(ChatModel.class);
        when(graph.buildRuntimeChatModel(savedModel)).thenReturn(transport);
        when(transport.getOptions()).thenReturn(OpenAiChatOptions.builder().model("saved-model").build());
        String quote = mapper.writeValueAsString(Map.of("documentId", "P", "article", "第一条", "quote", passage));
        String amount = mapper.writeValueAsString(Map.of("documentId", "P", "article", "第二条", "quote", amountRule));
        String assessment = """
                {"status":"可核定","rate":"P/第一条","adjustment":null,"statusBasis":null,"amountBasis":"P/第二条","branchIssue":""}
                """;
        when(transport.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(
                List.of(new Generation(new AssistantMessage(assessment))))));
        String visible = ",\"possibleLimitsCny\":[],\"requests\":[],\"citations\":[" + quote + "," + amount + "]}";
        var request = new PolicyLabReplayController.Request("SY-101", "saved-model", List.of(
                "{\"decision\":\"通过\",\"limitCny\":26,\"excessCny\":0" + visible,
                "{\"decision\":\"未通过\",\"limitCny\":18,\"excessCny\":7" + visible), snapshots);
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("127.0.0.1");
        http.setServerName("127.0.0.1");
        var admin = new UsernamePasswordAuthenticationToken("tester", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        admin.setDetails(17L);

        var report = replay.replay(conversation, request, 1L, admin, http).getBody();
        assertEquals(200, report.getCode(), report.getMsg());
        assertEquals(List.of("ACCEPT", "REVISE"),
                report.getData().results().stream().map(PolicyLabReplayController.Verdict::decision).toList());
        verify(transport).stream(any(Prompt.class));
        var ids = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(streamTracker, org.mockito.Mockito.atLeastOnce()).isStopRequested(ids.capture());
        assertTrue(ids.getAllValues().stream().allMatch(id -> id.startsWith("policy-replay-") && !id.equals(conversation)));
        verify(streamTracker, never()).broadcastObject(any(), any(), any());
        verify(streamTracker, never()).register(any());
    }
    @Test
    void replayMatchesStoredReceiptsInCompletionOrderAndRejectsChangedEvidence() throws Exception {
        var mapper = new ObjectMapper();
        var args = mapper.createObjectNode().put("caseId", "SY-101");
        var snapshots = new java.util.ArrayList<PolicyLabReplayController.Receipt>();
        var metadata = mapper.createObjectNode();
        var stored = metadata.putArray("toolCalls");
        for (String tool : List.of("get_review_facts", "search_review_policies", "read_review_policy")) {
            String target = "mcp_12_" + (tool.equals("search_review_policies") ? "search_review_polici" : tool) + "_abcdef";
            var result = mapper.createObjectNode().put("source", tool);
            var entry = stored.addObject().put("toolCallId", tool).put("success", true)
                    .put("status", "completed").put("result", result.toString()).put("name", target);
            entry.put("arguments", args.toString());
            snapshots.add(new PolicyLabReplayController.Receipt(tool, args, result));
        }
        java.util.Collections.swap(snapshots, 0, 1);
        var events = PolicyLabReplayController.receipts("SY-101", metadata.toString(), snapshots, mapper);
        assertEquals("search_review_policies", events.getFirst().data().get("toolCallId"));
        var changed = mapper.createObjectNode().put("source", "changed");
        snapshots.set(0, new PolicyLabReplayController.Receipt("search_review_policies", args, changed));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> PolicyLabReplayController.receipts("SY-101", metadata.toString(), snapshots, mapper));
    }

    @Mock private AgentService agentService;
    @Mock private ConversationService conversationService;
    @Mock private ApprovalWorkflowService approvalService;
    @Mock private ChatStreamTracker streamTracker;
    @Mock private ObjectMapper objectMapper;
    @Mock private ConversationCompletionPublisher completionPublisher;
    @Mock private MemoryOwnerResolver memoryOwnerResolver;
    @Mock private ChatUploadLocationResolver uploadLocationResolver;
    @Mock private OfficePreviewService officePreviewService;
    @Mock private ConversationInputQueueStore inputQueue;
    @Mock private Authentication authentication;

    private ChatController controller;
    private final ConversationTurnGate gate = new ConversationTurnGate();

    @BeforeEach
    void setUp() {
        controller = new ChatController(agentService, conversationService, approvalService,
                streamTracker, objectMapper, completionPublisher, memoryOwnerResolver,
                uploadLocationResolver, officePreviewService, inputQueue);
        ReflectionTestUtils.setField(controller, "turnGate", gate);
    }

    @Test
    void privateWebConfirmationRequiresTheRenderedReceiptAndThePreviousSavedAssistant() throws Exception {
        var drafts = new vip.mate.channel.dingtalk.DingTalkDraftConfirmations();
        ReflectionTestUtils.setField(controller, "draftConfirmations", drafts);
        var origin = vip.mate.agent.context.ChatOrigin.web("conv_hr", "alice", 1L, null, null, 17L)
                .withAgent(3L).withOriginMessageId(20L);
        var account = new UsernamePasswordAuthenticationToken("alice", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        account.setDetails(17L);
        var http = new MockHttpServletRequest();
        var conv = new ConversationEntity();
        conv.setConversationId("conv_hr"); conv.setUsername("alice"); conv.setWorkspaceId(1L); conv.setAgentId(3L);
        conv.setConversationKind(ConversationEntity.PRIVATE_WEB_KIND + 17);
        when(conversationService.findByConversationId("conv_hr")).thenReturn(conv);
        var expires = java.time.Instant.now().plusSeconds(300).toString();
        var text = "出差申请：太原\n请单独回复「确认提交」";
        var result = new ObjectMapper().writeValueAsString(Map.of("draft", Map.of("draftId", "123456ABCDEF", "expiresAt", expires),
                "confirmationPreview", Map.of("ref", "123456ABCDEF", "expiresAt", expires, "text", text)));
        drafts.begin(origin, null, java.time.Instant.now());
        drafts.observe(origin, "hr", "confirm_trip_request", result);
        var turn = drafts.turnFor(origin);
        assertEquals(text, turn.display());
        var ack = new ChatController.DraftReceipt(20L, turn.issueReceipt(21L).receipt());
        assertEquals(403, controller.acknowledgeDraft("conv_hr", ack, account, http).getCode());
        http.setAttribute(vip.mate.config.JwtAuthFilter.WEB_LOGIN_ACCOUNT, 17L);
        assertEquals(200, controller.acknowledgeDraft("conv_hr", ack, account, http).getCode());
        var previous = new MessageEntity();
        previous.setRole("assistant"); previous.setId(21L);
        when(conversationService.listMessagesBefore("conv_hr", 22L, 1)).thenReturn(List.of(previous));
        vip.mate.agent.context.ChatOrigin confirmed = ReflectionTestUtils.invokeMethod(controller, "beginPrivateTurn",
                origin.withOriginMessageId(22L), "确认提交", List.of(), false, java.time.Instant.now(), null);
        assertEquals("123456ABCDEF", confirmed.confirmedActionRef());
        assertEquals("confirm_trip_request", confirmed.confirmedActionTool());
    }

    @Test
    void policyLabRetrievalRequiresLocalAdminAndConversationOwnership() {
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("127.0.0.1");
        http.setServerName("127.0.0.1");
        String conversation = "policy-lab-" + UUID.randomUUID().toString().replace("-", "");
        String token = "a".repeat(32);
        http.addHeader("X-MateClaw-Policy-Lab-Diagnostic", token);
        http.addHeader("X-MateClaw-Policy-Lab-Case", "SY-101");
        var admin = new UsernamePasswordAuthenticationToken("admin", null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        admin.setDetails(17L);
        assertTrue(PolicyLabDiagnostics.open(
                conversation, token, "SY-101", 17L, 3L, 5L));
        var member = new UsernamePasswordAuthenticationToken("admin", null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        member.setDetails(17L);
        assertEquals(403,
                controller.takePolicyLabDiagnostics(conversation, 1L, member, http).getBody().getCode());
        http.setRemoteAddr("192.0.2.1");
        assertEquals(403,
                controller.takePolicyLabDiagnostics(conversation, 1L, admin, http).getBody().getCode());
        http.setRemoteAddr("127.0.0.1");
        when(conversationService.isConversationOwner(conversation, "admin")).thenReturn(false, true);
        var foreign = controller.takePolicyLabDiagnostics(conversation, 1L, admin, http);
        assertEquals(403, foreign.getBody().getCode());
        http.addHeader("X-Forwarded-For", "192.0.2.1");
        assertEquals(403,
                controller.takePolicyLabDiagnostics(conversation, 1L, admin, http).getBody().getCode());
        http.removeHeader("X-Forwarded-For");
        var allowed = controller.takePolicyLabDiagnostics(conversation, 1L, admin, http);
        assertEquals("no-store", allowed.getHeaders().getCacheControl());
        assertEquals("SY-101", allowed.getBody().getData().caseId());
    }

    @Test
    void rejectsWorkerBeforeRegisteringOrStartingAUserStream() {
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("worker-conversation");
        request.setMessage("try to continue");
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("worker-conversation")).thenReturn(false);

        controller.chatStream(request, 1L, authentication);

        verify(conversationService).isUserMessageAllowed("worker-conversation");
        verify(streamTracker, never()).register(any());
        verify(agentService, never()).chatStructuredStream(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsLegacyWorkerBeforeRegisteringOrStartingAUserStream() {
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("team-task-legacy");
        request.setMessage("try to continue");
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("team-task-legacy")).thenReturn(false);

        controller.chatStream(request, 1L, authentication);

        verify(conversationService).isUserMessageAllowed("team-task-legacy");
        verify(streamTracker, never()).register(any());
        verify(agentService, never()).chatStructuredStream(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsApprovalWhileAnotherProducerOwnsTheStream() {
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("busy-conversation");
        request.setMessage("/approve");
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("busy-conversation")).thenReturn(true);
        org.mockito.Mockito.lenient().when(streamTracker.isRunning("busy-conversation")).thenReturn(true);

        controller.chatStream(request, 1L, authentication);

        verify(approvalService, never()).findPendingByConversation(any());
        verify(approvalService, never()).resolveAndConsume(any(), any());
        verify(streamTracker, never()).register(any());
        verify(conversationService, never()).removeApprovalPlaceholders(any());
    }

    @Test
    void rejectsForeignConversationBeforeInspectingApproval() {
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("foreign-conversation");
        request.setMessage("/approve");
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("foreign-conversation")).thenReturn(true);
        org.mockito.Mockito.lenient().when(conversationService.conversationExists("foreign-conversation")).thenReturn(true);

        controller.chatStream(request, 1L, authentication);

        verify(approvalService, never()).findPendingByConversation(any());
        verify(streamTracker, never()).register(any());
    }

    @Test
    void synchronousChatRejectsBusyStreamBeforePersistingInput() {
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setConversationId("busy-conversation");
        request.setMessage("new request");
        when(authentication.getName()).thenReturn("alice");
        org.mockito.Mockito.lenient().when(streamTracker.isRunning("busy-conversation")).thenReturn(true);
        org.mockito.Mockito.lenient().when(agentService.chatWithUsage(any(), any(), any(), any()))
                .thenReturn(new AgentService.ChatResult("reply", 0, 0, "model", "provider"));

        controller.chat(1L, request, 1L, authentication);

        verify(conversationService, never()).getOrCreateConversation(any(), any(), any(), any());
        verify(conversationService, never()).saveMessage(any(), any(), any(), org.mockito.ArgumentMatchers.anyList());
        verify(agentService, never()).chatWithUsage(any(), any(), any(), any());
    }

    @Test
    void autonomousReservationRejectsApprovalAndRegenerationBeforeMutation() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("auto-conversation")).thenReturn(true);
        try (var autonomous = gate.tryAcquire("auto-conversation")) {
            assertNotNull(autonomous);
            ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
            request.setConversationId("auto-conversation");
            request.setMessage("/approve");
            controller.chatStream(request, 1L, authentication);
            request.setMessage("continue");
            request.setRegenerate(true);
            controller.chatStream(request, 1L, authentication);

            assertNull(gate.tryAcquire("auto-conversation"), "rejected requests must not release another owner");
        }

        verify(approvalService, never()).findPendingByConversation(any());
        verify(approvalService, never()).resolveAndConsume(any(), any());
        verify(conversationService, never()).prepareRegenerate(any());
        verify(streamTracker, never()).register(any());
        verify(agentService, never()).chatStructuredStream(any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingApprovalReleasesSetupReservation() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("idle-conversation")).thenReturn(true);
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("idle-conversation");
        request.setMessage("/approve");

        controller.chatStream(request, 1L, authentication);

        verify(approvalService).findPendingByConversation("idle-conversation");
        try (var next = gate.tryAcquire("idle-conversation")) {
            assertNotNull(next);
        }
    }

    @Test
    void idleApprovalIsConsumedWhileHoldingSetupReservation() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("idle-conversation")).thenReturn(true);
        var pending = org.mockito.Mockito.mock(vip.mate.approval.PendingApproval.class);
        when(pending.getPendingId()).thenReturn("pending-1");
        when(approvalService.findPendingByConversation("idle-conversation")).thenReturn(pending);
        when(approvalService.resolveAndConsume("pending-1", "alice")).thenAnswer(invocation -> {
            assertNull(gate.tryAcquire("idle-conversation"), "approval consumption must reserve ingress");
            return vip.mate.approval.ResolveOutcome.alreadyResolved("pending-1");
        });
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("idle-conversation");
        request.setMessage("/approve");

        controller.chatStream(request, 1L, authentication);

        verify(approvalService).resolveAndConsume("pending-1", "alice");
        try (var next = gate.tryAcquire("idle-conversation")) {
            assertNotNull(next);
        }
    }

    @Test
    void approvalCommandConsumesTheRequestedPendingInsteadOfTheOldest() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("multi-approval")).thenReturn(true);
        var requested = org.mockito.Mockito.mock(vip.mate.approval.PendingApproval.class);
        when(requested.getPendingId()).thenReturn("pending-newest");
        when(requested.getConversationId()).thenReturn("multi-approval");
        when(requested.getStatus()).thenReturn("pending");
        when(approvalService.getPending("pending-newest")).thenReturn(Optional.of(requested));
        when(approvalService.resolveAndConsume("pending-newest", "alice"))
                .thenReturn(vip.mate.approval.ResolveOutcome.alreadyResolved("pending-newest"));

        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("multi-approval");
        request.setMessage("/approve");
        request.setPendingApprovalId("pending-newest");

        controller.chatStream(request, 1L, authentication);

        verify(approvalService).getPending("pending-newest");
        verify(approvalService).resolveAndConsume("pending-newest", "alice");
        verify(approvalService, never()).findPendingByConversation(any());
    }

    @Test
    void approvalCommandRejectsPendingFromAnotherConversation() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isUserMessageAllowed("owned-conversation")).thenReturn(true);
        var foreign = org.mockito.Mockito.mock(vip.mate.approval.PendingApproval.class);
        when(foreign.getConversationId()).thenReturn("foreign-conversation");
        when(approvalService.getPending("foreign-pending")).thenReturn(Optional.of(foreign));

        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("owned-conversation");
        request.setMessage("/deny");
        request.setPendingApprovalId("foreign-pending");

        controller.chatStream(request, 1L, authentication);

        verify(approvalService, never()).resolve(any(), any(), any());
        verify(approvalService, never()).findPendingByConversation(any());
    }

    @Test
    void reconnectCanAttachWhileAutonomousTurnOwnsReservation() {
        when(authentication.getName()).thenReturn("alice");
        when(conversationService.isConversationOwner("auto-conversation", "alice")).thenReturn(true);
        ChatController.ChatStreamRequest request = new ChatController.ChatStreamRequest();
        request.setConversationId("auto-conversation");
        request.setReconnect(true);
        try (var autonomous = gate.tryAcquire("auto-conversation")) {
            assertNotNull(autonomous);
            controller.chatStream(request, 1L, authentication);
            assertNull(gate.tryAcquire("auto-conversation"));
        }

        verify(streamTracker).attach(org.mockito.ArgumentMatchers.eq("auto-conversation"), any(),
                org.mockito.ArgumentMatchers.eq(0L));
        verify(streamTracker, never()).register(any());
    }

    @Test
    void synchronousChatRejectsAutonomousReservationBeforeMutation() {
        when(authentication.getName()).thenReturn("alice");
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setConversationId("auto-conversation");
        request.setMessage("new request");
        try (var autonomous = gate.tryAcquire("auto-conversation")) {
            assertNotNull(autonomous);
            controller.chat(1L, request, 1L, authentication);
            assertNull(gate.tryAcquire("auto-conversation"));
        }

        verify(conversationService, never()).getOrCreateConversation(any(), any(), any(), any());
        verify(agentService, never()).chatWithUsage(any(), any(), any(), any());
    }
}
