package vip.mate.agent.graph.guard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.graph.state.ActionExecutionLedger;
import vip.mate.agent.graph.state.MateClawStateKeys;
import vip.mate.agent.runtime.state.RunState;
import vip.mate.llm.chatmodel.ThinkingLevelHolder;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskFinalizationCoordinatorTest {
    private static ActionExecutionLedger policyReceipts(String rateText, String amountText) {
        String form = """
                {"caseId":"SY-101","form":{"employeeId":"E","tripId":"T","claimedAmountCny":25},
                 "personnel":{"employeeId":"E","grade":"研究员","homeProvince":"甲省"},
                 "trip":{"employeeId":"E","id":"T","status":"已批准","destination":"乙市","departureDate":"2028-01-01","returnDate":"2028-01-02"},
                 "destination":{"city":"乙市","province":"乙省"}}
                """;
        String fields = "\"documentId\":\"P\",\"version\":\"7\",\"title\":\"补助\",\"validFrom\":\"2027-01-01\",\"validThrough\":null";
        return ActionExecutionLedger.fromEvents(List.of(
                GraphEventPublisher.toolComplete("F", "get_review_facts", form, true),
                GraphEventPublisher.toolComplete("C", "search_review_policies", "{\"documents\":[{" + fields + "}]}", true),
                GraphEventPublisher.toolComplete("P", "read_review_policy", "{" + fields
                        + ",\"content\":\"第一条　" + rateText + "\\n\\n第四条　" + amountText + "\"}", true)));
    }

    @Test void policyLabSeparatesOutputContractsAndDiagnosesMalformedAssessment() {
        var receipts = policyReceipts("研究员省内每人每天最高 9 元，省外每人每天最高 13 元。", "须核对申报金额。");
        String evidence = VerifierEvidence.render(receipts.projectAnswerFacts(12000).text());
        String businessTask = "请独立预审 SY-101 的报销申请。仅按适用制度核定。";
        String objective = businessTask + "\r\n为便于验收，只输出一个 JSON 对象，不附加其他建议或说明。字段如下：\r\n"
                + "limitCny、excessCny、citations 供申请人查看。";
        var state = new RunState(Map.of(MateClawStateKeys.WORKSPACE_BASE_PATH, "demo-company-policy-review"));
        var reviewer = PolicyLabAnswerReview.forRequest(state, objective, "", evidence, 0);
        assertNotNull(reviewer);
        String prompt = reviewer.promptData(objective, evidence);
        assertTrue(prompt.contains(businessTask));
        assertFalse(prompt.contains("供申请人查看"));
        assertTrue(prompt.contains("\"P/第一条\""));
        String assessment = """
                {"status":"可核定","rate":"P/第一条","adjustment":null,"statusBasis":null,"amountBasis":"P/第四条","branchIssue":"","adjustmentWhen":null}
                """.strip();
        String fence = "`".repeat(3);
        var fenced = fence + "JSON\n" + assessment + "\n" + fence;
        var acceptedFormat = reviewer.evaluate(fenced);
        assertEquals(TaskFinalizationGate.ParseFailureCode.NONE, acceptedFormat.failure());
        // A well-formed, evidence-based selection alone cannot publish a missing candidate.
        assertEquals(TaskFinalizationGate.Outcome.REVISE, acceptedFormat.verdict().decision());
        for (String malformed : List.of(assessment + assessment, "附注\n" + fenced,
                assessment.replace("\"rate\":", "\"rate\":null,\"rate\":"))) {
            assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_ASSESSMENT_JSON, reviewer.evaluate(malformed).failure());
        }
        assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_BUSINESS_ANSWER,
                reviewer.evaluate("{\"decision\":\"待补充\",\"citations\":[]}").failure());
        assertTrue(TaskFinalizationCoordinator.incompleteAnswer("POLICY_BUSINESS_ANSWER").contains("诊断码：POLICY_BUSINESS_ANSWER"));
        assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_ASSESSMENT_FIELDS, reviewer.evaluate("{}").failure());
        assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_ASSESSMENT_STATUS,
                reviewer.evaluate(assessment.replace("可核定", "未通过")).failure());
        assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_ASSESSMENT_TYPES,
                reviewer.evaluate(assessment.replace("\"P/第一条\"", "{}")).failure());
        assertEquals(TaskFinalizationGate.ParseFailureCode.POLICY_ASSESSMENT_DIRECTION,
                reviewer.evaluate(assessment.replace("\"adjustmentWhen\":null", "\"adjustmentWhen\":\"ifYes\"")).failure());
    }

    @Test void policyLabBlindReviewUsesSameEvidenceForBothDrafts() {
        String rateText = "研究员省内每人每天最高 9 元，省外每人每天最高 13 元。";
        String amountText = "可申报金额须大于零，且不超过行程各日适用上限之和。";
        var receipts = policyReceipts(rateText, amountText);
        String ref = "{\"documentId\":\"P\",\"article\":\"第一条\",\"quote\":\"" + rateText + "\"}";
        String amountRef = "{\"documentId\":\"P\",\"article\":\"第四条\",\"quote\":\"" + amountText + "\"}";
        String assessment = "{\"status\":\"可核定\",\"rate\":\"P/第一条\",\"adjustment\":null,\"statusBasis\":null,"
                + "\"amountBasis\":\"P/第四条\",\"branchIssue\":\"\"}";
        String answerFields = ",\"possibleLimitsCny\":[],\"requests\":[],\"citations\":[" + ref + "," + amountRef + "]}";
        String good = "{\"decision\":\"通过\",\"limitCny\":26,\"excessCny\":0" + answerFields;
        String bad = "{\"decision\":\"未通过\",\"limitCny\":18,\"excessCny\":7" + answerFields;
        var prompts = new ArrayList<String>();
        var observation = new java.util.concurrent.atomic.AtomicReference<>(assessment);
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            prompts.add(((Prompt)call.getArgument(1)).getContents());
            return result(observation.get());
        });
        var state = new RunState(Map.of(MateClawStateKeys.WORKSPACE_BASE_PATH, "demo-company-policy-review"));
        String objective = "请独立预审 SY-101 的报销申请。请给出 limitCny、excessCny 和 citations。";
        java.util.function.Function<String, TaskFinalizationGate.Result> reviewDraft = draft ->
                coordinator.review(model, "test", objective, draft, receipts, "private candidate hint", 16000,
                        0, 10, 0, true, state).result();
        String joinedRate = "省内每人每天最高 9 元；省外每人每天最高 13 元";
        String joinedAmount = "可申报金额须大于零；各日适用上限之和";
        String badQuotes = good.replace(rateText, joinedRate).replace(amountText, joinedAmount);
        var local = coordinator.review(model, "test", objective, badQuotes, receipts, "", 16000, 0, 10, 0, true, state);
        assertEquals(TaskFinalizationGate.Outcome.REVISE, local.result().outcome());
        assertEquals(0, local.calls());
        assertTrue(local.result().reason().contains("citations[0].quote P/第一条 的「" + joinedRate + "」"));
        assertTrue(local.result().reason().contains("citations[1].quote P/第四条 的「" + joinedAmount + "」"));
        var exhausted = coordinator.review(model, "test", objective, badQuotes, receipts, "", 16000,
                TaskFinalizationGate.MAX_CORRECTIVE_ATTEMPTS, 10, 0, true, state);
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, exhausted.result().outcome());
        assertTrue(exhausted.result().reason().contains("CORRECTION_LIMIT"));
        verify(helper, never()).streamCallSilent(any(), any(), anyString(), anyString());
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, reviewDraft.apply(good).outcome());
        assertEquals(TaskFinalizationGate.Outcome.REVISE, reviewDraft.apply(bad).outcome());
        assertEquals(prompts.get(0), prompts.get(1));
        assertFalse(prompts.getFirst().contains("private candidate hint"));
        assertFalse(prompts.getFirst().contains("\"limitCny\":26"));
        assertFalse(prompts.getFirst().contains("\"decision\":\"通过\""));
        assertFalse(prompts.getFirst().contains("\"excessCny\":0"));
        assertEquals(TaskFinalizationGate.Outcome.REVISE,
                reviewDraft.apply(good.replace(rateText, "研究员省内每人每天最高 9 元")).outcome());
        assertEquals(TaskFinalizationGate.Outcome.REVISE, reviewDraft.apply(good.replace(ref + ",", "")).outcome());
        assertTrue(prompts.stream().allMatch(prompts.getFirst()::equals));
        observation.set(assessment.replace("P/第一条", "P/第四条"));
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, reviewDraft.apply(good).outcome());
        observation.set(assessment.replace("P/第一条", "伪造/第一条"));
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, reviewDraft.apply(good).outcome());
    }

    @Test void hostMealClaimRequiresEvidenceEvenIfReviewerOmitsTheCondition() throws Exception {
        var json = new ObjectMapper();
        var form = json.readTree("""
                {"caseId":"SY-103","form":{"employeeId":"E","tripId":"T","claimedAmountCny":100},
                 "personnel":{"employeeId":"E","grade":"普通员工","homeProvince":"甲省"},
                 "trip":{"employeeId":"E","id":"T","status":"已批准","destination":"乙市","departureDate":"2026-11-26","returnDate":"2026-11-26"},
                 "destination":{"city":"乙市","province":"乙省"},"attachments":[]}
                """);
        var rate = "普通员工省内每人每天最高 80 元，省外每人每天最高 120 元。";
        var amount = "可申报金额须大于零，且不超过行程各日适用上限之和。";
        var factor = "主办方承担当日全部伙食费用的，当日补助上限按第三条对应标准的 40% 核定。";
        var material = "申请人应提供会务安排或用餐说明，说明主办方是否承担全部伙食费用；情况未明确时，应补充该信息后核定。";
        var doc = json.createObjectNode().put("documentId","P").put("version","2").put("title","伙食补助")
                .put("validFrom","2026-01-01").putNull("validThrough");
        var catalog = json.createObjectNode();
        catalog.putArray("documents").add(doc);
        var policy = doc.deepCopy().put("content","第三条　" + rate + "\n第四条　" + amount + "\n第六条　" + factor + material);
        var evidence = json.createObjectNode();
        var calls = evidence.putArray("successfulSubstantiveCalls");
        for (var data : List.of(form, catalog, policy)) calls.addObject().put("resultComplete",true).set("resultSummary",data);

        var definite = json.createObjectNode().put("decision","通过").put("limitCny",120).put("excessCny",0);
        definite.putArray("possibleLimitsCny");
        definite.putArray("requests");
        var citations = definite.putArray("citations");
        citations.addObject().put("documentId","P").put("article","第三条").put("quote",rate);
        citations.addObject().put("documentId","P").put("article","第四条").put("quote",amount);
        citations.addObject().put("documentId","P").put("article","第六条").put("quote",factor);
        var discounted = definite.deepCopy().put("decision","未通过").put("limitCny",48).put("excessCny",52);
        var pending = definite.deepCopy().put("decision","待补充").putNull("limitCny").putNull("excessCny");
        pending.putArray("possibleLimitsCny").add(120).add(48);
        var request = pending.putArray("requests").addObject().put("documentId","P").put("article","第六条")
                .put("quote",material).put("question","本次会议的主办方是否承担了 2026-11-26 当日的全部伙食费用？");
        for (var side : List.of("ifYes","ifNo")) request.putObject(side).put("limitCny","ifYes".equals(side) ? 48 : 120)
                .putNull("eligible").put("requiredDocument","会务安排或用餐说明（说明主办方是否承担全部伙食费用）");
        var settled = json.createObjectNode().put("status","可核定").put("rate","P/第三条").putNull("adjustment")
                .putNull("statusBasis").put("amountBasis","P/第四条").put("branchIssue","").putNull("adjustmentWhen");
        var applied = settled.deepCopy().put("adjustment","P/第六条");
        var uncertain = applied.deepCopy().put("status","待补充").put("statusBasis","P/第六条").put("adjustmentWhen","ifYes")
                .put("branchIssue","待补问分支不应要求提供会务安排或用餐说明。");
        var state = new RunState(Map.of(MateClawStateKeys.WORKSPACE_BASE_PATH, "demo-company-policy-review"));
        String objective = "请独立预审 SY-103 的报销申请。请给出 limitCny、excessCny 和 citations。";
        BiFunction<JsonNode, JsonNode, TaskFinalizationGate.Outcome> outcome = (draft, observation) -> {
            var reviewer = PolicyLabAnswerReview.forRequest(state, objective, draft.toString(), evidence.toString(), 0);
            var verdict = reviewer.evaluate(observation.toString()).verdict();
            return verdict == null ? TaskFinalizationGate.Outcome.INCOMPLETE : verdict.decision();
        };

        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, outcome.apply(pending, uncertain));
        String standard = pending.toPrettyString();
        assertEquals(standard, TaskFinalizationCoordinator.canonicalPolicyCandidate(state, objective, standard));
        var nested = pending.deepCopy();
        var yes = (ObjectNode) nested.at("/requests/0/ifYes");
        var no = (ObjectNode) nested.at("/requests/0/ifNo");
        yes.putNull("ifNo");
        no.putNull("ifYes");
        String raw = nested.toString();
        var canonical = json.readTree(TaskFinalizationCoordinator.canonicalPolicyCandidate(state, objective, raw));
        assertEquals(pending, canonical);
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, outcome.apply(canonical, uncertain));
        assertEquals(raw, TaskFinalizationCoordinator.canonicalPolicyCandidate(new RunState(), objective, raw));
        assertEquals(raw, TaskFinalizationCoordinator.canonicalPolicyCandidate(state, "普通对话", raw));
        var missing = no.deepCopy();
        missing.remove("eligible");
        for (ObjectNode invalid : List.of(no.deepCopy().put("ifYes", true), no.deepCopy().putNull("extra"), missing)) {
            var draft = nested.deepCopy();
            ((ObjectNode) draft.at("/requests/0")).set("ifNo", invalid);
            assertEquals(draft.toString(), TaskFinalizationCoordinator.canonicalPolicyCandidate(state, objective, draft.toString()));
        }
        yes.put("limitCny",120);
        var wrongAmount = json.readTree(TaskFinalizationCoordinator.canonicalPolicyCandidate(state, objective, nested.toString()));
        assertEquals(TaskFinalizationGate.Outcome.REVISE, outcome.apply(wrongAmount, uncertain));
        assertEquals(TaskFinalizationGate.Outcome.REVISE, outcome.apply(definite, settled));
        assertEquals(TaskFinalizationGate.Outcome.REVISE, outcome.apply(discounted, applied));
        var unrelated = pending.deepCopy();
        ((ObjectNode) unrelated.path("requests").get(0)).put("question","主办方是否支付了当日的全部住宿费？");
        assertNotEquals(TaskFinalizationGate.Outcome.ACCEPT, outcome.apply(unrelated, uncertain.put("branchIssue","")));
        ((ObjectNode) request.get("ifNo")).put("requiredDocument","会务安排或用餐说明（另需领导签字）");
        assertEquals(TaskFinalizationGate.Outcome.REVISE, outcome.apply(pending, uncertain));
        var attachments = (ArrayNode) form.get("attachments");
        for (String content : List.of("本次会议已安排住宿。", "假设主办方已承担当日全部伙食费用。", "主办方仅承担当日午餐费用。")) {
            attachments.removeAll().addObject().put("content", content);
            assertNotEquals(TaskFinalizationGate.Outcome.ACCEPT, outcome.apply(discounted, applied), content);
        }
        attachments.removeAll().addObject().put("content", "当日早餐、午餐、晚餐全部由主办方统一提供并支付，参会人员无需另付餐费。");
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, outcome.apply(discounted, applied));
    }

    @Test void policyLabCapturesOnlyTheBoundMessageIncludingTheFinalRejectedRound() {
        String conversation = "policy-lab-" + UUID.randomUUID().toString().replace("-", "");
        String token = "7".repeat(32);
        String caseId = "SY-101";
        var origin = vip.mate.agent.context.ChatOrigin.web(conversation, "alice", 1L, null, null, 7L)
                .withAgent(11L).withOriginMessageId(29L);
        assertTrue(PolicyLabDiagnostics.open(conversation, token, caseId, 7L, 11L, 29L));
        assertFalse(PolicyLabDiagnostics.open(conversation, "8".repeat(32), caseId, 7L, 11L, 30L));
        var wrongTurn = new RunState(Map.of(MateClawStateKeys.CHAT_ORIGIN, origin.withOriginMessageId(30L)));
        PolicyLabDiagnostics.record(conversation, wrongTurn, "other turn", null, null, "INCOMPLETE", "CHECKER_ERROR");
        String reason = "CALCULATION: compare the claimed amount with the stated limit";
        when(helper.streamCallSilent(any(), any(), anyString(), anyString()))
                .thenReturn(result(json("REVISE", "[]").replace("checked", reason)));
        var state = new RunState(Map.of(MateClawStateKeys.CHAT_ORIGIN, origin));
        String draft = "{\"decision\":\"通过\",\"excessCny\":0}";
        var review = coordinator.review(model, conversation, "objective", draft, ledger, "", 16000,
                TaskFinalizationGate.MAX_CORRECTIVE_ATTEMPTS, 10, 0, true, state);
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, review.result().outcome());
        String fenced = "`".repeat(3) + "JSON\n" + draft + "\n" + "`".repeat(3);
        PolicyLabDiagnostics.record(conversation, state, fenced, null, null, "INCOMPLETE", "INVALID_VERDICT");
        List<String> invalid = List.of("free text", "{\"other\":1}", "{\"decision\":1,\"decision\":2}",
                draft + draft, "{\"decision\":\"<think>sensitive</think>\"}");
        for (String text : invalid) {
            PolicyLabDiagnostics.record(conversation, state, text, null, null, "INCOMPLETE", "INVALID_VERDICT");
        }
        assertNull(PolicyLabDiagnostics.take(conversation, token, caseId, 12L));
        assertNull(PolicyLabDiagnostics.take(conversation, "0".repeat(32), caseId, 7L));
        assertNull(PolicyLabDiagnostics.take(conversation, token, "SY-102", 7L));
        var report = PolicyLabDiagnostics.take(conversation, token, caseId, 7L);
        assertEquals(2 + invalid.size(), report.rounds().size());
        assertEquals(new PolicyLabDiagnostics.Round(draft, "AVAILABLE", "REVISE", reason,
                "CALCULATION", "INCOMPLETE", "CORRECTION_LIMIT"), report.rounds().getFirst());
        assertEquals(fenced, report.rounds().get(1).candidate());
        for (var round : report.rounds().subList(2, report.rounds().size())) {
            assertNull(round.candidate());
            assertEquals("NON_BUSINESS_JSON", round.candidateStatus());
            assertNull(round.reason());
        }
        assertNull(PolicyLabDiagnostics.take(conversation, token, caseId, 7L));
    }

    @Test void blindCaptureKeepsOnlyOriginalAnswerAndItsCompletedTools() {
        String caseId = "a".repeat(32);
        String conversation = "policy-blind-" + caseId;
        String token = "b".repeat(32);
        assertFalse(PolicyLabDiagnostics.validRequest("policy-lab-" + caseId, token, caseId));
        assertFalse(PolicyLabDiagnostics.validRequest(conversation, token, "c".repeat(32)));
        assertTrue(PolicyLabDiagnostics.open(conversation, token, caseId, 7L, 11L, 29L));
        var origin = vip.mate.agent.context.ChatOrigin.web(conversation, "alice", 1L, null, null, 7L)
                .withAgent(11L).withOriginMessageId(29L);
        var wrong = new RunState(Map.of(MateClawStateKeys.CHAT_ORIGIN, origin.withOriginMessageId(30L)));
        var state = new RunState(Map.of(MateClawStateKeys.CHAT_ORIGIN, origin));
        PolicyLabDiagnostics.captureBlindDraft(conversation, wrong, "Other message", false, ActionExecutionLedger.empty());
        var evidence = ActionExecutionLedger.fromEvents(List.of(GraphEventPublisher.toolComplete("read-1","read_policy","policy",true)));
        PolicyLabDiagnostics.captureBlindDraft(conversation, state, "Original", false, evidence);
        PolicyLabDiagnostics.captureBlindDraft(conversation, state, "After feedback", false, ActionExecutionLedger.empty());
        assertNull(PolicyLabDiagnostics.take(conversation, token, caseId, 12L));
        var first = PolicyLabDiagnostics.take(conversation, token, caseId, 7L).firstDraft();
        assertEquals("Original", first.text());
        assertEquals(List.of(new PolicyLabDiagnostics.CapturedCall("read-1", "read_policy", true)), first.calls());
        assertNull(PolicyLabDiagnostics.take(conversation, token, caseId, 7L));
    }

    final NodeStreamingChatHelper helper=mock(NodeStreamingChatHelper.class);
    final ChatModel model=mock(ChatModel.class);
    final TaskFinalizationCoordinator coordinator=new TaskFinalizationCoordinator(helper,null);
    final ActionExecutionLedger ledger=ActionExecutionLedger.fromEvents(List.of(GraphEventPublisher.toolComplete("f","calculate","missing language",false)));
    static String json(String decision,String claims){return "{\"decision\":\""+decision+"\",\"taskComplete\":true,\"remainingWork\":false,\"failedCallCount\":1,\"recoveryClaims\":"+claims+",\"reason\":\"" + ("ACCEPT".equals(decision) ? "" : "checked") + "\"}";}
    NodeStreamingChatHelper.StreamResult result(String text){return new NodeStreamingChatHelper.StreamResult(text,"checker thinking",null,List.of(),false,7,3,false,null,NodeStreamingChatHelper.ErrorType.NONE,false,2,1,1);}
    TaskFinalizationCoordinator.Review review(int window,int attempts,int used){return coordinator.review(model,"c","Calculate all stages","candidate",ledger,"untrusted progress",window,attempts,10,used,true,new RunState());}
    @Test void reasoningTokenExhaustionRetriesOnceWithConfiguredBudget() {
        var defaults = OpenAiChatOptions.builder().model("sensenova-6.8-flash-lite").maxTokens(8192).build();
        when(model.getDefaultOptions()).thenReturn(defaults);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            Prompt prompt = call.getArgument(1);
            assertEquals("off", ThinkingLevelHolder.get());
            assertTrue(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().isEmpty());
            if (calls.getAndIncrement() == 0) {
                assertEquals(1024, prompt.getOptions().getMaxTokens());
                return new NodeStreamingChatHelper.StreamResult("", "Reviewing all fifteen forecast days", null,
                        List.of(), false, 10, 1024, true, "thinking_token_limit",
                        NodeStreamingChatHelper.ErrorType.NONE, false, 2, 0, 1024);
            }
            assertEquals(8192, prompt.getOptions().getMaxTokens());
            return result(json("ACCEPT", "[]"));
        });
        var check = review(16000, 0, 0);
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, check.result().outcome());
        assertEquals(2, check.calls());
        assertEquals(17, check.usage().promptTokens());
        assertEquals(1027, check.usage().completionTokens());
        assertEquals(4, check.usage().cacheReadTokens());
        assertEquals(1025, check.usage().reasoningTokens());
        assertEquals(8192, defaults.getMaxTokens());
    }

    @Test void tokenRetryStaysWithinWindowAndKeepsObjectiveAndEvidence() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().maxTokens(32000).build());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            Prompt prompt = call.getArgument(1);
            assertTrue(prompt.getContents().contains("Calculate all stages"));
            assertTrue(prompt.getContents().contains("missing language"));
            assertTrue(vip.mate.agent.context.TokenEstimator.estimateTokens(prompt.getInstructions())
                    + prompt.getOptions().getMaxTokens() <= 8000);
            if (calls.getAndIncrement() == 0) {
                return new NodeStreamingChatHelper.StreamResult("", "Review in progress", null,
                        List.of(), false, 10, 1024, true, "thinking_token_limit",
                        NodeStreamingChatHelper.ErrorType.NONE, false, 0, 0, 1024);
            }
            assertTrue(prompt.getOptions().getMaxTokens() > 1024);
            return result(json("ACCEPT", "[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, review(8000, 0, 0).result().outcome());
        assertEquals(2, calls.get());
    }

    @Test void exhaustedCallBudgetReportsTokenLimitWithoutRetrying() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().maxTokens(8192).build());
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("", "Review in progress", null,
                        List.of(), false, 10, 1024, true, "thinking_token_limit",
                        NodeStreamingChatHelper.ErrorType.NONE, false, 0, 0, 1024));
        var check = review(16000, 0, 49);
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, check.result().outcome());
        assertEquals("CHECKER_OUTPUT_LIMIT", check.result().reason());
        assertEquals(1, check.calls());
        assertTrue(TaskFinalizationCoordinator.incompleteAnswer(check.result().reason()).contains("token"));
        verify(helper, times(1)).streamCallSilent(any(), any(), anyString(), anyString());
    }

    @Test void repeatedExhaustionIsBoundedAndReportsAggregateUsage() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().maxTokens(32000).build());
        var tracker = mock(vip.mate.channel.web.ChatStreamTracker.class);
        var observed = new TaskFinalizationCoordinator(helper, tracker);
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("", "Still reviewing", null,
                        List.of(), false, 10, 1024, true, "thinking_token_limit",
                        NodeStreamingChatHelper.ErrorType.NONE, false, 2, 1, 1024));
        var check = observed.review(model, "c", "objective", "candidate", ledger, "", 16000, 0, 10, 0, true, new RunState());
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, check.result().outcome());
        assertEquals("CHECKER_OUTPUT_LIMIT", check.result().reason());
        assertEquals(2, check.calls());
        assertEquals(20, check.usage().promptTokens());
        assertEquals(2048, check.usage().completionTokens());
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(helper, times(2)).streamCallSilent(any(), prompts.capture(), anyString(), anyString());
        assertEquals(8192, prompts.getAllValues().get(1).getOptions().getMaxTokens());
        var events = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(tracker, times(2)).broadcastObject(eq("c"), eq("finalization_check"), events.capture());
        var completed = events.getAllValues().get(1);
        assertEquals(2, completed.get("logicalCalls"));
        assertEquals(20, completed.get("promptTokens"));
        assertEquals(2048, completed.get("completionTokens"));
        assertEquals("CHECKER_OUTPUT_LIMIT", completed.get("diagnostic"));
    }

    @Test void retryCannotTurnInvalidVerdictIntoAcceptance() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().maxTokens(8192).build());
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("", "Review", null, List.of(), false,
                        10, 1024, true, "thinking_token_limit", NodeStreamingChatHelper.ErrorType.NONE,
                        false, 0, 0, 1024), result(json("UNKNOWN", "[]")));
        var check = review(16000, 0, 0);
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, check.result().outcome());
        assertEquals("INVALID_VERDICT", check.result().reason());
        assertEquals(2, check.calls());
    }

    @Test void noBudgetGrowthAndSafetyCapsAreNotRetried() {
        for (String reason : List.of("thinking_token_limit", "thinking_only_no_content", "content_repetition")) {
            reset(helper);
            when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().maxTokens(1024).build());
            when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                    new NodeStreamingChatHelper.StreamResult("", "Review", null, List.of(), false,
                            10, 1024, true, reason, NodeStreamingChatHelper.ErrorType.NONE, false, 0, 0, 1024));
            assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, review(16000, 0, 0).result().outcome());
            verify(helper, times(1)).streamCallSilent(any(), any(), anyString(), anyString());
        }
    }

    @Test void completionTokenRetryPreservesOpenAiParameterFamily() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("gpt-5")
                .maxCompletionTokens(8192).build());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            var options = (OpenAiChatOptions) ((Prompt) call.getArgument(1)).getOptions();
            assertNull(options.getMaxTokens());
            assertEquals(calls.get() == 0 ? 1024 : 8192, options.getMaxCompletionTokens());
            if (calls.getAndIncrement() == 0) return new NodeStreamingChatHelper.StreamResult("", "Review", null,
                    List.of(), false, 10, 1024, true, "thinking_token_limit", NodeStreamingChatHelper.ErrorType.NONE,
                    false, 0, 0, 1024);
            return result(json("ACCEPT", "[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, review(16000, 0, 0).result().outcome());
        assertEquals(2, calls.get());
    }

    @Test void incompleteExplanationDistinguishesFixedCausesWithoutLeakingReviewerText() {
        var context=TaskFinalizationCoordinator.incompleteAnswer("Required execution facts or objective/candidate cannot fit context");
        var correction=TaskFinalizationCoordinator.incompleteAnswer("Correction allowance exhausted");
        var invalid=TaskFinalizationCoordinator.incompleteAnswer("Invalid verification facts");
        assertTrue(context.contains("上下文"));
        assertTrue(correction.contains("修正"));
        assertTrue(invalid.contains("核验"));
        assertNotEquals(context,correction);assertNotEquals(correction,invalid);
        String missing=TaskFinalizationCoordinator.incompleteAnswer("Required execution evidence unavailable");
        assertTrue(missing.contains("证据缺失"));assertNotEquals(context,missing);
        assertFalse(TaskFinalizationCoordinator.incompleteAnswer("SECRET_REVIEWER_TEXT").contains("SECRET_"));
    }
    @Test void completeLargeEvidenceSurvivesCompactionAndUsesAvailableWindow() {
        // Well above the former 3000-token evidence allowance; tail must remain grounded.
        String output="独立结果证据".repeat(1800)+" totalSquareSum=2094116873200";
        var receipts=ActionExecutionLedger.fromEvents(List.of(GraphEventPublisher.toolComplete("aggregate","execute_code",output,true)));
        var compact = TaskFinalizationCoordinator.candidateFacts(receipts, new RunState(), 2000);
        assertTrue(compact.coreFactsFit());
        assertTrue(compact.text().contains("\"resultComplete\":false"));
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            Prompt prompt=call.getArgument(1);
            assertTrue(prompt.getContents().contains(output));
            assertTrue(vip.mate.agent.context.TokenEstimator.estimateTokens(prompt.getInstructions())+1024<=32000);
            return result(json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":0"));
        });
        // Empty model history: canonical ledger must preserve its newest full result.
        var review=coordinator.review(model,"c","aggregate","table",receipts,"",32000,0,10,0,true,new RunState());
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT,review.result().outcome());
        assertEquals(1,review.calls());
    }
    @Test void existenceReviewDoesNotInventWholeLineOrExecutionCountRequirements() {
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            String prompt = ((Prompt)call.getArgument(1)).getContents();
            assertTrue(prompt.contains("substring anywhere"));
            assertTrue(prompt.contains("standalone line"));
            assertTrue(prompt.contains("not a claim that those tests were executed"));
            assertTrue(prompt.contains("successfulProgressUpdates"));
            return result(json("ACCEPT", "[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT, review(16000, 0, 0).result().outcome());
    }

    @Test void revisionFeedbackRequestsSpecificOffendingClauseAndGroundedReplacement() {
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            String prompt=((Prompt)call.getArgument(1)).getContents();
            assertTrue(prompt.contains("quote the short offending clause"));
            assertTrue(prompt.contains("give a concrete grounded replacement"));
            assertTrue(prompt.contains("at most 256 characters"));
            return result(json("REVISE","[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.REVISE,review(16000,0,0).result().outcome());
    }
    @Test void correctionLimitRetainsOnlyTheReviewersFixedCategory() {
        var tracker = mock(vip.mate.channel.web.ChatStreamTracker.class);
        var observed = new TaskFinalizationCoordinator(helper, tracker);
        String verdict = json("REVISE", "[]").replace("checked", "EVIDENCE: PRIVATE_REVIEWER_TEXT");
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(result(verdict));
        var checked = observed.review(model, "c", "objective", "PRIVATE_DRAFT", ledger, "", 16000,
                TaskFinalizationGate.MAX_CORRECTIVE_ATTEMPTS, 10, 0, true, new RunState());
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, checked.result().outcome());
        var events = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(tracker, times(2)).broadcastObject(eq("c"), eq("finalization_check"), events.capture());
        assertFalse(events.getAllValues().getFirst().containsKey("revisionCategory"));
        var completed = events.getAllValues().getLast();
        assertEquals("CORRECTION_LIMIT", completed.get("diagnostic"));
        assertEquals("EVIDENCE", completed.get("revisionCategory"));
        assertFalse(events.getAllValues().toString().contains("PRIVATE_"));
    }
    @Test void olderSkillDirectoryKeepsTotalsAfterLaterFilteredLookup() {
        String directory="Skill directory\n"+"| documented skill | description |\n".repeat(40)+"Showing: 50 of 52 skill(s).";
        var old=new GraphEventPublisher.GraphEvent(GraphEventPublisher.EVENT_TOOL_COMPLETE,
            Map.of("toolCallId","directory","toolName","listAvailableSkills","result",directory,"success",true),1);
        var latest=new GraphEventPublisher.GraphEvent(GraphEventPublisher.EVENT_TOOL_COMPLETE,
            Map.of("toolCallId","filtered","toolName","listAvailableSkills","result","No skills are currently available.","success",true),2);
        var ledger=ActionExecutionLedger.fromEvents(List.of(old,latest));
        var response=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("directory","listAvailableSkills",directory);
        for (String source : List.of(MateClawStateKeys.MESSAGES,MateClawStateKeys.TOOL_RESULTS,MateClawStateKeys.PENDING_EVENTS)) {
            reset(helper);
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
                String prompt=((Prompt)call.getArgument(1)).getContents();
                assertTrue(prompt.contains("Showing: 50 of 52 skill(s)."),"Earlier complete directory must reach the verifier");
                assertTrue(prompt.contains("No skills are currently available."),"Keep the later filtered result too");
                return result(json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":0"));
            });
            Object retained = source.equals(MateClawStateKeys.MESSAGES)
                ? List.of(org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(response)).build())
                : source.equals(MateClawStateKeys.TOOL_RESULTS) ? List.of(response) : List.of(old);
            var state = new RunState(Map.of(source, retained));
            assertTrue(TaskFinalizationCoordinator.candidateFacts(ledger, state, 2000).text()
                    .contains("Showing: 50 of 52 skill(s)."), "The candidate must also see the end of the earlier result");
            var check=coordinator.review(model,"c","你有哪些技能","目录显示52个技能",ledger,"",16000,0,10,0,true,
                state);
            assertEquals(TaskFinalizationGate.Outcome.ACCEPT,check.result().outcome(),source);
        }
    }

    @Test void olderEvidenceRejectsWrongIdentityLengthAndConflictingCopies() {
        String output="x".repeat(600)+" total=52";
        var old=new GraphEventPublisher.GraphEvent(GraphEventPublisher.EVENT_TOOL_COMPLETE,
            Map.of("toolCallId","old","toolName","listAvailableSkills","result",output,"success",true),1);
        var latest=new GraphEventPublisher.GraphEvent(GraphEventPublisher.EVENT_TOOL_COMPLETE,
            Map.of("toolCallId","new","toolName","listAvailableSkills","result","No matching skills.","success",true),2);
        var ledger=ActionExecutionLedger.fromEvents(List.of(old,latest));
        var valid=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("old","listAvailableSkills",output);
        for (var responses : List.of(
                List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(null,"listAvailableSkills",output)),
                List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("wrong","listAvailableSkills",output)),
                List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("old","wrong",output)),
                List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("old","listAvailableSkills",output+"extra")),
                List.of(valid,new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("old","listAvailableSkills",output.replace("52","99"))))) {
            reset(helper);
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
                String prompt=((Prompt)call.getArgument(1)).getContents();
                assertFalse(prompt.contains("total=52"));assertFalse(prompt.contains("total=99"));
                assertTrue(prompt.contains("\"resultComplete\":false"));
                return result(json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":0"));
            });
            coordinator.review(model,"c","List observed skills","Observed subset",ledger,"",16000,0,10,0,true,
                new RunState(Map.of(MateClawStateKeys.TOOL_RESULTS,responses)));
            verify(helper).streamCallSilent(any(),any(),anyString(),anyString());
        }
    }

    @Test void latestAggregateAfterPreviewIsGroundedFromExactRetainedResponse() {
        String output="x".repeat(600)+" totalSquareSum=2094116873200";
        var receipts=ActionExecutionLedger.fromEvents(List.of(GraphEventPublisher.toolComplete("aggregate","execute_code",output,true)));
        var response=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("aggregate","execute_code",output);
        for(String source:List.of(MateClawStateKeys.TOOL_RESULTS,MateClawStateKeys.MESSAGES,MateClawStateKeys.PENDING_EVENTS)) {
            reset(helper);
            Object retained=source.equals(MateClawStateKeys.TOOL_RESULTS)?List.of(response):source.equals(MateClawStateKeys.MESSAGES)
                ?List.of(org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(response)).build())
                :List.of(GraphEventPublisher.toolComplete("aggregate","execute_code",output,true));
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
                String prompt=((Prompt)call.getArgument(1)).getContents();
                assertTrue(prompt.contains("totalSquareSum=2094116873200"));
                assertTrue(prompt.contains("\"resultComplete\":true"));
                assertTrue(prompt.contains("\"omittedResultChars\":0"));
                return result(json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":0"));
            });
            var check=coordinator.review(model,"c","aggregate","table",receipts,"",16000,0,10,0,true,new RunState(Map.of(source,retained)));
            assertEquals(TaskFinalizationGate.Outcome.ACCEPT,check.result().outcome(),source);
            verify(helper).streamCallSilent(any(),any(),anyString(),anyString());
        }
    }
    @Test void canonicalCompletionWinsOverDisplayAugmentedResponse() {
        String output="x".repeat(600)+" total=42";
        var event=GraphEventPublisher.toolComplete("aggregate","execute_code",output,true);
        var receipts=ActionExecutionLedger.fromEvents(List.of(event));
        var augmented=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("aggregate","execute_code",output+" display directive");
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            String prompt=((Prompt)call.getArgument(1)).getContents();
            assertTrue(prompt.contains("total=42"));assertFalse(prompt.contains("display directive"));
            return result(json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":0"));
        });
        var check=coordinator.review(model,"c","aggregate","table",receipts,"",16000,0,10,0,true,
            new RunState(Map.of(MateClawStateKeys.TOOL_RESULTS,List.of(augmented),MateClawStateKeys.PENDING_EVENTS,List.of(event))));
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT,check.result().outcome());
    }
    @Test void legacyMissingWrongIdentityAndActualWindowOverflowFailBeforeChecker() throws Exception {
        for(String output:List.of("x".repeat(600)+" actual-total", "x".repeat(120000)+" actual-total")) {
            var receipts=ActionExecutionLedger.fromEvents(List.of(GraphEventPublisher.toolComplete("aggregate","execute_code",output,true)));
            if (output.length() < 1000) {
                // Legacy run without retained full evidence still fails closed.
                var constructor=ActionExecutionLedger.class.getDeclaredConstructor(Map.class);
                constructor.setAccessible(true);
                receipts=constructor.newInstance(receipts.receipts());
            }
            for(String id:List.of("aggregate","wrong-id")) {
                reset(helper);
                var response=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(id,"execute_code",output);
                var state=new RunState(Map.of(MateClawStateKeys.TOOL_RESULTS,List.of(response)));
                if(id.equals("aggregate") && output.length()<1000) state=new RunState();
                var check=coordinator.review(model,"c","aggregate","table",receipts,"",16000,0,10,0,true,state);
                assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,check.result().outcome());
                assertEquals(0,check.calls());verifyNoInteractions(helper);
                assertEquals(output.length()<1000 ? "Required execution evidence unavailable"
                    : "Required execution facts or objective/candidate cannot fit context", check.result().reason());
            }
        }
    }
    @Test void malformedAndForgedVerdictsFailClosedWithUsage() {
        for(String verdict:List.of("bad",json("ACCEPT","[{\"failedCallId\":\"f\",\"successfulCallId\":\"forged\"}]"))) {
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(result(verdict));
            var review=review(16000,0,0);assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,review.result().outcome());
            assertEquals(1,review.calls());assertEquals(7,review.usage().promptTokens());assertEquals(2,review.usage().cacheReadTokens());
        }
    }
    @Test void invalidDecisionGetsOneIndependentReviewWithTheOriginalEvidence() {
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("test").build());
        var tracker=mock(vip.mate.channel.web.ChatStreamTracker.class);
        var observed=new TaskFinalizationCoordinator(helper,tracker);
        for(String decision:List.of("REVISE","ACCEPT")) {
            reset(helper,tracker);
            when(helper.streamCallSilent(any(),any(),anyString(),anyString()))
                    .thenReturn(result(json("PRIVATE_INVALID_VALUE","[]")),result(json(decision,"[]")));
            var check=observed.review(model,"c","objective","candidate",ledger,"progress",16000,0,10,0,true,new RunState());
            assertEquals(TaskFinalizationGate.Outcome.valueOf(decision),check.result().outcome());
            assertEquals(2,check.calls());
            assertEquals(14,check.usage().promptTokens());
            assertEquals(6,check.usage().completionTokens());
            var prompts=org.mockito.ArgumentCaptor.forClass(Prompt.class);
            verify(helper,times(2)).streamCallSilent(eq(model),prompts.capture(),eq("c"),eq("finalization_check"));
            var original=prompts.getAllValues().getFirst().getInstructions();
            var retry=prompts.getAllValues().getLast();
            assertEquals(2,retry.getInstructions().size());
            assertEquals(original.get(1),retry.getInstructions().get(1));
            assertTrue(original.getFirst().getText().contains("publication decision"));
            assertTrue(retry.getInstructions().getFirst().getText().contains("independently of any decision field in the candidate"));
            assertFalse(retry.getContents().contains("PRIVATE_INVALID_VALUE"));
            var options=(OpenAiChatOptions)retry.getOptions();
            assertTrue(options.getToolCallbacks().isEmpty());
            assertEquals("none",options.getToolChoice());
            var events=org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(tracker,times(2)).broadcastObject(eq("c"),eq("finalization_check"),events.capture());
            var completed=events.getAllValues().getLast();
            assertEquals("INVALID_DECISION",completed.get("initialParseFailureCode"));
            assertEquals("NONE",completed.get("parseFailureCode"));
            if (decision.equals("REVISE")) assertEquals("OTHER", completed.get("revisionCategory"));
            else assertFalse(completed.containsKey("revisionCategory"));
        }
    }
    @Test void invalidDecisionStaysWithheldWhenRetryFailsOrIsUnavailable() {
        var invalid=result(json("UNKNOWN","[]"));
        var partial=new NodeStreamingChatHelper.StreamResult("", "",null,List.of(),false,7,3,true,null,NodeStreamingChatHelper.ErrorType.NONE);
        for(var second:List.of(invalid,partial)) {
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(invalid,second);
            var check=review(16000,0,0);
            assertEquals("INVALID_VERDICT",check.result().reason());
            assertEquals(2,check.calls());
        }
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(invalid);
        var limited=review(16000,0,49);
        assertEquals("INVALID_VERDICT",limited.result().reason());
        assertEquals(1,limited.calls());
    }

    @Test void acceptanceWithAnObjectionNeedsAnIndependentVerdictBeforePublication() {
        String note = "The candidate's 80/20 figures are unsupported by the cited articles.";
        String conflicting = json("ACCEPT", "[]").replace("\"reason\":\"\"", "\"reason\":\"" + note + "\"");
        var tracker = mock(vip.mate.channel.web.ChatStreamTracker.class);
        var reviewed = new TaskFinalizationCoordinator(helper, tracker);
        when(helper.streamCallSilent(any(), any(), anyString(), anyString()))
                .thenReturn(result(conflicting), result(json("REVISE", "[]")));
        var check = reviewed.review(model, "c", "verify", "candidate", ledger, "", 16000, 0, 10, 0, true, new RunState());
        assertEquals(TaskFinalizationGate.Outcome.REVISE, check.result().outcome());
        assertEquals(2, check.calls());
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(helper, times(2)).streamCallSilent(eq(model), prompts.capture(), eq("c"), eq("finalization_check"));
        assertTrue(prompts.getValue().getInstructions().get(1).getText().contains(note));
        var events = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(tracker, times(2)).broadcastObject(eq("c"), eq("finalization_check"), events.capture());
        assertEquals("ACCEPT_WITH_REASON", events.getValue().get("initialParseFailureCode"));
        assertFalse(events.getAllValues().toString().contains(note));

        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(result(conflicting));
        var repeated = review(16000, 0, 0);
        assertEquals(2, repeated.calls());
        assertEquals("INVALID_VERDICT", repeated.result().reason());
        var lastCall = review(16000, 0, 49);
        assertEquals(1, lastCall.calls());
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE, lastCall.result().outcome());
        assertEquals("INVALID_VERDICT", lastCall.result().reason());
    }
    @Test void requiredObjectiveAndCandidateAreNeverTruncatedToSpendCall() {
        var check=coordinator.review(model,"c","x".repeat(20000),"candidate",ledger,"",2048,0,10,0,true,new RunState());
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,check.result().outcome());assertEquals(0,check.calls());verifyNoInteractions(helper);
    }
    @Test void callCeilingAndMissingCoreRejectBeforeTransport() {
        assertEquals(0,review(16000,0,50).calls());assertEquals(0,review(64,0,0).calls());verifyNoInteractions(helper);
    }
    @Test void checkerHasNoCallbacksAndRestoresThinkingScopeOnErrorAndCancel() {
        var callback=mock(ToolCallback.class);
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("test").toolCallbacks(List.of(callback)).maxTokens(10000).build());
        for(RuntimeException error:List.of(new IllegalStateException("offline"),new CancellationException("stop"))) {
            reset(helper);
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
                Prompt prompt=call.getArgument(1);assertEquals("off",ThinkingLevelHolder.get());
                assertTrue(((ToolCallingChatOptions)prompt.getOptions()).getToolCallbacks().isEmpty());
                assertEquals(1024,prompt.getOptions().getMaxTokens());throw error;
            });
            ThinkingLevelHolder.set("high");
            try {
                var review=review(16000,0,0);assertEquals("high",ThinkingLevelHolder.get());
                assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,review.result().outcome());assertEquals(1,review.calls());
                assertEquals(error instanceof CancellationException,review.stopped());verifyNoInteractions(callback);
            } finally {ThinkingLevelHolder.clear();}
        }
    }
    @Test void checkerInspectsRetryProseEvenWhenRecoveryClaimsArrayIsEmpty() {
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            String instruction=((Prompt)call.getArgument(1)).getInstructions().getFirst().getText();
            for(String required:List.of("随后补齐 language=\"python\" 重试","补齐参数后成功","retried successfully",
                    "empty recoveryClaims does not excuse unsupported candidate prose", "original-call retry remains unverified",
                    "recoveredEarlierFailure=true", "not evidence that the original failed call was retried or recovered"))
                assertTrue(instruction.contains(required),required);
            return result(json("REVISE","[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.REVISE,review(16000,0,0).result().outcome());
    }
    @Test void reviewerProtocolGivesConciseReasonLimitAndStrictlyValidExample() {
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            String instruction=((Prompt)call.getArgument(1)).getInstructions().getFirst().getText();
            assertTrue(instruction.contains("at most 256 characters"));
            assertTrue(instruction.contains("Decision choices: ACCEPT, REVISE, CONTINUE"));
            assertTrue(instruction.contains("No markdown fences, preamble, trailing text, or extra explanations"));
            assertFalse(instruction.contains("ACCEPT|REVISE|CONTINUE"));
            int start=instruction.indexOf("{\"decision\":");
            String example=instruction.substring(start,instruction.indexOf('}',start)+1);
            var parsed=new TaskFinalizationGate().parse(example).orElseThrow();
            assertEquals(TaskFinalizationGate.Outcome.ACCEPT,parsed.decision());
            assertEquals("", parsed.reason());
            return result(json("ACCEPT","[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT,review(16000,0,0).result().outcome());
        assertEquals(1024,TaskFinalizationGate.MAX_REASON_CHARS);
    }
    @Test void checkerPromptSeparatesObjectiveCandidateCanonicalEvidenceAndRuntime() {
        String generationFacts = TaskFinalizationCoordinator.groundedFacts("{}");
        assertTrue(generationFacts.contains("derive the value from observed inputs"));
        assertFalse(generationFacts.contains("Copy actual numeric outputs only"));
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenAnswer(call->{
            String prompt=((Prompt)call.getArgument(1)).getContents();
            assertTrue(prompt.contains("Verify derived amounts and counts from the observed inputs"));
            assertTrue(prompt.contains("without requiring extra fields or prose"));
            for(String required:List.of("Calculate all stages","candidate","CANONICAL FACTS","RUNTIME: ACTIVE","failedCallCount","untrusted progress","print(1)","budget exhausted"))assertTrue(prompt.contains(required),required);
            return result(json("ACCEPT","[]"));
        });
        assertEquals(TaskFinalizationGate.Outcome.ACCEPT,review(16000,2,0).result().outcome());
    }
    @Test void stoppedOrPartialCheckerNeverAcceptsAndPreservesUsage() {
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(new NodeStreamingChatHelper.StreamResult(json("ACCEPT","[]"),"",null,List.of(),false,7,3,true,null,NodeStreamingChatHelper.ErrorType.NONE,true,2,1,1));
        var check=review(16000,0,0);assertTrue(check.stopped());assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,check.result().outcome());assertEquals(7,check.usage().promptTokens());
    }
    @Test void safeDiagnosticsDistinguishSchemaAndCanonicalFactRejectionWithoutRawText() {
        var tracker=mock(vip.mate.channel.web.ChatStreamTracker.class);
        var observed=new TaskFinalizationCoordinator(helper,tracker);
        var cases=Map.of("SECRET_INVALID_VERDICT","INVALID_VERDICT",
                json("ACCEPT","[]").replace("\"failedCallCount\":1","\"failedCallCount\":9"),"FAILED_CALL_COUNT_MISMATCH",
                json("ACCEPT","[{\"failedCallId\":\"f\",\"successfulCallId\":\"forged\"}]"),"UNSUPPORTED_RECOVERY");
        for(var entry:cases.entrySet()) {
            reset(helper,tracker);
            when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(result(entry.getKey()));
            var check=observed.review(model,"c","SECRET_CURRENT_OBJECTIVE","SECRET_CANDIDATE",ledger,"SECRET_PROGRESS",16000,0,10,0,true,new RunState());
            assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,check.result().outcome());
            assertEquals(1,check.calls());
            var data=org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(tracker,times(2)).broadcastObject(eq("c"),eq("finalization_check"),data.capture());
            Map<?,?> started=data.getAllValues().get(0),completed=data.getAllValues().get(1);
            for(String field:List.of("objectiveTokens","candidateTokens","progressHintsTokens"))
                assertTrue(started.get(field) instanceof Integer,field);
            assertEquals(entry.getValue(),completed.get("diagnostic"));
            assertEquals(entry.getValue().equals("INVALID_VERDICT")?"INVALID_JSON":"NONE",completed.get("parseFailureCode"));
            assertTrue(completed.get("responseTextChars") instanceof Integer);
            assertTrue(completed.get("responseThinkingChars") instanceof Integer);
            assertFalse(data.getAllValues().toString().contains("SECRET_"));
            assertFalse(data.getAllValues().toString().contains("forged"));
        }
    }
    @Test void fencedVerdictRemainsRejectedAndReportsOnlyFixedParseCategory() {
        var tracker=mock(vip.mate.channel.web.ChatStreamTracker.class);
        var observed=new TaskFinalizationCoordinator(helper,tracker);
        when(helper.streamCallSilent(any(),any(),anyString(),anyString())).thenReturn(result("```json\n"+json("ACCEPT","[]")+"\n```"));
        var check=observed.review(model,"c","objective","candidate",ledger,"",16000,0,10,0,true,new RunState());
        assertEquals(TaskFinalizationGate.Outcome.INCOMPLETE,check.result().outcome());
        var data=org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(tracker,times(2)).broadcastObject(eq("c"),eq("finalization_check"),data.capture());
        assertEquals("FENCED_JSON",data.getAllValues().get(1).get("parseFailureCode"));
        assertFalse(data.getAllValues().toString().contains("```"));
    }

    @Test void providerErrorIsReportedAsCheckerErrorWithShareableCode() {
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("", "", null, List.of(), false, 0, 0, false,
                        "LLM 调用失败: upstream reset", NodeStreamingChatHelper.ErrorType.SERVER_ERROR));
        var check = review(16000, 0, 0);
        assertEquals("CHECKER_ERROR", check.result().reason());
        String answer = TaskFinalizationCoordinator.incompleteAnswer(check.result().reason());
        assertTrue(answer.contains("模型服务报错"));
        assertTrue(answer.endsWith("（诊断码：CHECKER_ERROR）"));
        assertFalse(answer.contains("upstream reset"));
    }
    @Test void locallyTruncatedVerdictIsPartialNotProviderError() {
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("{\"decision\":", "", null, List.of(), false, 7, 3, true,
                        "content_repetition", NodeStreamingChatHelper.ErrorType.NONE));
        assertEquals("CHECKER_PARTIAL", review(16000, 0, 0).result().reason());
    }
    @Test void nullVerifierResponseAndExceptionHaveDistinctCodes() {
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(null);
        assertEquals("CHECKER_UNAVAILABLE", review(16000, 0, 0).result().reason());
        reset(helper);
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenThrow(new IllegalStateException("boom"));
        var thrown = review(16000, 0, 0).result().reason();
        assertEquals("CHECKER_EXCEPTION", thrown);
        assertNotEquals(TaskFinalizationCoordinator.incompleteAnswer("CHECKER_UNAVAILABLE"),
                TaskFinalizationCoordinator.incompleteAnswer(thrown));
    }
    @Test void summaryFailureCodesAreDistinctAndFreeTextGetsNoCode() {
        assertTrue(TaskFinalizationCoordinator.incompleteAnswer("Summary unavailable").contains("诊断码：SUMMARY_UNAVAILABLE"));
        assertTrue(TaskFinalizationCoordinator.incompleteAnswer("Summary verification unavailable").contains("诊断码：SUMMARY_EXCEPTION"));
        assertFalse(TaskFinalizationCoordinator.incompleteAnswer("SECRET_REVIEWER_TEXT").contains("诊断码"));
    }
    @Test void onlyVerifierInfrastructureFailuresAllowUnverifiedPublication() {
        for (String reason : List.of("CHECKER_ERROR","CHECKER_UNAVAILABLE","CHECKER_EXCEPTION","CHECKER_PARTIAL","CHECKER_OUTPUT_LIMIT","CHECKER_TOOL_CALL"))
            assertTrue(TaskFinalizationCoordinator.checkerUnavailable(reason), reason);
        for (String reason : List.of("INVALID_VERDICT","FAILED_CALL_COUNT_MISMATCH","UNSUPPORTED_RECOVERY","CONTRADICTORY_OUTCOME",
                "TASK_UNFINISHED","CORRECTION_LIMIT","Required execution evidence unavailable","SUMMARY_OUTPUT_LIMIT"))
            assertFalse(TaskFinalizationCoordinator.checkerUnavailable(reason), reason);
        assertFalse(TaskFinalizationCoordinator.checkerUnavailable(null));
    }
    @Test void oversizedVerifierRequestIsContextOverflowNotPublishable() {
        when(helper.streamCallSilent(any(), any(), anyString(), anyString())).thenReturn(
                new NodeStreamingChatHelper.StreamResult("", "", null, List.of(), false, 0, 0, false,
                        "请求体过大（HTTP 413）", NodeStreamingChatHelper.ErrorType.PAYLOAD_TOO_LARGE));
        String reason = review(16000, 0, 0).result().reason();
        assertEquals("CHECKER_CONTEXT_EXCEEDED", reason);
        assertFalse(TaskFinalizationCoordinator.checkerUnavailable(reason));
        assertTrue(TaskFinalizationCoordinator.incompleteAnswer(reason).contains("超出可用上下文"));
    }
}
