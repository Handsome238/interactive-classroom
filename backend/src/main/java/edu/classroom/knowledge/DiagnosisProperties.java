package edu.classroom.knowledge;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * 计划书 3.3 要求阈值和规则版本保存在配置中：{@code app.diagnosis.*}。
 * 初始版本为 diag-v1；修改阈值或规则版本必须同步测试与项目文档。
 */
@Validated
@ConfigurationProperties(prefix = "app.diagnosis")
public class DiagnosisProperties {
    @NotBlank
    @Size(max = 30)
    private String ruleVersion = "diag-v1";

    @Min(1)
    private int minResponses = 5;

    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double reviewBelow = 0.60;

    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double consolidateBelow = 0.80;

    @AssertTrue(message = "app.diagnosis.review-below 必须小于 app.diagnosis.consolidate-below")
    public boolean isThresholdsOrdered() {
        return reviewBelow < consolidateBelow;
    }

    public DiagnosisRules.Thresholds thresholds() {
        return new DiagnosisRules.Thresholds(minResponses, reviewBelow, consolidateBelow);
    }

    public String getRuleVersion() { return ruleVersion; }
    public void setRuleVersion(String value) { ruleVersion = value; }
    public int getMinResponses() { return minResponses; }
    public void setMinResponses(int value) { minResponses = value; }
    public double getReviewBelow() { return reviewBelow; }
    public void setReviewBelow(double value) { reviewBelow = value; }
    public double getConsolidateBelow() { return consolidateBelow; }
    public void setConsolidateBelow(double value) { consolidateBelow = value; }
}
