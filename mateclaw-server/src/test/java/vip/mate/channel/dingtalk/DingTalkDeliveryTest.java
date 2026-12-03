package vip.mate.channel.dingtalk;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import vip.mate.agent.AgentService.StreamDelta;
import vip.mate.channel.ChannelMessage;
import vip.mate.channel.model.ChannelEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DingTalkDeliveryTest {
    @Test void shortMarkdownIsUnchanged() {
        assertEquals(java.util.List.of("中".repeat(3500)), DingTalkDelivery.chunks("中".repeat(3500)));
    }
    @Test void longUnicodeIsPreserved() {
        String text = "😀中文".repeat(2000);
        var chunks = DingTalkDelivery.chunks(text);
        assertTrue(chunks.size() > 1);
        assertEquals(text, String.join("", chunks));
        assertTrue(chunks.stream().allMatch(s -> s.length() <= 3000));
        assertTrue(chunks.stream().noneMatch(s -> Character.isHighSurrogate(s.charAt(s.length()-1))));
    }
    @Test void tablesRepeatHeaders() {
        String header = "| 名称 | 内容 |\n| --- | --- |\n";
        var chunks = DingTalkDelivery.chunks(header + "| 项目 | 内容内容内容 |\n".repeat(400));
        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(s -> s.startsWith(header) && s.length() <= 3000));
    }
    @Test void fencesRemainRenderable() {
        var chunks = DingTalkDelivery.chunks("```java\n" + "println();\n".repeat(600) + "```");
        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(s -> s.startsWith("```java\n") && s.endsWith("```")));
    }
    @Test void openingFenceReservesItsClosingMarker() {
        var chunks = DingTalkDelivery.chunks("a".repeat(2990) + "\n```java\n" + "x\n".repeat(400) + "```");
        assertTrue(chunks.stream().allMatch(s -> s.length() <= 3000));
    }
    @Test void longerFencesKeepTheirMarkerLength() {
        var chunks = DingTalkDelivery.chunks("````java\n" + "```\nprintln();\n".repeat(600) + "````");
        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(s -> s.startsWith("````java\n") && s.endsWith("````") && s.length() <= 3000));
    }
    @Test void webhookSplitsAndStopsOnBusinessFailure() throws Exception {
        var entity = new vip.mate.channel.model.ChannelEntity();
        entity.setId(1L); entity.setChannelType("dingtalk"); entity.setConfigJson("{}");
        var adapter = new DingTalkChannelAdapter(entity, null, new com.fasterxml.jackson.databind.ObjectMapper(), null);
        var client = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<String> response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        org.mockito.Mockito.when(response.statusCode()).thenReturn(200);
        org.mockito.Mockito.when(response.body()).thenReturn("{\"errcode\":310000}");
        org.mockito.Mockito.when(client.send(org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any())).thenReturn(response);
        var field = DingTalkChannelAdapter.class.getDeclaredField("httpClient"); field.setAccessible(true); field.set(adapter, client);
        var method = DingTalkChannelAdapter.class.getDeclaredMethod("sendMarkdownViaWebhook", String.class, String.class);
        method.setAccessible(true);
        var error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> method.invoke(adapter, "https://example.invalid/hook", "中".repeat(8000)));
        assertInstanceOf(IllegalStateException.class, error.getCause());
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(1)).send(
                org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any());
        org.mockito.Mockito.when(response.body()).thenReturn("{\"errcode\":0}");
        org.mockito.Mockito.clearInvocations(client);
        method.invoke(adapter, "https://example.invalid/hook", "中".repeat(8000));
        var requests = org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(3)).send(requests.capture(),
                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any());
        assertTrue(requests.getAllValues().stream().allMatch(r -> r.bodyPublisher().isPresent()));
    }

    @Test void webhookRequiresIntegerSuccessCode() {
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validateWebhook(200, "{}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validateWebhook(200, "{\"errcode\":\"0\"}"));
        assertDoesNotThrow(() -> DingTalkDelivery.validateWebhook(200, "{\"errcode\":0}"));
    }

    @Test void draftPromptRequiresEveryPlainTextPartToBeAccepted() throws Exception {
        var entity = new ChannelEntity();
        entity.setConfigJson("{}");
        var adapter = new DingTalkChannelAdapter(entity, null, new ObjectMapper(), null);
        var client = mock(HttpClient.class);
        ReflectionTestUtils.setField(adapter, "httpClient", client);
        @SuppressWarnings("unchecked") HttpResponse<String> response = mock(HttpResponse.class);
        when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"errcode\":0}", "{\"errcode\":310000}");

        var message = ChannelMessage.builder().senderId("staff").replyToken("https://example.invalid/hook").build();
        var turn = mock(DingTalkDraftConfirmations.Turn.class);
        String display = "📄差旅 *补助* ".repeat(160) + "\n请单独回复「确认提交」";
        when(turn.display()).thenReturn(display);
        assertEquals(display, String.join("", DingTalkDelivery.plainChunks(display)));
        assertThrows(IllegalStateException.class, () -> adapter.processStream(
                Flux.just(new StreamDelta("模型自行撰写的草稿", null)), message, "conversation", turn));
        verify(turn, never()).markDelivered();

        when(response.body()).thenReturn("{\"errcode\":0}");
        clearInvocations(client);
        assertEquals(display, adapter.processStream(Flux.empty(), message, "conversation", turn));
        verify(turn).markDelivered();
        var requests = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, times(DingTalkDelivery.plainChunks(display).size())).send(
                requests.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        var sent = new StringBuilder();
        for (var request : requests.getAllValues()) {
            var body = requestJson(request);
            assertEquals("text", body.path("msgtype").asText());
            sent.append(body.path("text").path("content").asText());
        }
        assertEquals(display, sent.toString());
    }

    @Test void cardModeSendsTrustedDraftInSeparateSingleChatMessage() throws Exception {
        var entity = new ChannelEntity();
        entity.setConfigJson("{\"message_type\":\"card\",\"card_template_id\":\"sample\",\"robot_code\":\"robot\"}");
        var adapter = new DingTalkChannelAdapter(entity, null, new ObjectMapper(), null);
        var card = mock(DingTalkAICardManager.class);
        ReflectionTestUtils.setField(adapter, "aiCardManager", card);
        when(card.createAndDeliverCard("sample", "staff", "1", "robot")).thenReturn("card");
        when(card.ensureAccessToken()).thenReturn("test");
        var client = mock(HttpClient.class);
        ReflectionTestUtils.setField(adapter, "httpClient", client);
        @SuppressWarnings("unchecked") HttpResponse<String> response = mock(HttpResponse.class);
        when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"processQueryKey\":\"ok\"}");
        var turn = mock(DingTalkDraftConfirmations.Turn.class);
        when(turn.display()).thenReturn("年假草稿\n请单独回复「确认提交」");
        var message = ChannelMessage.builder().senderId("staff").build();
        assertEquals("年假草稿\n请单独回复「确认提交」", adapter.processStream(
                Flux.just(new StreamDelta("模型提示", null)), message, "conversation", turn));
        verify(card, never()).appendContent(anyString(), anyString(), anyBoolean());
        verify(card).finishCard("card", "请查看本次单聊中的草稿确认提示。");
        verify(turn).markDelivered();
        var requests = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(requests.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        var body = requestJson(requests.getValue());
        assertEquals("sampleText", body.path("msgKey").asText());
        assertEquals("staff", body.path("userIds").path(0).asText());
        assertEquals(turn.display(), new ObjectMapper().readTree(body.path("msgParam").asText()).path("content").asText());
    }

    private com.fasterxml.jackson.databind.JsonNode requestJson(HttpRequest request) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        for (var buffer : JdkFlowAdapter.flowPublisherToFlux(request.bodyPublisher().orElseThrow()).toIterable()) {
            byte[] part = new byte[buffer.remaining()];
            buffer.get(part);
            bytes.write(part);
        }
        return new ObjectMapper().readTree(bytes.toByteArray());
    }

    @Test void robotReceiptRequiresAcceptedRecipientAndTrackingKey() {
        assertDoesNotThrow(() -> DingTalkDelivery.validateRobotReceipt(200,
                "{\"processQueryKey\":\"ok\",\"invalidStaffIdList\":[],\"flowControlledStaffIdList\":[]}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validateRobotReceipt(200, "{}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validateRobotReceipt(200,
                "{\"processQueryKey\":\"ok\",\"invalidStaffIdList\":[\"staff\"]}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validateRobotReceipt(200,
                "{\"processQueryKey\":\"ok\",\"flowControlledStaffIdList\":[\"staff\"]}"));
    }
    @Test void rejectsBusinessAndHttpFailures() {
        assertDoesNotThrow(() -> DingTalkDelivery.validate(200, "{\"errcode\":0}"));
        assertDoesNotThrow(() -> DingTalkDelivery.validate(200, "{\"processQueryKey\":\"ok\"}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validate(200, "{\"errcode\":310000,\"errmsg\":\"denied\"}"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validate(500, "oops"));
        assertThrows(IllegalStateException.class, () -> DingTalkDelivery.validate(200, "garbage"));
    }
}
