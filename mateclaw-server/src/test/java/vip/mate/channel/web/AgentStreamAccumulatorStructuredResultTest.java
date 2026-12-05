package vip.mate.channel.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import vip.mate.agent.AgentService.StreamDelta;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AgentStreamAccumulatorStructuredResultTest {
    @Test
    void browserActionIsStreamedAndSavedOnlyInItsOriginalTurn() throws Exception {
        var mapper = new ObjectMapper();
        var tracker = new ChatStreamTracker(mapper);
        var sink = org.mockito.Mockito.mock(AgentStreamAccumulator.Sink.class);
        var first = new AgentStreamAccumulator(mapper, sink);
        var next = new AgentStreamAccumulator(mapper, sink);
        var received = new java.util.ArrayList<String>();
        var screenshot = Map.<String, Object>of("action", "screenshot", "screenshot", "preview");
        try {
            var handle = tracker.register("conv");
            tracker.bindBrowserTranscript(handle, first);
            tracker.addEventRelay("conv", (name, json) -> { if ("browser_action".equals(name)) received.add(json); });
            var publish = tracker.browserActionPublisher("conv");
            assertTrue(publish.publish(screenshot));
            assertEquals(mapper.valueToTree(screenshot), mapper.readTree(received.getFirst()));
            assertEquals("preview", mapper.readTree(first.toMetadataJson()).at("/browserActions/0/screenshot").asText());
            tracker.complete(handle);
            tracker.bindBrowserTranscript(tracker.register("conv"), next);
            assertFalse(publish.publish(screenshot));
            assertEquals(1, received.size());
            assertFalse(mapper.readTree(next.toMetadataJson()).has("browserActions"));
        } finally {
            tracker.onShutdown();
        }
    }

    @Test
    void persistsStructuredContentForExactCallAcrossDuplicateCompletions() throws Exception {
        var mapper = new ObjectMapper();
        var accumulator = new AgentStreamAccumulator(mapper, new AgentStreamAccumulator.Sink() {
            public void broadcast(String id, String event, Object payload) { }
            public void updatePhase(String id, String phase) { }
        });
        for (String id : List.of("first", "second")) {
            accumulator.accept(StreamDelta.event("tool_call_started", Map.of(
                    "toolCallId", id, "toolName", "chart", "arguments", "{}")), "conv");
        }
        var structured = Map.of("mateclawUi", Map.of("version", 1, "blocks", List.of()));
        var completed = StreamDelta.event("tool_call_completed", Map.of(
                "toolCallId", "first", "toolName", "chart", "result", "summary",
                "success", true, "structuredContent", structured));
        accumulator.accept(completed, "conv");
        accumulator.accept(completed, "conv");
        var metadata = mapper.readTree(accumulator.toMetadataJson());
        assertEquals(2, metadata.path("segments").size());
        assertEquals(mapper.valueToTree(structured), metadata.path("segments").get(0).path("structuredContent"));
        assertEquals(mapper.valueToTree(structured), metadata.path("toolCalls").get(0).path("structuredContent"));
        // Saving history marks unfinished tools interrupted; the duplicate must not complete it.
        assertEquals("interrupted", metadata.path("segments").get(1).path("status").asText());
        assertFalse(metadata.path("segments").get(1).has("structuredContent"));
    }
}
