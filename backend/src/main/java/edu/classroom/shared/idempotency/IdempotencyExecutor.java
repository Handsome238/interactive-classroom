package edu.classroom.shared.idempotency;
import com.fasterxml.jackson.databind.*;
import edu.classroom.shared.api.*;
import java.util.UUID;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
@Component
public class IdempotencyExecutor {
    public record Result(JsonNode data,boolean replayed) {}
    private static final java.util.regex.Pattern PATH_UUID=java.util.regex.Pattern.compile(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    public IdempotencyExecutor(JdbcTemplate jdbc,ObjectMapper mapper,io.micrometer.core.instrument.MeterRegistry meters) {
        this.jdbc=jdbc;this.mapper=mapper;this.meters=meters;
    }
    /** 指标标签用去掉 UUID 的路径，避免 roomId、userId 这类高基数取值进入长期指标系统。 */
    private static String operation(String method,String path) {
        return method+" "+PATH_UUID.matcher(path).replaceAll("{id}");
    }
    /** 用于加入码等可复用定位符：先找原操作目标，再锁目标并重新鉴权，最后调用 execute；不能直接返回此值。 */
    @Transactional(propagation=Propagation.MANDATORY)
    public Optional<JsonNode> findCompleted(UUID userId,String method,String path,UUID key) {
        var values=jdbc.query("SELECT response_json FROM idempotency_record WHERE user_id=? AND http_method=? AND resource_path=? AND idempotency_key=? AND expires_at>CURRENT_TIMESTAMP(3) AND response_json IS NOT NULL",
            (r,n)->r.getString(1),userId.toString(),method,path,key.toString());
        return values.stream().findFirst().map(value->{
            try { return mapper.readTree(value); }
            catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
        });
    }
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
            if(!expired && row.get("response_json")!=null) {
                // 重复业务请求返回原结果；统计重放次数用于核对“一次业务生效”的验收指标。
                meters.counter("classroom_idempotent_replays_total","operation",operation(method,path)).increment();
                return new Result(mapper.readTree(row.get("response_json").toString()),true);
            }
            JsonNode data=mapper.valueToTree(action.get());
            jdbc.update("UPDATE idempotency_record SET request_hash=?,response_json=?,expires_at=DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 7 DAY) WHERE user_id=? AND http_method=? AND resource_path=? AND idempotency_key=?",
                hash,mapper.writeValueAsString(data),scope[0],scope[1],scope[2],scope[3]);
            return new Result(data,false);
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
