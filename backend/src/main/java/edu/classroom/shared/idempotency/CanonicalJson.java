package edu.classroom.shared.idempotency;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
public final class CanonicalJson {
    private CanonicalJson() {}
    /** 对象字段排序；有序数组保留顺序。作答选项须由 B 先验证重复并按集合排序。 */
    public static String sha256(JsonNode value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalize(value).toString().getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static JsonNode normalize(JsonNode value) {
        if(value.isObject()) {
            var out=JsonNodeFactory.instance.objectNode();var names=new ArrayList<String>();value.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);names.forEach(n->out.set(n,normalize(value.get(n))));return out;
        }
        if(value.isArray()) { var out=JsonNodeFactory.instance.arrayNode();value.forEach(v->out.add(normalize(v)));return out; }
        if(value.isNumber()) return DecimalNode.valueOf(value.decimalValue().stripTrailingZeros());
        return value;
    }
}
