package vip.mate.agent.graph.guard;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.graph.state.MateClawStateAccessor;
import vip.mate.agent.graph.state.ActionExecutionLedger;
import vip.mate.agent.runtime.state.RunState;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** One-shot, bounded in-process reports for explicitly selected fictional policy lab turns. */
public final class PolicyLabDiagnostics {
    public static final String TOKEN_HEADER = "X-MateClaw-Policy-Lab-Diagnostic";
    public static final String CASE_HEADER = "X-MateClaw-Policy-Lab-Case";
    private static final Pattern CONVERSATION = Pattern.compile("policy-lab-[0-9a-f]{32}");
    private static final String BLIND_PREFIX = "policy-blind-";
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CASE = Pattern.compile("SY-10[123]");
    private static final Pattern JSON_FENCE = Pattern.compile("^`{3}(?:json)?[ \\t]*\\R(.*)\\R[ \\t]*`{3}$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern THINKING_MARKUP = Pattern.compile("</?think(?:ing)?(?:>|\\s)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> BUSINESS_FIELDS = Set.of("decision", "limitCny", "excessCny",
            "possibleLimitsCny", "requests", "citations");
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final int MAX_ROUNDS = 16;
    private static final int MAX_CANDIDATE_CHARS = 32768;
    private static final Cache<String, Turn> TURNS = Caffeine.newBuilder()
            .maximumSize(32).expireAfterWrite(Duration.ofMinutes(15)).build();

    private PolicyLabDiagnostics() {}

    public record Round(String candidate, String candidateStatus, String reviewerDecision,
                        String reason, String revisionCategory, String outcome, String diagnostic) {}
    public record CapturedCall(String id, String name, boolean success) {}
    public record FirstDraft(String status, String text, List<CapturedCall> calls) {}
    public record Report(String caseId, List<Round> rounds, boolean roundLimitReached, FirstDraft firstDraft) {}

    public static boolean validRequest(String conversation, String token, String caseId) {
        if (conversation == null || token == null || caseId == null || !TOKEN.matcher(token).matches()) return false;
        return (CASE.matcher(caseId).matches() && CONVERSATION.matcher(conversation).matches())
                || (TOKEN.matcher(caseId).matches() && conversation.equals(BLIND_PREFIX + caseId));
    }

    /** The Web controller has checked the actual peer, principal, workspace and employee.
     * The persisted user's message id scopes collection to this turn even after disconnect. */
    public static boolean open(String conversation, String token, String caseId, Long owner, Long agent, Long messageId) {
        if (!validRequest(conversation, token, caseId) || owner == null || agent == null || messageId == null) return false;
        return TURNS.asMap().putIfAbsent(conversation, new Turn(token, caseId, owner, agent, messageId)) == null;
    }

    static void record(String conversation, RunState state, String candidate, TaskFinalizationGate.Verdict verdict,
                       String category, String outcome, String diagnostic) {
        if (conversation == null || conversation.startsWith(BLIND_PREFIX)) return;
        Turn turn = boundTurn(conversation, state);
        if (turn == null) return;
        synchronized (turn) {
            if (turn.rounds.size() == MAX_ROUNDS) {
                turn.roundLimitReached = true;
                return;
            }
            String status = candidateStatus(candidate);
            turn.rounds.add(new Round("AVAILABLE".equals(status) ? candidate : null, status,
                    verdict == null ? null : verdict.decision().name(), verdict == null ? null : verdict.reason(),
                    category, outcome, diagnostic));
        }
    }

    private static Turn boundTurn(String conversation, RunState state) {
        Turn turn = TURNS.getIfPresent(conversation);
        if (turn == null || state == null) return null;
        ChatOrigin origin = new MateClawStateAccessor(state).chatOrigin();
        if (origin == null || !conversation.equals(origin.conversationId()) || !Long.valueOf(1).equals(origin.workspaceId())
                || !turn.agent.equals(origin.agentId()) || !turn.owner.equals(origin.requesterUserId())
                || !turn.messageId.equals(origin.originMessageId())) return null;
        return turn;
    }

    /** Record the response text, never the reasoning channel. A later candidate cannot replace the first. */
    public static void captureBlindDraft(String conversation, RunState state, String text, boolean partial,
                                         ActionExecutionLedger ledger) {
        if (conversation == null || !conversation.startsWith(BLIND_PREFIX)) return;
        Turn turn = boundTurn(conversation, state);
        if (turn == null) return;
        synchronized (turn) {
            if (turn.firstDraft != null) return;
            String status = "AVAILABLE";
            if (partial) status = "PARTIAL";
            else if (text == null || text.isBlank()) status = "EMPTY";
            else if (text.length() > MAX_CANDIDATE_CHARS) status = "TOO_LARGE";
            else if (THINKING_MARKUP.matcher(text).find()) status = "MIXED_CHANNELS";
            else if (ledger.receipts().size() > 128) status = "TOO_MANY_CALLS";
            if (!status.equals("AVAILABLE")) {
                turn.firstDraft = new FirstDraft(status, null, List.of());
                return;
            }
            var calls = ledger.receipts().values().stream().map(r -> new CapturedCall(r.toolCallId(), r.toolName(),
                    r.status() == ActionExecutionLedger.Status.SUCCEEDED)).toList();
            turn.firstDraft = new FirstDraft(status, text, calls);
        }
    }

    public static String candidateStatus(String candidate) {
        if (candidate == null || candidate.isBlank()) return "MISSING";
        if (candidate.length() > MAX_CANDIDATE_CHARS) return "TOO_LARGE";
        return businessCandidate(candidate) == null ? "NON_BUSINESS_JSON" : "AVAILABLE";
    }

    static com.fasterxml.jackson.databind.node.ObjectNode businessCandidate(String candidate) {
        if (candidate == null || candidate.length() > MAX_CANDIDATE_CHARS || THINKING_MARKUP.matcher(candidate).find()) return null;
        String text = candidate.strip();
        var fenced = JSON_FENCE.matcher(text);
        if (fenced.matches()) text = fenced.group(1);
        try {
            var value = JSON.readTree(text);
            if (!(value instanceof com.fasterxml.jackson.databind.node.ObjectNode object) || value.isEmpty()) return null;
            for (var fields = value.fieldNames(); fields.hasNext();) {
                if (!BUSINESS_FIELDS.contains(fields.next())) return null;
            }
            return object;
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    /** Wrong or replayed credentials reveal and consume nothing. */
    public static Report take(String conversation, String token, String caseId, Long owner) {
        if (!validRequest(conversation, token, caseId)) return null;
        Turn turn = TURNS.getIfPresent(conversation);
        if (turn == null || !Objects.equals(owner, turn.owner) || !turn.caseId.equals(caseId) || !turn.token.equals(token)) return null;
        synchronized (turn) {
            if (!TURNS.asMap().remove(conversation, turn)) return null;
            return new Report(turn.caseId, List.copyOf(turn.rounds), turn.roundLimitReached, turn.firstDraft);
        }
    }

    private static final class Turn {
        final String token, caseId;
        final Long owner, agent, messageId;
        final List<Round> rounds = new ArrayList<>();
        boolean roundLimitReached;
        FirstDraft firstDraft;

        Turn(String token, String caseId, Long owner, Long agent, Long messageId) {
            this.token = token;
            this.caseId = caseId;
            this.owner = owner;
            this.agent = agent;
            this.messageId = messageId;
        }
    }
}
