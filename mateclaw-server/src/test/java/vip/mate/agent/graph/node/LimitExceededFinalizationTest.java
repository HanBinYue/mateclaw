package vip.mate.agent.graph.node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.graph.guard.TaskFinalizationCoordinator;
import vip.mate.agent.graph.state.ActionExecutionLedger;
import vip.mate.agent.runtime.state.RunState;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static vip.mate.agent.graph.state.MateClawStateKeys.*;
class LimitExceededFinalizationTest {
 @Test void terminalToolRunUsesReceiptFallbackWithoutSpendingOrPublishingUnverifiedModelProse() throws Exception {
  var helper=mock(NodeStreamingChatHelper.class);
  var node=new LimitExceededNode(mock(ChatModel.class),null,helper);
  // Explicit integration setter required before the terminal branch is enabled.
  try {node.getClass().getMethod("setFinalizationCoordinator",TaskFinalizationCoordinator.class)
    .invoke(node,new TaskFinalizationCoordinator(helper,null));}
  catch(NoSuchMethodException missing){throw new AssertionError("Terminal path must share publication guard",missing);}
  var state=new RunState(Map.of(CONVERSATION_ID,"terminal",USER_MESSAGE,"do all stages",MAX_ITERATIONS,2, CURRENT_ITERATION,2,CURRENT_PHASE,"observation",
    LLM_CALL_COUNT,10,ACTION_EXECUTION_LEDGER,ActionExecutionLedger.fromEvents(List.of(
    GraphEventPublisher.toolComplete("f","calculate","failed",false),GraphEventPublisher.toolComplete("s","calculate","42",true)))));
  var output=node.apply(state);
  assertEquals("max_iterations_reached",output.get(FINISH_REASON));
  assertEquals(false,output.get(CONTENT_STREAMED));assertEquals(10,output.get(LLM_CALL_COUNT));
  assertTrue(String.valueOf(output.get(FINAL_ANSWER_DRAFT)).contains("尚未完成"));
  assertFalse(String.valueOf(output.get(FINAL_ANSWER_DRAFT)).contains("operationIdentity"));
  assertTrue(String.valueOf(output.get(FINAL_ANSWER_DRAFT)).contains("失败 1"));verifyNoInteractions(helper);
 }

 @ParameterizedTest
 @ValueSource(booleans = {true, false})
 void lastObservationMayProduceOnlyASilentlyVerifiedAnswer(boolean accepted) throws Exception {
  var helper = mock(NodeStreamingChatHelper.class);
  var model = mock(ChatModel.class);
  var node = new LimitExceededNode(model, null, helper);
  node.setFinalizationCoordinator(new TaskFinalizationCoordinator(helper, null));
  var ledger = ActionExecutionLedger.fromEvents(List.of(
      GraphEventPublisher.toolComplete("last", "read_status", "23", true)));
  var state = new RunState(Map.of(CONVERSATION_ID, "last", USER_MESSAGE, "Report the observed status",
      MAX_ITERATIONS, 1, CURRENT_ITERATION, 1, CURRENT_PHASE, "observation", LLM_CALL_COUNT, 1,
      ACTION_EXECUTION_LEDGER, ledger));
  String candidate = accepted ? "The status is 23." : "The status is 43.";
  String verdict = accepted
      ? "{\"decision\":\"ACCEPT\",\"taskComplete\":true,\"remainingWork\":false,\"reason\":\"\",\"recoveryClaims\":[],\"failedCallCount\":0}"
      : "{\"decision\":\"REVISE\",\"taskComplete\":true,\"remainingWork\":false,\"reason\":\"EVIDENCE: Wrong status.\",\"recoveryClaims\":[],\"failedCallCount\":0}";
  when(helper.streamCallSilent(same(model), any(), eq("last"), eq("limit_answer")))
      .thenReturn(new NodeStreamingChatHelper.StreamResult(candidate, "", null, List.of(), false, 8, 4));
  when(helper.streamCallSilent(same(model), any(), eq("last"), eq("finalization_check")))
      .thenReturn(new NodeStreamingChatHelper.StreamResult(verdict, "", null, List.of(), false, 6, 2));
  var output = node.apply(state);
  assertEquals(3, output.get(LLM_CALL_COUNT));
  assertEquals(14, output.get(PROMPT_TOKENS));
  assertEquals(false, output.get(CONTENT_STREAMED));
  if (accepted) {
   assertEquals("normal", output.get(FINISH_REASON));
   assertEquals(candidate, output.get(FINAL_ANSWER_DRAFT));
  } else {
   assertEquals("max_iterations_reached", output.get(FINISH_REASON));
   assertFalse(output.get(FINAL_ANSWER_DRAFT).toString().contains(candidate));
  }
  verify(helper).streamCallSilent(same(model), any(), eq("last"), eq("limit_answer"));
  verify(helper).streamCallSilent(same(model), any(), eq("last"), eq("finalization_check"));
  verifyNoMoreInteractions(helper);
 }
}
