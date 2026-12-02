package vip.mate.channel;

import org.junit.jupiter.api.Test;
import vip.mate.channel.controller.ChannelWebhookController;
import vip.mate.channel.dingtalk.DingTalkChannelAdapter;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateDingTalkIngressTest {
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
