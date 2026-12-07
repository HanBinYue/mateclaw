package vip.mate.tool.builtin;

import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.impl.TargetClosedError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.common.net.SsrfProperties;
import vip.mate.tool.browser.BrowserLauncher;
import vip.mate.tool.browser.BrowserProperties;
import vip.mate.tool.browser.BrowserPrivacyGuard;
import vip.mate.tool.mcp.runtime.McpToolResultCapture;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class BrowserUseToolContractTest {

    @Test
    void handedOffWindowSurvivesOnlyUntilTheNextTurnAndExternalWindowStaysOpen() {
        BrowserLauncher launcher = mock(BrowserLauncher.class);
        when(launcher.properties()).thenReturn(new BrowserProperties());
        Playwright driver = mock(Playwright.class);
        var own = mock(BrowserLauncher.Result.class, RETURNS_DEEP_STUBS);
        var attached = mock(BrowserLauncher.Result.class, RETURNS_DEEP_STUBS);
        for (var result : List.of(own, attached)) {
            when(result.isSuccess()).thenReturn(true);
            when(result.getPage().url()).thenReturn("about:blank");
        }
        when(attached.isConnectedViaCdp()).thenReturn(true);
        when(attached.getOwnedProcess()).thenReturn(null);
        when(launcher.launch(driver, true)).thenReturn(own, own, attached);
        BrowserUseTool tool = new BrowserUseTool(null, launcher, null, new SsrfProperties(), null);
        ReflectionTestUtils.setField(tool, "sharedPlaywright", driver);
        var callback = ToolCallbacks.from(tool)[0];
        ToolContext ctx = new McpToolResultCapture().attach(new ToolContext(Map.of()));
        try (var scope = ToolExecutionContext.openScope("test-window", "employee", null)) {
            try (var turn = tool.beginTurn("test-window")) {
                callback.call("{\"action\":\"start\",\"headed\":true}", ctx);
                callback.call("{\"action\":\"handoff\"}", ctx);
                turn.completed();
            }
            verify(own.getBrowser(), never()).close();
            try (var resumed = tool.beginTurn("test-window")) {
                resumed.completed();
            }
            verify(own.getBrowser()).close();
            try (var cancelled = tool.beginTurn("test-window")) {
                callback.call("{\"action\":\"start\",\"headed\":true}", ctx);
                callback.call("{\"action\":\"handoff\"}", ctx);
            }
            verify(own.getBrowser(), times(2)).close();
            try (var external = tool.beginTurn("test-window")) {
                callback.call("{\"action\":\"start\",\"headed\":true}", ctx);
                external.completed();
            }
            verify(attached.getBrowser(), never()).close();
            verify(attached.getContext(), never()).close();
        } finally {
            tool.cleanup();
        }
    }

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

        String response = ToolCallbacks.from(tool)[0].call("{\"action\":\"eval\"}", context);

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
                Map.class, String.class, Boolean.class, Integer.class, String.class, Boolean.class,
                String.class, Boolean.class, ToolContext.class);

        assertEquals(Map.class, method.getParameterTypes()[10]);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fillAndPressOnceThenCaptureTheFinalClick(boolean screenshotAvailable) {
        BrowserLauncher launcher = mock(BrowserLauncher.class);
        when(launcher.properties()).thenReturn(new BrowserProperties());
        Playwright driver = mock(Playwright.class);
        var launched = mock(BrowserLauncher.Result.class, RETURNS_DEEP_STUBS);
        when(launcher.launch(driver, true)).thenReturn(launched);
        when(launched.isSuccess()).thenReturn(true);
        when(launched.getBrowser().isConnected()).thenReturn(true);
        Page page = launched.getPage();
        when(page.url()).thenReturn("https://example.org/");
        when(page.title()).thenReturn("Example");
        if (screenshotAvailable) {
            when(page.screenshot(any(Page.ScreenshotOptions.class))).thenReturn(new byte[]{1, 2});
            when(page.evaluate(anyString(), any())).thenReturn("Only remaining item");
        } else {
            when(page.screenshot(any(Page.ScreenshotOptions.class))).thenThrow(new PlaywrightException("target closed"));
        }
        var tool = new BrowserUseTool(null, launcher, null, new SsrfProperties(), mock(BrowserPrivacyGuard.class));
        ReflectionTestUtils.setField(tool, "sharedPlaywright", driver);
        try {
            var callback = ToolCallbacks.from(tool)[0];
            var capture = new McpToolResultCapture();
            var context = capture.attach(new ToolContext(Map.of()));
            callback.call("{\"action\":\"start\",\"headed\":true}", context);
            String commitInput = screenshotAvailable ? "\"submit\":true" : "\"key\":\"Enter\"";
            callback.call("{\"action\":\"type\",\"selector\":\"input\",\"text\":\"new item\"," + commitInput + "}", context);
            callback.call("{\"action\":\"evaluate\",\"script\":\"document.title\"}", context);
            String result = callback.call("{\"action\":\"click\",\"selector\":\"a\",\"captureScreenshot\":true}", context);

            verify(page).fill("input", "new item");
            verify(page.locator("input")).press("Enter");
            verify(page).evaluate("document.title");
            verify(page).click("a");
            verify(page).screenshot(any(Page.ScreenshotOptions.class));
            assertEquals(!screenshotAvailable, capture.isError());
            assertTrue(result.contains("completedAction"));
            assertTrue(result.contains(screenshotAvailable ? "Only remaining item" : "retry only the image"));
        } finally {
            tool.cleanup();
        }
    }

    @Test
    @DisplayName("Spring AI publishes CDP params as a JSON object schema")
    void generatedToolSchemaUsesObjectParams() {
        BrowserUseTool tool = new BrowserUseTool(null, null, null, null, null);

        String schema = ToolCallbacks.from(tool)[0].getToolDefinition().inputSchema();

        assertTrue(schema.matches("(?s).*\\\"params\\\"\\s*:\\s*\\{.*?\\\"type\\\"\\s*:\\s*\\\"object\\\".*"), schema);
    }
}
