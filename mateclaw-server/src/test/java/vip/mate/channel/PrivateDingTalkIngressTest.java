package vip.mate.channel;

import org.junit.jupiter.api.Test;
import vip.mate.channel.controller.ChannelWebhookController;
import vip.mate.channel.dingtalk.DingTalkChannelAdapter;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateDingTalkIngressTest {
    @Test
    void numberFreeConsentRequiresOneUnmodifiedPrivateTextEvent() {
        var adapter = mock(DingTalkChannelAdapter.class);
        when(adapter.isStreamMode()).thenReturn(true);
        var sentAt = Instant.parse("2026-12-03T02:00:00Z");
        var event = Map.of("conversationType", "1", "senderStaffId", "staff-1", "msgtype", "text",
                "text", Map.of("content", "确认提交"), "createAt", sentAt.toEpochMilli());
        var message = ChannelMessage.builder().senderId("staff-1").content("确认提交").rawPayload(event)
                .timestamp(LocalDateTime.ofInstant(sentAt.plusSeconds(30), ZoneId.systemDefault())).build();
        assertTrue(ChannelMessageRouter.isBareConfirmation(message, adapter));
        assertNull(ChannelMessageRouter.confirmedActionRef(message, adapter));
        assertEquals(sentAt, ChannelMessageRouter.confirmationReceivedAt(message));
        message.setDebounceMerged(true);
        assertFalse(ChannelMessageRouter.isBareConfirmation(message, adapter));
        message.setDebounceMerged(false);
        message.setContent("确认提交\n但先把行程改到明天");
        assertFalse(ChannelMessageRouter.isBareConfirmation(message, adapter));
        message.setContent("确认提交");
        message.setRawPayload(Map.of("conversationType", "1", "senderStaffId", "staff-1",
                "msgtype", "richText", "text", Map.of("content", "确认提交")));
        assertFalse(ChannelMessageRouter.isBareConfirmation(message, adapter));
        assertNull(ChannelMessageRouter.confirmationReceivedAt(message));
        message.setRawPayload(event);
        message.setChatId("room");
        assertFalse(ChannelMessageRouter.isBareConfirmation(message, adapter));
    }

    @Test
    void onlyAStandaloneVerifiedTextTurnConfirmsItsReference() {
        var adapter = mock(DingTalkChannelAdapter.class);
        when(adapter.isStreamMode()).thenReturn(true);
        var command = "确认提交 A011223344FF";
        var event = Map.of("conversationType", "1", "senderStaffId", "staff-1",
                "msgtype", "text", "text", Map.of("content", command));
        var message = ChannelMessage.builder().senderId("staff-1").content(command).rawPayload(event).build();
        assertEquals("A011223344FF", ChannelMessageRouter.confirmedActionRef(message, adapter));
        message.setContent(command + "\n改成明天");
        assertNull(ChannelMessageRouter.confirmedActionRef(message, adapter));
        message.setContent(command);
        message.setRawPayload(Map.of("conversationType", "1", "senderStaffId", "staff-1",
                "msgtype", "audio", "text", Map.of("content", command)));
        assertNull(ChannelMessageRouter.confirmedActionRef(message, adapter));
        message.setRawPayload(event);
        message.setChatId("room");
        assertNull(ChannelMessageRouter.confirmedActionRef(message, adapter));
    }

    @Test
    void aStreamChannelOnlyReceivesItsSdkEvents() {
        var adapter = mock(DingTalkChannelAdapter.class);
        when(adapter.getConnectionMode()).thenReturn("stream");
        var manager = mock(ChannelManager.class);
        when(manager.getAdapterByType("dingtalk")).thenReturn(Optional.of(adapter));
        new ChannelWebhookController(manager, null, null).dingtalkWebhook(Map.of());
        verify(adapter, never()).handleWebhook(anyMap());
    }

    @Test
    void aPersonalLookupRequiresAStaffMemberInADirectStreamMessage() {
        var adapter = mock(DingTalkChannelAdapter.class);
        when(adapter.isStreamMode()).thenReturn(true);
        var message = ChannelMessage.builder().senderId("staff-1")
                .rawPayload(Map.of("conversationType", "1", "senderStaffId", "staff-1")).build();
        assertTrue(ChannelMessageRouter.isVerifiedDingTalkDirectMessage(message, adapter));
        message.setChatId("room");
        assertFalse(ChannelMessageRouter.isVerifiedDingTalkDirectMessage(message, adapter));
        message.setChatId(null);
        message.setRawPayload(Map.of("conversationType", "1"));
        assertFalse(ChannelMessageRouter.isVerifiedDingTalkDirectMessage(message, adapter));
    }
}
