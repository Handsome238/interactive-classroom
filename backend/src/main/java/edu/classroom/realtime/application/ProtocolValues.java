package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public final class ProtocolValues {
    private ProtocolValues() { }

    public static void fields(JsonNode payload, String... names) {
        if (payload == null || !payload.isObject()) { invalid(); }
        var actual = new HashSet<String>();
        payload.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(Set.of(names))) { invalid(); }
    }

    public static String uuid(String value) {
        try {
            String canonical = UUID.fromString(value).toString();
            if (!canonical.equalsIgnoreCase(value)) { invalid(); }
            return canonical;
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
    }

    public static String text(JsonNode payload, String key, int min, int max) {
        JsonNode value = payload.path(key);
        if (!value.isTextual() || value.textValue().length() < min || value.textValue().length() > max) { invalid(); }
        return value.textValue();
    }

    public static String sequence(JsonNode payload, String key) {
        String value = text(payload, key, 1, 100);
        if (!value.matches("0|[1-9][0-9]*")) { invalid(); }
        return value;
    }

    public static void invalid() { throw new BusinessException(ErrorCode.VALIDATION_FAILED); }
}
