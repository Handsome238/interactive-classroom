package edu.classroom.shared.idempotency;
import com.fasterxml.jackson.databind.*;
import edu.classroom.shared.api.*;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
@Component
public class IdempotencyExecutor {
    public record Result(JsonNode data,boolean replayed) {}
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    public IdempotencyExecutor(JdbcTemplate jdbc,ObjectMapper mapper) { this.jdbc=jdbc;this.mapper=mapper; }
    /** 权限检查、课堂写锁必须在调用前完成；非课堂创建可直接使用，键记录随后参与同一事务。 */
    @Transactional(propagation=Propagation.MANDATORY)
    public Result execute(UUID userId,String method,String path,UUID key,JsonNode canonicalInput,Supplier<?> action) {
        String hash=CanonicalJson.sha256(canonicalInput);
        Object[] scope={userId.toString(),method,path,key.toString()};
        jdbc.update("INSERT INTO idempotency_record(user_id,http_method,resource_path,idempotency_key,request_hash,expires_at) VALUES(?,?,?,?,?,DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 7 DAY)) ON DUPLICATE KEY UPDATE idempotency_key=idempotency_key",
            scope[0],scope[1],scope[2],scope[3],hash);
        var row=jdbc.queryForMap("SELECT request_hash,response_json,expires_at<CURRENT_TIMESTAMP(3) AS expired FROM idempotency_record WHERE user_id=? AND http_method=? AND resource_path=? AND idempotency_key=? FOR UPDATE",scope);
        Object expiry=row.get("expired");
        boolean expired=expiry instanceof Boolean flag ? flag : ((Number)expiry).intValue()!=0;
        if(!expired && !hash.equals(row.get("request_hash"))) throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
        try {
            if(!expired && row.get("response_json")!=null) return new Result(mapper.readTree(row.get("response_json").toString()),true);
            JsonNode data=mapper.valueToTree(action.get());
            jdbc.update("UPDATE idempotency_record SET request_hash=?,response_json=?,expires_at=DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 7 DAY) WHERE user_id=? AND http_method=? AND resource_path=? AND idempotency_key=?",
                hash,mapper.writeValueAsString(data),scope[0],scope[1],scope[2],scope[3]);
            return new Result(data,false);
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
