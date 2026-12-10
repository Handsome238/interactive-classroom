package edu.classroom.knowledge;

import java.util.Locale;

/**
 * diag-v1 的知识点判定规则。阈值使用整数交叉相乘比较，避免 60%/80% 边界上的浮点误差。
 * 未作答不进入样本，样本少于 5 份时只提示继续收集。
 */
public final class DiagnosisRules {
    public static final String RULE_VERSION = "diag-v1";
    public static final int MIN_RESPONSES = 5;

    public enum Status { INSUFFICIENT, REVIEW, CONSOLIDATE, STABLE }

    public record Outcome(Status status, Double correctRate, String reason) {}

    private DiagnosisRules() {}

    public static Outcome evaluate(int responses, int correct) {
        if (responses < 0 || correct < 0 || correct > responses) throw new IllegalArgumentException("Invalid diagnosis counts");
        Double rate = responses == 0 ? null : (double) correct / responses;
        if (responses < MIN_RESPONSES) return new Outcome(Status.INSUFFICIENT, rate, insufficient(responses));
        long scaled = (long) correct * 100;
        if (scaled < (long) responses * 60) return new Outcome(Status.REVIEW, rate, reason(responses, rate,
            "建议重讲该知识点，并用同知识点新题检查理解。"));
        if (scaled < (long) responses * 80) return new Outcome(Status.CONSOLIDATE, rate, reason(responses, rate,
            "建议用同知识点新题巩固，观察理解变化。"));
        return new Outcome(Status.STABLE, rate, reason(responses, rate, "当前理解较稳定，可继续后续知识点。"));
    }

    /** 只展示必要的位数：0.5 输出 50%，2/3 输出 66.7%。 */
    public static String percent(Double rate) {
        if (rate == null) return "—";
        double rounded = Math.round(rate * 1000) / 10.0;
        if (rounded == Math.rint(rounded)) return String.format(Locale.ROOT, "%.0f%%", rounded);
        return String.format(Locale.ROOT, "%.1f%%", rounded);
    }

    private static String insufficient(int responses) {
        if (responses == 0) return "尚无有效作答；样本少于5份时只提示继续收集，未作答不计为作答错误。";
        return String.format(Locale.ROOT, "仅%d份有效作答（少于5份）；继续收集后再判断，未作答不计为作答错误。", responses);
    }

    private static String reason(int responses, Double rate, String advice) {
        return String.format(Locale.ROOT, "%d份有效作答，正确率%s；%s", responses, percent(rate), advice);
    }
}
