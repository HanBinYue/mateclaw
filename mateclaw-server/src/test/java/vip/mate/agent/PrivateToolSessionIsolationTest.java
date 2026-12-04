package vip.mate.agent;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.context.ChannelTarget;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.context.ConversationWindowManager;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.event.ConversationCompletionPublisher;
import vip.mate.memory.lifecycle.MemoryLifecycleMediator;
import vip.mate.memory.service.MemoryRecallTracker;
import vip.mate.memory.spi.MemoryManager;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.repository.ConversationMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateToolSessionIsolationTest {
    private final AgentMapper agents = mock(AgentMapper.class);
    private final MemoryRecallTracker recalls = mock(MemoryRecallTracker.class);
    private final MemoryLifecycleMediator lifecycle = mock(MemoryLifecycleMediator.class);
    private final BaseAgent graph = mock(BaseAgent.class);

    private AgentService privateAgent() {
        AgentEntity agent = new AgentEntity();
        agent.setId(1L);
        agent.setEnabled(true);
        agent.setRuntimeConfig("{\"privateToolSession\":true}");
        when(agents.selectById(1L)).thenReturn(agent);
        MemoryProperties memory = new MemoryProperties();
        memory.setLifecycleMediatorEnabled(true);
        AgentService service = new AgentService(agents, null, recalls, lifecycle, memory, null, mock(ConversationMapper.class));
        ReflectionTestUtils.setField(service, "agentInstances",
                new ConcurrentHashMap<>(Map.of(1L, new ConcurrentHashMap<>(Map.of("", graph)))));
        return service;
    }

    private ChatOrigin sender(String target, String group) {
        return new ChatOrigin(null, "dingtalk:9:" + target, "employee", 1L, null, 9L,
                new ChannelTarget(target, null, null), false, null, "dingtalk", group, null, null);
    }

    @Test void directTurnUsesOnlyItsOwnHistoryAndSkipsSharedMemoryHooks() {
        AgentService service = privateAgent();
        String ownHistory = "dingtalk:9:employee";
        when(graph.chat("records", ownHistory)).thenReturn("record-1");
        assertEquals("record-1", service.chat(1L, "records", ownHistory, sender("employee", null)));
        verifyNoInteractions(recalls, lifecycle);
    }

    @Test void groupOrMismatchedHistoryCannotRunTheGraph() {
        AgentService service = privateAgent();
        assertThrows(RuntimeException.class, () -> service.chat(1L, "records", "dingtalk:9:group", sender("group", "group")));
        assertThrows(RuntimeException.class, () -> service.chat(1L, "records", "dingtalk:9:someone-else", sender("employee", null)));
        verifyNoInteractions(graph, recalls, lifecycle);
    }

    @Test void isolatedContextCanReviewWebMaterialsWithoutDingTalkIdentityOrSharedMemory() {
        AgentService service = privateAgent();
        AgentEntity agent = agents.selectById(1L);
        var origin = ChatOrigin.web("review-session", "admin", 1L, null);
        assertThrows(RuntimeException.class, () -> service.chat(1L, "review", "review-session", origin));
        agent.setRuntimeConfig("{\"isolatedToolContext\":true}");
        when(graph.chat("review", "review-session")).thenReturn("first answer");
        assertEquals("first answer", service.chat(1L, "review", "review-session", origin));
        verifyNoInteractions(recalls, lifecycle);
    }

    @Test void privateTurnIsNeverPublishedForSkillMiningOrMemoryExtraction() {
        privateAgent();
        var events = mock(ApplicationEventPublisher.class);
        var conversations = mock(ConversationService.class);
        new ConversationCompletionPublisher(events, conversations, null, agents)
                .publish(1L, "dingtalk:9:employee", "query", "employee record", "dingtalk", "owner");
        verifyNoInteractions(events, conversations);
    }

    @Test void promptAndCompactionDoNotReadSharedMemoryOrSpillToTheWorkspace() {
        privateAgent();
        AgentEntity agent = agents.selectById(1L);
        agent.setSystemPrompt("Use the personal records tool.");
        var builder = mock(AgentGraphBuilder.class, CALLS_REAL_METHODS);
        String prompt = ReflectionTestUtils.invokeMethod(builder, "buildEnhancedPrompt", agent, false, 100, Set.of());
        assertEquals(agent.getSystemPrompt(), prompt);

        var conversations = mock(ConversationService.class);
        var shared = new ConversationWindowManager(null, mock(MemoryManager.class), conversations);
        shared.setToolResultStorage(mock(vip.mate.agent.graph.executor.ToolResultStorage.class));
        var isolated = shared.privateSessionWindow();
        assertSame(conversations, ReflectionTestUtils.getField(isolated, "conversationService"));
        assertNull(ReflectionTestUtils.getField(isolated, "memoryManager"));
        assertNull(ReflectionTestUtils.getField(isolated, "toolResultStorage"));
    }
}
