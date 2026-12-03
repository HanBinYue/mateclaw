package vip.mate.tool.mcp.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.channel.dingtalk.DingTalkDraftConfirmations;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DingTalkDraftConfirmationsTest {
    private final DingTalkDraftConfirmations drafts = new DingTalkDraftConfirmations();
    private final ObjectMapper json = new ObjectMapper();
    private final String audience = "hr";
    private final String prepare = "prepare_trip_request";
    private final String confirm = "mcp_42_confirm_trip_request";
    private final String ref = "C01234567890";
    private final String text = "出差申请草稿\n目的地：武汉\n请单独回复「确认提交」";
    private final ChatOrigin origin = new ChatOrigin(2L, "chat", "employee", 1L, null, 3L,
            null, false, null, "dingtalk", null, null, null).withOriginMessageId(10L);

    private String receipt(String ref, Instant expiry) throws Exception {
        return json.writeValueAsString(Map.of(
                "draft", Map.of("draftId", ref, "expiresAt", expiry.toString()),
                "confirmationPreview", Map.of("ref", ref, "expiresAt", expiry.toString(), "text", text)));
    }

    private DingTalkDraftConfirmations.Turn offer(Instant expiry) throws Exception {
        drafts.begin(origin, false, Instant.now());
        drafts.observe(origin, audience, confirm, receipt(ref, expiry));
        return drafts.turnFor(origin);
    }

    @Test
    void bothMcpCallPathsBindTheReturnedDraftToOneReplyAndAudience() throws Exception {
        var props = new McpIdentityForwardProperties();
        props.getToken().setEnabled(true);
        props.getToken().setConfirmationAudiences(Set.of(audience, "other"));
        var identity = new McpIdentityForwardService(props, drafts) {
            @Override public Optional<Injection> resolve(ToolContext ctx, String target) {
                return Optional.of(new Injection(McpIdentityForwardProperties.TOKEN_ARG, "test"));
            }
        };
        var client = mock(McpSyncClient.class);
        var descriptor = McpSchema.Tool.builder().name(prepare).description("draft")
                .inputSchema(new JacksonMcpJsonMapper(json), "{\"type\":\"object\"}").build();
        var result = new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(
                receipt(ref, Instant.now().plusSeconds(300)))), false);
        when(client.callTool(any())).thenReturn(result);
        var idCallback = new IdentityForwardingToolCallback(new ApplicationMcpToolCallback(client, descriptor), identity, audience, confirm);
        var callback = new ProgressAwareMcpToolCallback(idCallback, client, prepare, json);
        for (boolean capture : List.of(false, true)) {
            drafts.begin(origin, false, Instant.now());
            var ctx = origin.toToolContext();
            callback.call("{}", capture ? new McpToolResultCapture().attach(ctx) : ctx);
            var turn = drafts.turnFor(origin);
            assertEquals(text, turn.display());
            turn.markDelivered();
            var reply = origin.withOriginMessageId(11L);
            var confirmed = drafts.begin(reply, true, Instant.now());
            assertEquals(new DingTalkDraftConfirmations.Confirmed(ref, audience, confirm), confirmed);
            reply = reply.withConfirmedActionRef(confirmed.ref(), confirmed.audience(), confirmed.confirmTool());
            assertEquals(ref, identity.confirmedReference(reply, audience));
            assertNull(identity.confirmedReference(reply, "other"));
            assertNull(drafts.begin(origin.withOriginMessageId(12L), true, Instant.now()));
        }
    }

    @Test
    void acknowledgementMustPrecedeTheActualReplyAndBothMustMatchTheSameChat() throws Exception {
        var next = origin.withOriginMessageId(11L);
        Instant expiry = Instant.now().plusSeconds(300);
        assertEquals(text, offer(expiry).display());
        assertNull(drafts.begin(next, true, Instant.now()));
        var turn = offer(expiry);
        assertEquals(text, turn.display());
        turn.markDelivered();
        assertNull(drafts.begin(next.withConversationId("other"), true, Instant.now()));
        var other = new ChatOrigin(2L, "chat", "another-employee", 1L, null, 3L,
                null, false, null, "dingtalk", null, null, null).withOriginMessageId(11L);
        assertNull(drafts.begin(other, true, Instant.now()));
        assertNull(drafts.begin(next, true, Instant.now().minusSeconds(10)));
    }

    @Test
    void multipleExpiredAndSupersededDraftsCannotAuthorizeASubmission() throws Exception {
        Instant expiry = Instant.now().plusSeconds(300);
        var turn = offer(expiry);
        drafts.observe(origin, audience, "mcp_42_confirm_leave_request", receipt("A01234567890", expiry));
        assertTrue(turn.display().contains("多份草稿"));
        turn.markDelivered();
        var next = origin.withOriginMessageId(11L);
        assertNull(drafts.begin(next, true, Instant.now()));
        turn = offer(Instant.now().minusSeconds(1));
        assertTrue(turn.display().contains("过期"));
        turn.markDelivered();
        assertNull(drafts.begin(next, true, Instant.now()));
        turn = offer(expiry);
        turn.display();
        drafts.begin(next, false, Instant.now());
        turn.markDelivered(); // late acknowledgement of the superseded turn
        assertNull(drafts.begin(origin.withOriginMessageId(12L), true, Instant.now()));
    }

    @Test
    void recordsAndInputsCannotSupplyTheReference() throws Exception {
        drafts.begin(origin, false, Instant.now());
        String result = receipt(ref, Instant.now().plusSeconds(300));
        drafts.observe(origin, audience, null, result); // The callback for a records query has no paired submit tool.
        drafts.observe(origin.withOriginMessageId(1L), audience, confirm, result);
        drafts.observe(origin, audience, confirm, result.replace("\"ref\":\"" + ref, "\"ref\":\"A01234567890"));
        assertNull(drafts.turnFor(origin).display());
    }

    @Test
    void failedReviewIsDeliveredVerbatimAndNeverAuthorizesASubmit() throws Exception {
        String message = "未通过 · 核定为省外（依据《差旅补助报销细则》1.0 第三条）";
        var review = Map.of("submitted", false, "review", Map.of("passed", false), "reviewMessage", message);
        var turn = offer(Instant.now().plusSeconds(300));
        drafts.observe(origin, audience, confirm, json.writeValueAsString(review));
        assertEquals(message, turn.display());
        turn.markDelivered();
        var reply = origin.withOriginMessageId(11L);
        assertNull(drafts.begin(reply, true, Instant.now()));

        // The same rule applies when the backend rechecks a previously confirmed draft.
        var authorized = reply.withConfirmedActionRef(ref, audience, confirm);
        drafts.observe(authorized, audience, null, json.writeValueAsString(review));
        assertEquals(message, drafts.turnFor(authorized).display());

        // No per-check reference: leave the normal business explanation to the agent.
        drafts.begin(origin, false, Instant.now());
        drafts.observe(origin, audience, confirm, "{\"submitted\":false,\"review\":{\"passed\":false}}");
        assertNull(drafts.turnFor(origin).display());
    }
}
