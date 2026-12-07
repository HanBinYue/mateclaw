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
        drafts.begin(origin, null, Instant.now());
        drafts.observe(origin, audience, confirm, receipt(ref, expiry));
        return drafts.turnFor(origin);
    }

    @Test
    void webReceiptAndConfirmationAreBoundToTheLiveAccountConversationAndToolAudience() throws Exception {
        var web = ChatOrigin.web("conv_a", "worker", 1L, null, null, 17L).withAgent(2L).withOriginMessageId(41L);
        var props = new McpIdentityForwardProperties();
        props.getToken().setConfirmationAudiences(Set.of(audience, "other"));
        var signer = new McpIdentityForwardService(props, drafts);
        drafts.begin(web, null, Instant.now());
        assertTrue(drafts.isActiveWebTurn(web));
        drafts.observe(web, audience, confirm, receipt(ref, Instant.now().plusSeconds(300)));
        var turn = drafts.turnFor(web);
        assertEquals(text, turn.display());
        var receipt = turn.issueReceipt(141L);
        turn.finish();
        assertFalse(drafts.isActiveWebTurn(web));
        assertFalse(turn.acknowledge("stale-receipt"));
        assertNull(drafts.turnFor(web.withRequesterUserId(18L)));
        assertNull(drafts.turnFor(web.withConversationId("conv_b")));
        assertEquals("确认提交", receipt.confirmationMessage());
        assertTrue(turn.acknowledge(receipt.receipt()));
        var followup = web.withOriginMessageId(42L);
        var approved = drafts.begin(followup, "确认提交", Instant.now(), 141L);
        assertNotNull(approved);
        var signed = followup.withConfirmedActionRef(approved.ref(), approved.audience(), approved.confirmTool());
        assertEquals(ref, signer.confirmedReference(signed, audience));
        assertNull(signer.confirmedReference(signed, "other"));
        assertNull(drafts.begin(web.withOriginMessageId(43L), "确认提交", Instant.now()));
        assertNull(signer.confirmedReference(signed, audience));
    }

    @Test
    void staleButtonCannotAuthorizeANewerDraftEvenIfBothHaveBeenDisplayed() throws Exception {
        var a = ChatOrigin.web("conv_same", "owner", 1L, null, null, 17L).withAgent(2L).withOriginMessageId(10L);
        var b = a.withOriginMessageId(20L);
        Instant expiry = Instant.now().plusSeconds(300);
        drafts.begin(a, null, Instant.now());
        drafts.observe(a, audience, confirm, receipt(ref, expiry));
        var first = drafts.turnFor(a);
        first.display();
        var earlier = first.issueReceipt(11L).receipt();
        assertTrue(first.acknowledge(earlier));
        drafts.begin(b, null, Instant.now());
        drafts.observe(b, audience, confirm, receipt("B01234567890", expiry));
        var second = drafts.turnFor(b);
        second.display();
        var latest = second.issueReceipt(21L).receipt();
        assertTrue(second.acknowledge(latest));
        assertNull(drafts.claimWebButton(a, earlier, 21L, "确认提交", Instant.now()));
        assertNull(drafts.claimWebButton(b, earlier, 21L, "确认提交", Instant.now()));
        assertNull(drafts.claimWebButton(b, latest, 21L, "确认审批", Instant.now()));
        assertNull(drafts.claimWebButton(b, latest, 11L, "确认提交", Instant.now()));
        assertEquals("B01234567890", drafts.claimWebButton(b, latest, 21L, "确认提交", Instant.now()).ref());
        assertNull(drafts.claimWebButton(b, latest, 21L, "确认提交", Instant.now()));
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
            drafts.begin(origin, null, Instant.now());
            var ctx = origin.toToolContext();
            callback.call("{}", capture ? new McpToolResultCapture().attach(ctx) : ctx);
            var turn = drafts.turnFor(origin);
            assertEquals(text, turn.display());
            turn.markDelivered();
            var reply = origin.withOriginMessageId(11L);
            var confirmed = drafts.begin(reply, "确认提交", Instant.now());
            assertEquals(new DingTalkDraftConfirmations.Confirmed(ref, audience, confirm), confirmed);
            reply = reply.withConfirmedActionRef(confirmed.ref(), confirmed.audience(), confirmed.confirmTool());
            assertEquals(ref, identity.confirmedReference(reply, audience));
            assertNull(identity.confirmedReference(reply, "other"));
            assertNull(drafts.begin(origin.withOriginMessageId(12L), "确认提交", Instant.now()));
        }
    }

    @Test
    void approvalRequiresTheExactReplyToItsDeliveredPreview() throws Exception {
        var next = origin.withOriginMessageId(11L);
        String approvalRef = "E01234567890";
        String confirmApproval = "confirm_approval_decision";
        var result = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(
                receipt(approvalRef, Instant.now().plusSeconds(300)));
        result.put("confirmationMessage", "确认审批");
        result.withObject("/confirmationPreview").put("text", "驳回出差 #21\n请单独回复「确认审批」");
        for (String reply : List.of("确认提交", "确认审批")) {
            drafts.begin(origin, null, Instant.now());
            drafts.observe(origin, audience, confirmApproval, result.toString());
            var turn = drafts.turnFor(origin);
            assertEquals("驳回出差 #21\n请单独回复「确认审批」", turn.display());
            turn.markDelivered();
            var confirmed = drafts.begin(next, reply, Instant.now());
            if ("确认审批".equals(reply))
                assertEquals(new DingTalkDraftConfirmations.Confirmed(approvalRef, audience, confirmApproval), confirmed);
            else assertNull(confirmed);
        }
        var submission = offer(Instant.now().plusSeconds(300));
        submission.display();
        submission.markDelivered();
        assertNull(drafts.begin(next, "确认审批", Instant.now()));
    }

    @Test
    void acknowledgementMustPrecedeTheActualReplyAndBothMustMatchTheSameChat() throws Exception {
        var next = origin.withOriginMessageId(11L);
        Instant expiry = Instant.now().plusSeconds(300);
        assertEquals(text, offer(expiry).display());
        assertNull(drafts.begin(next, "确认提交", Instant.now()));
        var turn = offer(expiry);
        assertEquals(text, turn.display());
        turn.markDelivered();
        assertNull(drafts.begin(next.withConversationId("other"), "确认提交", Instant.now()));
        var other = new ChatOrigin(2L, "chat", "another-employee", 1L, null, 3L,
                null, false, null, "dingtalk", null, null, null).withOriginMessageId(11L);
        assertNull(drafts.begin(other, "确认提交", Instant.now()));
        assertNull(drafts.begin(next, "确认提交", Instant.now().minusSeconds(10)));
    }

    @Test
    void multipleExpiredAndSupersededDraftsCannotAuthorizeASubmission() throws Exception {
        Instant expiry = Instant.now().plusSeconds(300);
        var turn = offer(expiry);
        drafts.observe(origin, audience, "mcp_42_confirm_leave_request", receipt("A01234567890", expiry));
        assertTrue(turn.display().contains("多份草稿"));
        turn.markDelivered();
        var next = origin.withOriginMessageId(11L);
        assertNull(drafts.begin(next, "确认提交", Instant.now()));
        turn = offer(Instant.now().minusSeconds(1));
        assertTrue(turn.display().contains("过期"));
        turn.markDelivered();
        assertNull(drafts.begin(next, "确认提交", Instant.now()));
        turn = offer(expiry);
        turn.display();
        drafts.begin(next, null, Instant.now());
        turn.markDelivered(); // late acknowledgement of the superseded turn
        assertNull(drafts.begin(origin.withOriginMessageId(12L), "确认提交", Instant.now()));
    }

    @Test
    void recordsAndInputsCannotSupplyTheReference() throws Exception {
        drafts.begin(origin, null, Instant.now());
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
        assertNull(drafts.begin(reply, "确认提交", Instant.now()));

        // The same rule applies when the backend rechecks a previously confirmed draft.
        var authorized = reply.withConfirmedActionRef(ref, audience, confirm);
        drafts.observe(authorized, audience, null, json.writeValueAsString(review));
        assertEquals(message, drafts.turnFor(authorized).display());

        // No per-check reference: leave the normal business explanation to the agent.
        drafts.begin(origin, null, Instant.now());
        drafts.observe(origin, audience, confirm, "{\"submitted\":false,\"review\":{\"passed\":false}}");
        assertNull(drafts.turnFor(origin).display());
    }
}
