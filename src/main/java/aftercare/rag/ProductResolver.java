package aftercare.rag;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

final class ProductResolver {
    record Decision(String scope, String message, List<String> options) {}

    static Decision resolve(QueryPlan plan, String selected, KeywordIndex index) throws IOException {
        return resolve(plan, selected, index, null);
    }

    static Decision resolve(QueryPlan plan, String selected, KeywordIndex index, Set<String> docs) throws IOException {
        var models = new TreeSet<String>();
        var codes = new TreeSet<String>();
        for (String id : plan.identifiers()) {
            if (!index.knownProduct(Set.of(id), docs).isEmpty()) models.add(id);
            else if (id.matches("e[0-9]{2,5}")) codes.add(id);
            else if (id.matches("[a-z]{1,4}[0-9]{3,5}")) {
                return new Decision("", "暂无 " + id.toUpperCase(java.util.Locale.ROOT)
                        + " 的型号资料，请核对型号或联系售后。", List.of());
            }
        }
        if (!selected.isEmpty()) models.add(selected);
        if (models.size() > 1) {
            return new Decision("", "发现多个型号，请确认本次要查询的设备。", List.copyOf(models));
        }
        String scope = models.isEmpty() ? "" : models.first();
        for (String code : codes) {
            var matches = index.productsForCode(code, docs);
            if (matches.isEmpty()) {
                if (!index.containsCode(code, docs)) {
                    return new Decision(scope, "现有资料未收录该故障码，请核对代码或联系售后。", List.of());
                }
                continue;
            }
            if (!scope.isEmpty() && !matches.contains(scope)) {
                return new Decision(scope, "未找到该型号对应的故障码资料，请核对型号和故障码。", List.of());
            }
            if (scope.isEmpty() && matches.size() > 1) {
                return new Decision("", "不同型号的 " + code.toUpperCase(java.util.Locale.ROOT)
                        + " 含义可能不同。请选择或输入设备型号。", matches);
            }
            if (scope.isEmpty()) scope = matches.getFirst();
        }
        return new Decision(scope, null, List.of());
    }
}
