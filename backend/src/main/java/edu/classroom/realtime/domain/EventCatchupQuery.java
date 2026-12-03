package edu.classroom.realtime.domain;

import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.math.BigInteger;

public record EventCatchupQuery(BigInteger afterSeq, BigInteger untilSeq, int limit) {
    public EventCatchupQuery {
        if (afterSeq == null || afterSeq.signum() < 0 || (untilSeq != null && untilSeq.signum() < 0)
                || limit < 1 || limit > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
    }

    public static EventCatchupQuery parse(String afterSeq, String untilSeq, String limit) {
        int size = 200;
        if (limit != null) {
            if (!limit.matches("[1-9][0-9]{0,2}")) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED);
            }
            size = Integer.parseInt(limit);
        }
        return new EventCatchupQuery(sequence(afterSeq), untilSeq == null ? null : sequence(untilSeq), size);
    }

    private static BigInteger sequence(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]*")) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
        return new BigInteger(value);
    }
}
