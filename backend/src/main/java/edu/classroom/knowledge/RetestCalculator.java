package edu.classroom.knowledge;

import java.util.Locale;

/** 二次测验的描述性比较：只用两次都作答的学生配对，不推断教学因果。 */
public final class RetestCalculator {
    public record Result(int matchedCount, Double beforeRate, Double afterRate, Double changePercentagePoints,
                         String interpretation) {}

    private RetestCalculator() {}

    public static Result evaluate(int matched, int beforeCorrect, int afterCorrect) {
        if (matched < 0 || beforeCorrect < 0 || afterCorrect < 0 || beforeCorrect > matched || afterCorrect > matched) {
            throw new IllegalArgumentException("Invalid matched sample");
        }
        if (matched == 0) {
            return new Result(0, null, null, null, "没有学生两次均作答，暂不能比较；两题属于同一知识点。");
        }
        double before = (double) beforeCorrect / matched;
        double after = (double) afterCorrect / matched;
        double change = Math.round(((after - before) * 100.0) * 10.0) / 10.0;
        String movement = change > 0
            ? String.format(Locale.ROOT, "提高%s个百分点", trim(change))
            : change < 0 ? String.format(Locale.ROOT, "降低%s个百分点", trim(-change)) : "两次正确率相同";
        String interpretation = String.format(Locale.ROOT, "%d名学生两次均作答，正确率从%s变为%s，%s；两题属于同一知识点，结果描述本次课堂表现。",
            matched, DiagnosisRules.percent(before), DiagnosisRules.percent(after), movement);
        return new Result(matched, before, after, change, interpretation);
    }

    private static String trim(double value) {
        return value == Math.rint(value) ? String.format(Locale.ROOT, "%.0f", value) : String.format(Locale.ROOT, "%.1f", value);
    }
}
