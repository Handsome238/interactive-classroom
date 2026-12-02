package edu.classroom.identity;
import java.io.Serializable;
import java.security.Principal;
import com.fasterxml.jackson.annotation.JsonIgnore;
public record SessionUser(String userId,String displayName,String role) implements Serializable, Principal {
    private static final long serialVersionUID=1L;
    /** 会话索引使用固定长度用户 ID，不把整个显示名称当作 principal name。 */
    @Override @JsonIgnore public String getName() { return userId; }
}
