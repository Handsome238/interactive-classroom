package edu.classroom.knowledge;

import java.util.Locale;

/**
 * 知识点判定规则（默认 diag-v1）。阈值与规则版本由 {@code app.diagnosis} 配置提供，
 * 判定使用整数比较，避免 60%/80% 边界上的浮点误差。
 */
public final class DiagnosisRules {
    /** 把 0..1 的阈值换算成万分比，用于整数比较。 */
    private static final int SCALE = 10_000;

    public enum Status { INSUFFICIENT, REVIEW, CONSOLIDATE, STABLE }

    public record Outcome(Status status, Double correctRate, String reason) {}

    /** 样本门槛与两个正确率分界；由配置构造，构造时校验顺序与范围。 */
    public record Thresholds(int minResponses, double reviewBelow, double consolidateBelow) {
        public Thresholds {
            if (minResponses < 1) throw new IllegalArgumentException("minResponses must be at least 1");
            if (!(reviewBelow >= 0 && reviewBelow < consolidateBelow && consolidateBelow <= 1)) {
                throw new IllegalArgumentException("thresholds must satisfy 0 <= reviewBelow < consolidateBelow <= 1");
            }
        }
    }

    private DiagnosisRules() {}

    public static Outcome evaluate(int responses, int correct, Thresholds thresholds) {
        if (responses < 0 || correct < 0 || correct > responses) throw new IllegalArgumentException("Invalid diagnosis counts");
        Double rate = responses == 0 ? null : (double) correct / responses;
        if (responses < thresholds.minResponses()) return new Outcome(Status.INSUFFICIENT, rate, insufficient(responses, thresholds));
        long scaled = (long) correct * SCALE;
        if (scaled < (long) responses * basisPoints(thresholds.reviewBelow())) {
            return new Outcome(Status.REVIEW, rate, reason(responses, rate, "建议重讲该知识点，并用同知识点新题检查理解。"));
        }
        if (scaled < (long) responses * basisPoints(thresholds.consolidateBelow())) {
            return new Outcome(Status.CONSOLIDATE, rate, reason(responses, rate, "建议用同知识点新题巩固，观察理解变化。"));
        }
        return new Outcome(Status.STABLE, rate, reason(responses, rate, "当前理解较稳定，可继续后续知识点。"));
    }

    private static long basisPoints(double threshold) {
        return Math.round(threshold * SCALE);
    }

    /** 只展示必要的位数：0.5 输出 50%，2/3 输出 66.7%。 */
    public static String percent(Double rate) {
        if (rate == null) return "—";
        double rounded = Math.round(rate * 1000) / 10.0;
        if (rounded == Math.rint(rounded)) return String.format(Locale.ROOT, "%.0f%%", rounded);
        return String.format(Locale.ROOT, "%.1f%%", rounded);
    }

    private static String insufficient(int responses, Thresholds thresholds) {
        if (responses == 0) {
            return String.format(Locale.ROOT, "尚无有效作答；样本少于%d份时只提示继续收集，未作答不计为作答错误。", thresholds.minResponses());
        }
        return String.format(Locale.ROOT, "仅%d份有效作答（少于%d份）；继续收集后再判断，未作答不计为作答错误。",
            responses, thresholds.minResponses());
    }

    private static String reason(int responses, Double rate, String advice) {
        return String.format(Locale.ROOT, "%d份有效作答，正确率%s；%s", responses, percent(rate), advice);
    }
}
