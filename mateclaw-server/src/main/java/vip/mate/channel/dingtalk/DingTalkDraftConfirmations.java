package vip.mate.channel.dingtalk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;
import vip.mate.agent.context.ChatOrigin;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** One delivered draft may be confirmed by the next verified text reply in the same private chat. */
@Component
public final class DingTalkDraftConfirmations {
    private static final Duration LIFETIME = Duration.ofMinutes(10);
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern REFERENCE = Pattern.compile("[0-9A-F]{12}");
    private static final String MULTIPLE = "这次生成了多份草稿。请告诉我要先办理哪一项，我会单独发出该项摘要供你确认。";
    private static final String STALE = "草稿已过期，请重新生成摘要后再确认。";
    private final Cache<Key, Turn> turns = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(LIFETIME).build();

    private record Key(long workspace, long agent, Long channel, String conversation, String sender) {}
    public record Confirmed(String ref, String audience, String confirmTool) {}
    public record DeliveryReceipt(String receipt, String confirmationMessage, Instant expiresAt) {}
    public static final String SUBMIT = "确认提交";
    public static final String APPROVE = "确认审批";
    private record Preview(Confirmed confirmation, Instant expires, String text, String reply) {}

    private static Key key(ChatOrigin o) {
        if (isWebOrigin(o)) {
            return new Key(o.workspaceId(), o.agentId(), null, o.conversationId(), o.requesterUserId().toString());
        }
        if (o == null || o.cronOrigin() || !"dingtalk".equals(o.channelType()) || o.chatId() != null
                || o.workspaceId() == null || o.agentId() == null || o.channelId() == null
                || o.conversationId() == null || o.conversationId().isBlank()
                || o.requesterId() == null || o.requesterId().isBlank()) return null;
        return new Key(o.workspaceId(), o.agentId(), o.channelId(), o.conversationId(), o.requesterId());
    }

    public static boolean isWebOrigin(ChatOrigin o) {
        return o != null && "web".equals(o.channelType()) && !o.cronOrigin() && o.channelId() == null
                && o.channelTarget() == null && o.chatId() == null && o.executionAttribution() == null
                && (o.selectedGoalId() == null || o.selectedGoalId() == 0)
                && o.workspaceId() != null && o.agentId() != null && o.originMessageId() != null
                && o.requesterUserId() != null && o.requesterUserId() > 0
                && o.requesterId() != null && !o.requesterId().isBlank() && !"system".equals(o.requesterId())
                && o.conversationId() != null && !o.conversationId().isBlank();
    }

    public boolean isActiveWebTurn(ChatOrigin origin) {
        Turn turn = isWebOrigin(origin) ? turnFor(origin) : null;
        return turn != null && !turn.finished;
    }

    /** Called only at verified channel ingress. Replacing the turn also consumes any prior offer. */
    public Confirmed begin(ChatOrigin origin, String reply, Instant receivedAt) {
        return begin(origin, reply, receivedAt, null);
    }

    public Confirmed begin(ChatOrigin origin, String reply, Instant receivedAt, Long previousAssistantId) {
        Key key = key(origin);
        if (key == null || origin.originMessageId() == null) return null;
        var confirmation = new AtomicReference<Confirmed>();
        turns.asMap().compute(key, (k, previous) -> {
            if (previous != null && reply != null && !previous.messageId.equals(origin.originMessageId())
                    && (!isWebOrigin(origin) || previousAssistantId != null && previousAssistantId.equals(previous.displayedMessageId))) {
                confirmation.set(previous.confirmedAt(receivedAt, reply));
            }
            return new Turn(origin.originMessageId());
        });
        return confirmation.get();
    }

    /** Called under web turn admission, before saving a user message. A stale tab leaves the current offer intact. */
    public Confirmed claimWebButton(ChatOrigin displayedOrigin, String receipt, Long lastAssistantId,
                                    String reply, Instant receivedAt) {
        if (!isWebOrigin(displayedOrigin) || receipt == null || lastAssistantId == null) return null;
        var claimed = new AtomicReference<Confirmed>();
        turns.asMap().computeIfPresent(key(displayedOrigin), (k, prior) -> {
            synchronized (prior) {
                if (prior.messageId.equals(displayedOrigin.originMessageId())
                        && lastAssistantId.equals(prior.displayedMessageId) && receipt.equals(prior.receipt)) {
                    claimed.set(prior.confirmedAt(receivedAt, reply));
                }
            }
            return claimed.get() == null ? prior : null;
        });
        return claimed.get();
    }

    public void clear(ChatOrigin origin) {
        Key key = key(origin);
        if (key != null) turns.invalidate(key);
    }

    public Turn turnFor(ChatOrigin origin) {
        Key key = key(origin);
        Turn turn = key != null ? turns.getIfPresent(key) : null;
        return turn != null && turn.messageId.equals(origin.originMessageId()) ? turn : null;
    }

    /** The connector returned a business result from a prepare call or an authorized submit call. */
    public void observe(ChatOrigin origin, String audience, String confirmTool, String raw) {
        Turn turn = turnFor(origin);
        if (turn == null || audience == null || raw == null || raw.length() > 128_000
                || (confirmTool == null && origin.confirmedActionRef() == null)) return;
        try {
            JsonNode result = JSON.readTree(raw);
            if (result == null) return;
            // ApplicationMcpToolCallback returns the protocol content array. The progress path returns plain text.
            if (result.isArray()) {
                if (result.size() != 1) return;
                JsonNode part = result.get(0);
                if (!part.path("text").isTextual() || !"text".equals(part.path("type").asText("text"))) return;
                result = JSON.readTree(part.get("text").textValue());
                if (result == null) return;
            }
            if (result.path("submitted").isBoolean() && !result.path("submitted").booleanValue()
                    && result.path("review").path("passed").isBoolean()
                    && !result.path("review").path("passed").booleanValue()) {
                String message = result.path("reviewMessage").textValue();
                turn.reject(message != null && !message.isBlank() && message.length() <= 16_000 ? message : null);
                return;
            }
            if (confirmTool == null) return; // A submit call cannot issue a replacement draft.
            JsonNode preview = result.path("confirmationPreview");
            JsonNode draft = result.path("draft");
            String ref = preview.path("ref").asText("");
            String expiry = preview.path("expiresAt").asText("");
            String text = preview.path("text").asText("");
            String reply = result.path("confirmationMessage").asText(SUBMIT);
            if (!REFERENCE.matcher(ref).matches() || !ref.equals(draft.path("draftId").asText())
                    || !expiry.equals(draft.path("expiresAt").asText()) || expiry.isEmpty()
                    || !(SUBMIT.equals(reply) || APPROVE.equals(reply))
                    || text.length() > 16_000 || !text.endsWith("\n请单独回复「" + reply + "」")) return;
            turn.offer(new Preview(new Confirmed(ref, audience, confirmTool), Instant.parse(expiry), text, reply));
        } catch (JsonProcessingException | DateTimeParseException ignored) {
            // Old connectors and unsuccessful business reviews have no usable confirmation offer.
        }
    }

    public static final class Turn {
        private final Long messageId;
        private Preview offer;
        private Preview displayed;
        private Instant delivered;
        private String receipt;
        private volatile Long displayedMessageId;
        private volatile boolean finished;
        private boolean multiple;
        private String rejectedReview;

        private Turn(Long messageId) { this.messageId = messageId; }

        private synchronized void offer(Preview preview) {
            if (offer != null && !offer.equals(preview)) multiple = true;
            offer = preview;
        }

        private synchronized void reject(String review) {
            rejectedReview = review;
            offer = null;
            multiple = false;
            displayed = null;
            delivered = null;
        }

        /** The adapter must send this exact text and wait for a positive delivery acknowledgement. */
        public synchronized String display() {
            if (rejectedReview != null) return rejectedReview;
            if (multiple) return MULTIPLE;
            if (offer == null) return null;
            if (!Instant.now().isBefore(offer.expires)) return STALE;
            displayed = offer;
            return displayed.text;
        }

        public synchronized void markDelivered() {
            if (!multiple && displayed != null && Objects.equals(displayed, offer)) delivered = Instant.now();
        }

        public void finish() { finished = true; }

        public synchronized DeliveryReceipt issueReceipt(Long savedAssistantId) {
            if (savedAssistantId == null || displayed == null || multiple || !Objects.equals(displayed, offer)) return null;
            displayedMessageId = savedAssistantId;
            receipt = UUID.randomUUID().toString();
            return new DeliveryReceipt(receipt, displayed.reply, displayed.expires);
        }

        public synchronized boolean acknowledge(String value) {
            if (receipt == null || !receipt.equals(value)) return false;
            if (delivered == null) markDelivered();
            return delivered != null;
        }

        private synchronized Confirmed confirmedAt(Instant received, String reply) {
            if (multiple || delivered == null || received == null || received.isBefore(delivered)
                    || !displayed.reply.equals(reply)
                    || !Instant.now().isBefore(displayed.expires)) return null;
            return displayed.confirmation;
        }
    }
}
