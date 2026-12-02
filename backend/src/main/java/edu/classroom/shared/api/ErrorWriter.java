package edu.classroom.shared.api;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
@Component
public class ErrorWriter {
    private final ObjectMapper mapper;
    public ErrorWriter(ObjectMapper mapper) { this.mapper=mapper; }
    public void write(HttpServletResponse response,ErrorCode code) throws IOException {
        response.setStatus(code.status()); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getOutputStream(),ApiError.of(code));
    }
}
