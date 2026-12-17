package aftercare.rag;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

record QueryPlan(String original, List<String> semanticQueries, Set<String> identifiers, Intent intent) {
    private static final Pattern IDENTIFIER = Pattern.compile(
            "(?<![A-Za-z0-9_])[A-Za-z0-9]+(?:[-_.][A-Za-z0-9]+)*(?![A-Za-z0-9_])");
    private static final Pattern CONNECTION = Pattern.compile("连不上|接不上|配网|联网|网络连接|上不了网|连网");
    private static final Pattern SERVICE = Pattern.compile("保修|质保|换货|退货|售后政策");
    private static final Pattern FAULT = Pattern.compile("故障|报错|错误|异常|闪烁|闪灯|坏了|卡纸");

    enum Intent { CONNECTION, FAULT, SERVICE, GENERAL }

    static QueryPlan from(String question) {
        Intent intent = Intent.GENERAL;
        String relatedTerms = "";
        if (CONNECTION.matcher(question).find()) {
            intent = Intent.CONNECTION;
            relatedTerms = "网络连接 联网 配网";
        } else if (SERVICE.matcher(question).find()) {
            intent = Intent.SERVICE;
            relatedTerms = "售后服务 质保 保修政策";
        } else if (FAULT.matcher(question).find() || identifiers(question).stream().anyMatch(id -> id.matches("e[0-9]{2,5}"))) {
            intent = Intent.FAULT;
            relatedTerms = "故障 诊断 排查";
        }
        var queries = relatedTerms.isEmpty() ? List.of(question) : List.of(question, question + " " + relatedTerms);
        return new QueryPlan(question, queries, identifiers(question), intent);
    }

    static Set<String> identifiers(String text) {
        var matches = IDENTIFIER.matcher(text);
        var identifiers = new LinkedHashSet<String>();
        while (matches.find()) {
            String token = matches.group();
            if (token.length() <= 64 && token.chars().anyMatch(Character::isDigit)) {
                identifiers.add(token.toLowerCase(Locale.ROOT));
            }
        }
        return identifiers;
    }
}
