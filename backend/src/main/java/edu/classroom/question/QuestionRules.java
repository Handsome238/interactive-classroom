package edu.classroom.question;

import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.*;
import static edu.classroom.question.QuestionModels.*;

/** 题型与选项集合的判定规则；与接口文档 4.2/9.9 对齐，校验失败统一返回 OPTION_INVALID。 */
public final class QuestionRules {
    private QuestionRules() {}

    /** 校验并返回规范化的正确答案集合（去重后按字典序，保证同一答案在不同请求中哈希一致）。 */
    public static List<String> normalize(Write input) {
        if (input == null || input.type() == null) throw invalid();
        LinkedHashSet<String> optionIds = new LinkedHashSet<>();
        for (Option option : input.options()) {
            if (!optionIds.add(option.optionId())) throw invalid(); // 同一题内 optionId 必须唯一
        }
        List<String> correct = input.correctOptionIds();
        if (new HashSet<>(correct).size() != correct.size()) throw invalid(); // 正确集合不允许重复
        if (!optionIds.containsAll(correct)) throw invalid();               // 正确选项必须属于 options
        switch (input.type()) {
            case TRUE_FALSE -> {
                // 判断题固定 true、false 两个 optionId，且恰好一个正确
                if (!optionIds.equals(new LinkedHashSet<>(List.of("true", "false")))) throw invalid();
                if (correct.size() != 1) throw invalid();
            }
            case SINGLE -> {
                if (optionIds.size() < 2) throw invalid();
                if (correct.size() != 1) throw invalid();
            }
            case MULTIPLE -> {
                if (optionIds.size() < 2) throw invalid();
                if (correct.isEmpty() || correct.size() > optionIds.size()) throw invalid();
            }
        }
        return correct.stream().sorted().toList();
    }

    static BusinessException invalid() { return new BusinessException(ErrorCode.OPTION_INVALID); }
}
