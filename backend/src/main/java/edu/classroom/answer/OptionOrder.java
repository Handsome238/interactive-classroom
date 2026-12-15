package edu.classroom.answer;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 选项的稳定排列：按服务端密钥、userId、roundId 和 optionId 计算 HMAC，再按摘要排序。
 * 同一学生同一轮次在任何实例、任何重连和任何回放中看到相同的顺序；开题时把结果冻结进
 * round_eligibility.option_order，读取路径只认冻结值。
 */
@Component
public class OptionOrder {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private final byte[] secret;

    public OptionOrder(@Value("${app.rounds.option-seed:classroom-option-order-v1}") String seed) {
        if (seed == null || seed.isBlank()) throw new IllegalStateException("app.rounds.option-seed must not be blank");
        this.secret = seed.getBytes(StandardCharsets.UTF_8);
    }

    /** 返回本轮该学生看到的选项顺序；shuffle=false 时保持题目版本中的规范顺序。 */
    public List<String> order(List<String> optionIds, String userId, String roundId, boolean shuffle) {
        if (!shuffle || optionIds.size() < 2) return List.copyOf(optionIds);
        return optionIds.stream()
                .sorted(Comparator.comparing((String optionId) -> digest(userId + "|" + roundId + "|" + optionId))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();
    }

    private String digest(String material) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] value = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            var out = new char[value.length * 2];
            for (int i = 0; i < value.length; i++) {
                out[i * 2] = HEX[(value[i] >> 4) & 0xf];
                out[i * 2 + 1] = HEX[value[i] & 0xf];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
