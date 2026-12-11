package edu.classroom.interaction.application;

import edu.classroom.interaction.domain.InteractionModels.IceServer;
import edu.classroom.interaction.domain.InteractionModels.RtcConfig;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RtcCredentials {
    private static final String HOST = "(?:[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:.]+\\])(?::[0-9]{1,5})?";
    private static final Pattern STUN = Pattern.compile("stuns?:" + HOST);
    private static final Pattern TURN = Pattern.compile("turns?:" + HOST + "(?:\\?transport=(?:udp|tcp))?");

    private final List<String> stunUrls;
    private final List<String> turnUrls;
    private final byte[] turnSecret;

    public RtcCredentials(@Value("${app.rtc.stun-urls:}") String stunUrls,
                          @Value("${app.rtc.turn-urls:}") String turnUrls,
                          @Value("${app.rtc.turn-secret:}") String turnSecret) {
        this.stunUrls = urls(stunUrls, STUN);
        this.turnUrls = urls(turnUrls, TURN);
        this.turnSecret = turnSecret.getBytes(StandardCharsets.UTF_8);
    }

    public RtcConfig issue(Instant now, String userId, String teacherId) {
        if ((stunUrls.isEmpty() && turnUrls.isEmpty()) || (!turnUrls.isEmpty() && turnSecret.length == 0)) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        // coturn 的用户名时间戳按秒校验，返回相同精度的过期时间。
        Instant expiresAt = Instant.ofEpochSecond(now.getEpochSecond() + 600);
        var servers = new ArrayList<IceServer>(2);
        if (!stunUrls.isEmpty()) servers.add(new IceServer(stunUrls, null, null));
        if (!turnUrls.isEmpty()) {
            String username = expiresAt.getEpochSecond() + ":" + userId;
            servers.add(new IceServer(turnUrls, username, password(username)));
        }
        return new RtcConfig(List.copyOf(servers), expiresAt, teacherId);
    }

    private static List<String> urls(String raw, Pattern pattern) {
        var result = Arrays.stream(raw.split(",")).map(String::trim).filter(value -> !value.isEmpty()).distinct().toList();
        if (result.size() > 4 || result.stream().anyMatch(value -> !pattern.matcher(value).matches())) {
            throw new IllegalArgumentException("Invalid ICE server URL configuration");
        }
        return result;
    }

    private String password(String username) {
        try {
            // coturn 的临时凭证协议要求 HMAC-SHA1，密钥只保留在服务端。
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(turnSecret, "HmacSHA1"));
            return Base64.getEncoder().encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("TURN credential signing is unavailable", error);
        }
    }
}
