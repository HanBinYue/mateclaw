package vip.mate.agent.graph.guard;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** A source-field comparison for the fictional policy-review connector. Policy consequences belong to the reviewer. */
public record PolicyReviewFacts(String caseId, BigDecimal claimedAmountCny, String grade, String homeProvince,
                                String destinationProvince, String tripCity, String tripPurpose, LocalDate departureDate, LocalDate returnDate,
                                Map<String, ReadPolicy> policies, ConditionEvidence hostPaidMeals) {
    public record ReadPolicy(String version, Map<String, String> articles) {}
    public enum ConditionEvidence { APPLIES, DOES_NOT_APPLY, UNKNOWN, UNSUPPORTED }
    private static final Pattern ARTICLE = Pattern.compile("^(第[一二三四五六七八九十百零〇0-9]+条)", Pattern.MULTILINE);
    private static final String NUMBER = "(?:0|[1-9][0-9]{0,14})(?:\\.[0-9]{1,8})?";
    private static final Pattern TARIFF_SENTENCE = Pattern.compile("[^。；;！？]+");
    private static final Pattern TARIFF_CLAUSE = Pattern.compile("[^，,]+");
    private static final Pattern DAILY_RATE = Pattern.compile("\\s*(省内|省外)\\s*每人\\s*每天\\s*最高\\s*(" + NUMBER + ")\\s*(元)\\s*",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern PERCENT = Pattern.compile("(" + NUMBER + ")\\h*[%％]");
    private static final Pattern HOST_MEAL_RULE = Pattern.compile("主办方承担当日全部伙食费用的[，,]当日补助上限按"
            + "(?<rateArticle>第[一二三四五六七八九十百零〇0-9]+条)对应标准的" + NUMBER + "[%％]核定[。.]"
            + "(?:申请人应提供(?<materials>[\\p{IsHan}]{1,64})[，,]说明主办方是否承担全部伙食费用[；;]"
            + "情况未明确时[，,]应补充该信息后核定[。.])?");
    private static final Pattern DOCUMENT_QUALIFIER = Pattern.compile("但|除|若|如|只|仅|且|并|须|需|应|不得|限定|必|盖章|签章|签字|批准");
    private static final String DAY = "(?:当日|当天)";
    private static final Pattern HOST_PAID = Pattern.compile("(?:主办方(?:已)?(?:承担|支付)(?:了)?" + DAY + "全部伙食费用|"
            + DAY + "(?:早餐、午餐、晚餐全部|三餐(?:全部|均))由主办方(?:统一)?(?:提供并支付|支付餐费)"
            + "(?:[，,]参会人员无需另付餐费)?)");
    private static final Pattern HOST_DID_NOT_PAY_ALL = Pattern.compile("(?:主办方(?:未|没有)(?:承担|支付)" + DAY
            + "全部伙食费用|主办方(?:仅|只)承担" + DAY + "(?:早餐|午餐|晚餐)(?:费用|餐费)|"
            + DAY + "(?:全部伙食费用|三餐费用)(?:均)?由(?:参会人员|员工)(?:自行承担|自理))");
    private static final Pattern QUALIFIED_STATEMENT = Pattern.compile(
            "[?？]|是否|不确定|尚不明确|不能确认|尚未确认|尚未核实|待核实|待确认|尚待|未确定|暂定|拟|计划|预计|可能|假设|若|如|据称|据说|听说|传闻|更正|撤回|取消|未执行");
    private static final Pattern STATED_DATE = Pattern.compile("(?<![0-9])([0-9]{4})(?:年|-)([0-9]{1,2})(?:月|-)([0-9]{1,2})(?:日|(?![0-9]))");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public static Optional<PolicyReviewFacts> from(String renderedFacts) {
        if (renderedFacts == null || renderedFacts.isBlank()) return Optional.empty();
        JsonNode projection = parse(renderedFacts);
        if (projection == null || !projection.path("successfulSubstantiveCalls").isArray()) return Optional.empty();
        JsonNode source = null;
        List<JsonNode> documents = new ArrayList<>();
        for (JsonNode call : projection.get("successfulSubstantiveCalls")) {
            if (!call.path("resultComplete").isBoolean() || !call.path("resultComplete").booleanValue()) continue;
            JsonNode result = call.path("resultSummary");
            if (result.isTextual()) result = parse(result.textValue());
            if (result == null || !result.isObject()) continue;
            if (result.has("documents") || result.has("documentId")) documents.add(result);
            if (!result.has("caseId") || !result.has("form")) continue;
            if (source != null && !source.equals(result)) return Optional.empty();
            source = result;
        }
        if (source == null) return Optional.empty();
        try {
            String caseId = textAt(source, "/caseId");
            String employee = textAt(source, "/form/employeeId");
            String tripCity = textAt(source, "/trip/destination");
            String purpose = source.at("/trip/purpose").textValue();
            if (!employee.equals(textAt(source, "/personnel/employeeId")) || !employee.equals(textAt(source, "/trip/employeeId"))
                    || !textAt(source, "/form/tripId").equals(textAt(source, "/trip/id"))
                    || !tripCity.equals(textAt(source, "/destination/city"))) return Optional.empty();
            JsonNode amount = source.at("/form/claimedAmountCny");
            if (!amount.isNumber()) return Optional.empty();
            LocalDate departure = LocalDate.parse(textAt(source, "/trip/departureDate"));
            LocalDate returned = LocalDate.parse(textAt(source, "/trip/returnDate"));
            if (departure.isAfter(returned)) return Optional.empty();
            Map<String, ReadPolicy> policies = matchedPolicies(documents, caseId, returned);
            if (policies.isEmpty()) return Optional.empty();
            return Optional.of(new PolicyReviewFacts(caseId, amount.decimalValue(), textAt(source, "/personnel/grade"),
                    textAt(source, "/personnel/homeProvince"),
                    textAt(source, "/destination/province"), tripCity, purpose == null ? "" : purpose, departure, returned, policies,
                    hostMealEvidence(source.path("attachments"), departure)));
        } catch (IllegalArgumentException | DateTimeParseException invalidSource) {
            return Optional.empty();
        }
    }

    public static Optional<PolicyReviewFacts> from(String renderedFacts, String expectedCaseId) {
        return from(renderedFacts).filter(facts -> facts.caseId().equals(expectedCaseId));
    }

    public long days() {
        return ChronoUnit.DAYS.between(departureDate, returnDate) + 1;
    }

    /** Exact source article from an observed, catalog-matched policy in force on the return date. */
    public String passage(String documentId, String article) {
        if (documentId == null || article == null) return null;
        ReadPolicy policy = policies.get(documentId);
        return policy == null ? null : policy.articles.get(article);
    }

    public boolean cites(String documentId, String article, String quote) {
        String passage = passage(documentId, article);
        return passage != null && quote != null && !quote.isBlank() && passage.contains(quote);
    }

    /** Include unrecognised percentage expressions so they cannot silently disappear from a decision. */
    public Set<String> percentageArticles(String documentId) {
        ReadPolicy policy = documentId == null ? null : policies.get(documentId);
        if (policy == null) return Set.of();
        var articles = new TreeSet<String>();
        policy.articles().forEach((article, body) -> {
            if (body.contains("%") || body.contains("％") || body.contains("百分之")) articles.add(article);
        });
        return Set.copyOf(articles);
    }

    /** Checks the condition of the current connector's single-day host-paid meal clause against case attachments. */
    public ConditionEvidence conditionEvidence(String doc, String article) {
        return conditionEvidence(doc, article, null);
    }

    /** A selected rate article must be the one this entire adjustment provision refers to. */
    public ConditionEvidence conditionEvidence(String doc, String article, String rateArticle) {
        String passage = passage(doc, article);
        if (passage == null || days() != 1 || factor(doc, article, passage).isEmpty()) return ConditionEvidence.UNSUPPORTED;
        var rule = HOST_MEAL_RULE.matcher(passage.substring(article.length()).replaceAll("(?U)\\s+", ""));
        if (!rule.matches()) return ConditionEvidence.UNSUPPORTED;
        String reference = rule.group("rateArticle");
        if (rateArticle != null && !rateArticle.equals(reference)
                || dailyRate(doc, reference, passage(doc, reference)).isEmpty()) return ConditionEvidence.UNSUPPORTED;
        String materials = rule.group("materials");
        if (materials != null && DOCUMENT_QUALIFIER.matcher(materials).find()) return ConditionEvidence.UNSUPPORTED;
        if (hostPaidMeals != ConditionEvidence.UNKNOWN) return hostPaidMeals;
        return materials == null ? ConditionEvidence.UNSUPPORTED : ConditionEvidence.UNKNOWN;
    }

    private static ConditionEvidence hostMealEvidence(JsonNode attachments, LocalDate day) {
        boolean paid = false, notAllPaid = false;
        if (!attachments.isArray()) return ConditionEvidence.UNSUPPORTED;
        for (JsonNode attachment : attachments) {
            String content = attachment.path("content").textValue();
            if (content == null || content.isBlank()) return ConditionEvidence.UNSUPPORTED;
            String text = content.replaceAll("(?U)\\s+", "");
            if (QUALIFIED_STATEMENT.matcher(text).find() || !datesMatchTrip(text, day)) continue;
            for (String sentence : text.split("[。；;！!]")) {
                paid |= HOST_PAID.matcher(sentence).matches();
                notAllPaid |= HOST_DID_NOT_PAY_ALL.matcher(sentence).matches();
            }
        }
        if (paid && notAllPaid) return ConditionEvidence.UNSUPPORTED;
        if (paid) return ConditionEvidence.APPLIES;
        if (notAllPaid) return ConditionEvidence.DOES_NOT_APPLY;
        return ConditionEvidence.UNKNOWN;
    }

    private static boolean datesMatchTrip(String text, LocalDate day) {
        var dates = STATED_DATE.matcher(text);
        while (dates.find()) {
            if (day.getYear() != Integer.parseInt(dates.group(1))
                    || day.getMonthValue() != Integer.parseInt(dates.group(2))
                    || day.getDayOfMonth() != Integer.parseInt(dates.group(3))) return false;
        }
        return true;
    }

    /** Locate the applicable tariff inside the actual source span. A quotation can include adjacent rates or the entire article. */
    public Optional<BigDecimal> dailyRate(String doc, String article, String exactQuote) {
        if (!cites(doc, article, exactQuote)) return Optional.empty();
        String scope = homeProvince.equals(destinationProvince) ? "省内" : "省外";
        String passage = policies.get(doc).articles.get(article);
        int quoteStart = passage.indexOf(exactQuote);
        if (quoteStart != passage.lastIndexOf(exactQuote)) return Optional.empty();
        int quoteEnd = quoteStart + exactQuote.length();
        BigDecimal rate = null;
        boolean matchedQuote = false;
        var sentences = TARIFF_SENTENCE.matcher(passage).region(article.length(), passage.length());
        while (sentences.find()) {
            String row = sentences.group().stripLeading();
            if (!row.startsWith(grade)) continue;
            String rates = row.substring(grade.length()).stripLeading();
            if (rates.startsWith("：") || rates.startsWith(":")) rates = rates.substring(1);
            var clauses = TARIFF_CLAUSE.matcher(passage).region(sentences.end() - rates.length(), sentences.end());
            while (clauses.find()) {
                var tariff = DAILY_RATE.matcher(clauses.group());
                if (!tariff.matches()) return Optional.empty();
                if (!scope.equals(tariff.group(1))) continue;
                BigDecimal amount = new BigDecimal(tariff.group(2));
                if (rate != null && rate.compareTo(amount) != 0) return Optional.empty();
                rate = amount;
                if (quoteStart <= clauses.start() + tariff.start(1) && quoteEnd >= clauses.start() + tariff.end(3))
                    matchedQuote = true;
            }
        }
        return matchedQuote ? Optional.ofNullable(rate) : Optional.empty();
    }

    /** Verifies the numeric factor only. The reviewer must establish whether its conditions hold. */
    public Optional<BigDecimal> factor(String doc, String article, String exactQuote) {
        if (!cites(doc, article, exactQuote)) return Optional.empty();
        var token = PERCENT.matcher(exactQuote);
        if (!token.find()) return Optional.empty();
        BigDecimal percent = new BigDecimal(token.group(1));
        int start = token.start(), end = token.end();
        if (token.find() || percent.compareTo(BigDecimal.valueOf(100)) > 0) return Optional.empty();
        String passage = policies.get(doc).articles.get(article);
        int index = passage.indexOf(exactQuote);
        if (index != passage.lastIndexOf(exactQuote)) return Optional.empty();
        String before = passage.substring(0, index + start).stripTrailing();
        String after = passage.substring(index + end).stripLeading();
        boolean startsInsideNumber = !before.isEmpty() && "0123456789.+-−－负到至~～–—".indexOf(before.charAt(before.length() - 1)) >= 0;
        boolean rangeFollows = !after.isEmpty() && "-−－到至~～–—%％".indexOf(after.charAt(0)) >= 0;
        return startsInsideNumber || rangeFollows ? Optional.empty() : Optional.of(percent.movePointLeft(2));
    }

    public String summary() {
        return JSON.createObjectNode().put("caseId", caseId).put("personnel.grade", grade)
                .put("personnel.homeProvince", homeProvince).put("destination.province", destinationProvince)
                .put("常驻省份与目的地省份是否相同", homeProvince.equals(destinationProvince))
                .put("trip.departureDate", departureDate.toString()).put("trip.returnDate", returnDate.toString())
                .put("含首尾日历天数", days()).put("form.claimedAmountCny", claimedAmountCny).toString();
    }

    private static Map<String, ReadPolicy> matchedPolicies(List<JsonNode> outputs, String caseId, LocalDate returned) {
        Map<String, JsonNode> catalog = new HashMap<>();
        Map<String, JsonNode> read = new HashMap<>();
        for (JsonNode output : outputs) {
            if (output.has("caseId") && !caseId.equals(output.path("caseId").textValue())) return Map.of();
            if (output.path("documents").isArray()) {
                for (JsonNode entry : output.get("documents")) addUnique(catalog, entry);
            } else if (output.has("documentId")) {
                addUnique(read, output);
            }
        }
        Map<String, ReadPolicy> policies = new HashMap<>();
        for (var entry : read.entrySet()) {
            JsonNode doc = entry.getValue();
            JsonNode listed = catalog.get(entry.getKey());
            if (listed == null) return Map.of();
            String version = textAt(doc, "/version");
            if (!version.equals(textAt(listed, "/version")) || !textAt(doc, "/title").equals(textAt(listed, "/title"))
                    || !textAt(doc, "/validFrom").equals(textAt(listed, "/validFrom"))
                    || !doc.has("validThrough") || !doc.get("validThrough").equals(listed.path("validThrough"))) return Map.of();
            if (LocalDate.parse(textAt(doc, "/validFrom")).isAfter(returned)
                    || !doc.get("validThrough").isNull() && LocalDate.parse(textAt(doc, "/validThrough")).isBefore(returned)) continue;
            String content = doc.path("content").textValue();
            if (content == null || content.isBlank()) return Map.of();
            Map<String, String> articles = splitArticles(content);
            if (!articles.isEmpty()) policies.put(entry.getKey(), new ReadPolicy(version, articles));
        }
        return Map.copyOf(policies);
    }

    private static void addUnique(Map<String, JsonNode> entries, JsonNode value) {
        String id = textAt(value, "/documentId");
        JsonNode previous = entries.putIfAbsent(id, value);
        if (previous != null && !previous.equals(value)) throw new IllegalArgumentException("Conflicting document: " + id);
    }

    private static Map<String, String> splitArticles(String content) {
        var matcher = ARTICLE.matcher(content);
        if (!matcher.find()) return Map.of();
        Map<String, String> result = new HashMap<>();
        int start;
        do {
            start = matcher.start();
            String article = matcher.group(1);
            boolean more = matcher.find();
            String passage = content.substring(start, more ? matcher.start() : content.length()).strip();
            if (result.putIfAbsent(article, passage) != null) throw new IllegalArgumentException("Duplicate article");
            if (!more) break;
        } while (true);
        return Map.copyOf(result);
    }

    private static JsonNode parse(String raw) {
        if (!raw.stripLeading().startsWith("{")) return null;
        try {
            return JSON.readTree(raw);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    private static String textAt(JsonNode source, String path) {
        JsonNode node = source.at(path);
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > 128
                || !node.textValue().equals(node.textValue().strip())) throw new IllegalArgumentException(path);
        return node.textValue();
    }
}
