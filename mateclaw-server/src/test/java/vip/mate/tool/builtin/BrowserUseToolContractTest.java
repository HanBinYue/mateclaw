package vip.mate.tool.builtin;

import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.impl.TargetClosedError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.common.net.SsrfProperties;
import vip.mate.tool.browser.BrowserLauncher;
import vip.mate.tool.browser.BrowserProperties;
import vip.mate.tool.mcp.runtime.McpToolResultCapture;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class BrowserUseToolContractTest {

    @Test
    void openReplacesClosedVisibleWindowAndPressActsOnceOnTheNewPage() {
        BrowserLauncher launcher = mock(BrowserLauncher.class);
        when(launcher.properties()).thenReturn(new BrowserProperties());
        Playwright driver = mock(Playwright.class);
        var closed = mock(BrowserLauncher.Result.class, RETURNS_DEEP_STUBS);
        var fresh = mock(BrowserLauncher.Result.class, RETURNS_DEEP_STUBS);
        for (var result : List.of(closed, fresh)) {
            when(result.isSuccess()).thenReturn(true);
            when(result.getBrowser().isConnected()).thenReturn(true);
            when(result.getPage().url()).thenReturn("about:blank");
        }
        // No protocol messages were pumped while the user closed the old window.
        when(closed.getPage().title()).thenThrow(new TargetClosedError());
        when(launcher.launch(driver, true)).thenReturn(closed, fresh);
        BrowserUseTool tool = new BrowserUseTool(null, launcher, null, new SsrfProperties(), null);
        ReflectionTestUtils.setField(tool, "sharedPlaywright", driver);

        try {
            var callback = ToolCallbacks.from(tool)[0];
            ToolContext context = new McpToolResultCapture().attach(new ToolContext(Map.of()));
            callback.call("{\"action\":\"start\",\"headed\":true}", context);
            callback.call("{\"action\":\"open\",\"url\":\"https://1.1.1.1/\"}", context);
            callback.call("{\"action\":\"press\",\"selector\":\".new-todo\",\"key\":\"Enter\"}", context);
            verify(launcher, times(2)).launch(driver, true);
            verify(closed.getPage(), never()).navigate(anyString());
            verify(fresh.getPage()).navigate("https://1.1.1.1/");
            verify(fresh.getPage().locator(".new-todo")).press("Enter");
        } finally {
            tool.cleanup();
        }
    }

    @Test
    void missingEvalCodeIsRecordedAsFailed() {
        BrowserUseTool tool = new BrowserUseTool(null, null, null, null, null);
        var capture = new McpToolResultCapture();
        ToolContext context = capture.attach(new ToolContext(Map.of()));

        String response = tool.browser_use("eval", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, context);

        assertTrue(capture.isError());
        assertEquals("code is required for action=eval", capture.errorText());
        assertTrue(response.contains(capture.errorText()));
    }

    @Test
    @DisplayName("CDP params are exposed to the model as a structured object")
    void cdpParamsUseStructuredMapSchema() throws NoSuchMethodException {
        Method method = BrowserUseTool.class.getMethod("browser_use",
                String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, Integer.class, String.class, String.class,
                Map.class, String.class, Boolean.class, Integer.class, String.class, ToolContext.class);

        assertEquals(Map.class, method.getParameterTypes()[10]);
    }

    @Test
    @DisplayName("Spring AI publishes CDP params as a JSON object schema")
    void generatedToolSchemaUsesObjectParams() {
        BrowserUseTool tool = new BrowserUseTool(null, null, null, null, null);

        String schema = ToolCallbacks.from(tool)[0].getToolDefinition().inputSchema();

        assertTrue(schema.matches("(?s).*\\\"params\\\"\\s*:\\s*\\{.*?\\\"type\\\"\\s*:\\s*\\\"object\\\".*"), schema);
    }
}
