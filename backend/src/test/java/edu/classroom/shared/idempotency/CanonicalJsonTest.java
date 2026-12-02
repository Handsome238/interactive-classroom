package edu.classroom.shared.idempotency;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class CanonicalJsonTest {
    final ObjectMapper mapper=new ObjectMapper();
    @Test void objectsIgnoreFieldOrderAndNumberFormatting() throws Exception {
        assertThat(CanonicalJson.sha256(mapper.readTree("{\"b\":2,\"a\":1.0}")))
            .isEqualTo(CanonicalJson.sha256(mapper.readTree("{\"a\":1,\"b\":2}")));
    }
    @Test void orderedArraysKeepMeaning() throws Exception {
        assertThat(CanonicalJson.sha256(mapper.readTree("[1,2]"))).isNotEqualTo(CanonicalJson.sha256(mapper.readTree("[2,1]")));
    }
}
